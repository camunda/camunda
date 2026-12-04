/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import io.camunda.secretstore.JsonContainerSecret;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves every reference as a field of one JSON Key Vault secret, named {@code pathPrefix +
 * containerSecretId}, reading its latest version with one {@code getSecret} call per {@link
 * #resolve}, whatever the number of names. The read is bounded by the store's call timeout, retries
 * included ({@link CallTimeout}).
 *
 * <p>Field names follow Camunda's reference rules, not Key Vault's: a name such as {@code API_KEY}
 * resolves; only an empty name is refused, as in one-by-one mode, without a read. The value must be
 * a flat JSON object of string values, read by {@link JsonContainerSecret}: invalid JSON or a
 * non-object fails every name as {@link io.camunda.secretstore.SecretErrorCode#INVALID_REF
 * INVALID_REF}, a missing or {@code null} field is {@link
 * io.camunda.secretstore.SecretErrorCode#NOT_FOUND NOT_FOUND} and a field that is not a string is
 * {@code INVALID_REF}. A message names the container secret, never its content.
 *
 * <p>The container secret is read as {@code OneByOneSecretResolver} reads a secret ({@link
 * LatestSecretReader}): one that is disabled, at or past its expiry date, not active yet or empty
 * fails every requested name as {@code NOT_FOUND}, naming the reason; any other failure to read it
 * is mapped by {@link AzureKeyVaultErrors#classify} and fails every requested name alike, the first
 * 403 also logging one WARN for the store.
 *
 * <p>Listing reads the container secret once per listing, within the call timeout, and returns its
 * top-level field names, whatever their values; Camunda's reference rules and order are left to the
 * caller. A disabled container secret lists no names, as Key Vault refuses to return its value, and
 * so does an empty one, which resolves no name either; the first such listing logs one INFO line
 * for the store. An expired or not yet active container secret is listed, and each field keeps the
 * container secret's state ({@link #listSecrets}). A missing container secret, as in the AWS and
 * GCP stores, content that is not a JSON object, and any other failure to read it fail the whole
 * listing as store-unavailable, naming the container secret, never its content.
 */
final class ContainerSecretResolver implements AzureSecretResolver {

  private static final Logger LOG = LoggerFactory.getLogger(ContainerSecretResolver.class);

  private final SecretClient client;
  private final String containerSecretName;
  private final String storeDescription;
  private final CallTimeout callTimeout;
  private final LatestSecretReader reader;
  private final AtomicBoolean listsNoneLogged = new AtomicBoolean();

  /**
   * @param clock what the expiry and activation dates are compared with
   * @param storeDescription names the store in its log lines
   * @param callTimeout bounds each read
   */
  ContainerSecretResolver(
      final SecretClient client,
      final String containerSecretName,
      final InstantSource clock,
      final String storeDescription,
      final CallTimeout callTimeout) {
    this.client = client;
    this.containerSecretName = containerSecretName;
    this.storeDescription = storeDescription;
    this.callTimeout = callTimeout;
    reader = new LatestSecretReader(client, clock, storeDescription, callTimeout);
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    final var fields = new LinkedHashSet<String>(names);
    final var refused = fields.remove("");
    final Map<String, SecretResolutionResult> results = new LinkedHashMap<>(names.size());
    if (refused) {
      results.put("", AzureSecretResolver.emptyNameRefusal());
    }
    if (fields.isEmpty()) {
      return results;
    }
    LOG.debug(
        "Resolving {} secret references from Azure Key Vault container secret '{}'",
        fields.size(),
        containerSecretName);
    results.putAll(
        switch (reader.read(containerSecretName, "container secret")) {
          case final Resolved container ->
              JsonContainerSecret.resolve(containerSecretName, container.value(), fields);
          case final Failed failure ->
              JsonContainerSecret.failAll(
                  fields, failure.code(), failure.message(), failure.cause());
        });
    return results;
  }

  @Override
  public List<String> list() {
    return listSecrets().stream().map(ListedSecret::name).toList();
  }

  /**
   * Every field of the container secret, each with the container secret's own state properties, as
   * the fields have none of their own, so the status-aware listing (camunda/camunda#68643) derives
   * every field's {@link SecretStatus} from its container's.
   *
   * @throws SecretStoreUnavailableException if the container secret is missing, cannot be read
   *     within the call timeout, or its value is not a JSON object
   */
  List<ListedSecret> listSecrets() {
    LOG.debug("Listing the fields of Azure Key Vault container secret '{}'", containerSecretName);
    final KeyVaultSecret secret;
    try {
      // SecretServices logs a failed listing with no store name of its own
      secret =
          callTimeout
              .naming(storeDescription)
              .call(
                  "read container secret " + containerSecretName,
                  () -> client.getSecret(containerSecretName));
    } catch (final SecretStoreUnavailableException e) {
      throw e;
    } catch (final RuntimeException e) {
      if (AzureKeyVaultErrors.isSecretDisabled(e)) {
        return listsNone("is disabled");
      }
      throw listingFailed(e);
    }
    if (secret == null) {
      throw new SecretStoreUnavailableException(
          storeDescription + " is unavailable to " + listing() + ": empty response");
    }
    final var value = secret.getValue();
    if (value == null || value.isEmpty()) {
      return listsNone("is empty");
    }
    final List<String> fields;
    try {
      fields = JsonContainerSecret.fieldNames(containerSecretName, value);
    } catch (final SecretStoreUnavailableException e) {
      // the message names the container secret, never its content
      throw new SecretStoreUnavailableException(
          storeDescription + " cannot list its secrets: " + e.getMessage());
    }
    final var properties = secret.getProperties();
    return fields.stream()
        .map(
            field ->
                properties == null
                    ? new ListedSecret(field, null, null, null)
                    : new ListedSecret(
                        field,
                        properties.isEnabled(),
                        properties.getExpiresOn(),
                        properties.getNotBefore()))
        .toList();
  }

  // listing bypasses the cache, so logging every time would repeat on each listing request
  private List<ListedSecret> listsNone(final String reason) {
    if (listsNoneLogged.compareAndSet(false, true)) {
      LOG.info(
          "{} lists no secrets: its container secret '{}' {}. Further listings with no secrets are"
              + " not logged again",
          storeDescription,
          containerSecretName,
          reason);
    }
    return List.of();
  }

  private SecretStoreUnavailableException listingFailed(final RuntimeException e) {
    final var hint =
        AzureKeyVaultErrors.isPermissionDenied(e) ? ". To list them, " + accessDeniedHint() : "";
    return AzureKeyVaultErrors.listingUnavailable(storeDescription, listing(), e, hint);
  }

  private String listing() {
    return "list the fields of container secret " + containerSecretName;
  }

  /** Reads the container secret: the only call this mode makes, needing only {@code get}. */
  @Override
  public void validateConnectivity() {
    client.getSecret(containerSecretName);
  }

  @Override
  public String probeDescription() {
    return "read its container secret '" + containerSecretName + "'";
  }

  @Override
  public String accessDeniedHint() {
    return "grant the identity the 'Key Vault Secrets User' role on the vault, or, if the vault uses"
        + " access policies, the 'get' secret permission";
  }

  @Override
  public boolean accessDeniedFailsResolution() {
    return true;
  }
}

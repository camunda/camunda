/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static io.camunda.secretstore.SecretErrorCode.ACCESS_DENIED;
import static io.camunda.secretstore.SecretErrorCode.NOT_FOUND;

import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import java.time.InstantSource;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the latest version of one Key Vault secret for a resolver, so one-by-one and container mode
 * refuse and classify a secret alike. The read is bounded by the store's call timeout, retries
 * included ({@link CallTimeout}).
 *
 * <p>A secret that is disabled, at or past its expiry date or not active yet, or whose value is
 * empty, is {@link io.camunda.secretstore.SecretErrorCode#NOT_FOUND NOT_FOUND}, naming the reason.
 * Key Vault keeps returning a secret outside its dates, as they are only informational there, and
 * answers a disabled one with 403 like a missing permission. Every other failure is mapped by
 * {@link AzureKeyVaultErrors#classify}. The first 403 also logs one WARN for the store, as it may
 * mean the identity lacks its role on the whole vault, which would otherwise show only as one
 * incident per reference.
 */
final class LatestSecretReader {

  private static final Logger LOG = LoggerFactory.getLogger(LatestSecretReader.class);

  private final SecretClient client;
  private final InstantSource clock;
  private final String storeDescription;
  private final CallTimeout callTimeout;
  private final AtomicBoolean accessDeniedLogged = new AtomicBoolean();

  /**
   * @param clock what the expiry and activation dates are compared with
   * @param storeDescription names the store in its log lines
   * @param callTimeout bounds each read
   */
  LatestSecretReader(
      final SecretClient client,
      final InstantSource clock,
      final String storeDescription,
      final CallTimeout callTimeout) {
    this.client = client;
    this.clock = clock;
    this.storeDescription = storeDescription;
    this.callTimeout = callTimeout;
  }

  /**
   * @param kind what the secret is to the resolver, in lower case, e.g. {@code "container secret"},
   *     for the messages
   * @return the secret's value, or why it cannot be used; never the value in a failure
   * @throws SecretStoreUnavailableException past the call timeout or on an empty response
   */
  SecretResolutionResult read(final String secretName, final String kind) {
    final var subject = AzureKeyVaultErrors.capitalized(kind) + " " + secretName;
    final var lowerSubject = kind + " " + secretName;
    final KeyVaultSecret secret;
    try {
      secret = callTimeout.call("read " + lowerSubject, () -> client.getSecret(secretName));
    } catch (final SecretStoreUnavailableException e) {
      throw e;
    } catch (final RuntimeException e) {
      return failedRead(secretName, kind, e);
    }
    if (secret == null) {
      throw new SecretStoreUnavailableException(
          "Azure Key Vault is unavailable: empty response for " + lowerSubject);
    }
    final var refusal = SecretStates.refusal(subject, secret.getProperties(), clock.instant());
    if (refusal != null) {
      return new Failed(NOT_FOUND, refusal, null);
    }
    final var value = secret.getValue();
    if (value == null || value.isEmpty()) {
      return new Failed(
          NOT_FOUND,
          AzureKeyVaultErrors.capitalized(kind)
              + " not found: "
              + secretName
              + " (its value is empty)",
          null);
    }
    return new Resolved(value);
  }

  private Failed failedRead(final String secretName, final String kind, final RuntimeException e) {
    if (AzureKeyVaultErrors.isSecretDisabled(e)) {
      return new Failed(
          NOT_FOUND,
          SecretStates.disabledRefusal(AzureKeyVaultErrors.capitalized(kind) + " " + secretName),
          null);
    }
    final var code = AzureKeyVaultErrors.classify(kind, secretName, e);
    if (code == ACCESS_DENIED) {
      warnOnceAboutAccess(kind, secretName, e);
    }
    return new Failed(
        code,
        AzureKeyVaultErrors.messageFor(code, kind, secretName, e),
        AzureKeyVaultErrors.causeToKeep(e));
  }

  // with RBAC scoped per secret, a 403 can be genuine for this one secret: hence "may"
  private void warnOnceAboutAccess(final String kind, final String secretName, final Exception e) {
    if (accessDeniedLogged.compareAndSet(false, true)) {
      LOG.warn(
          "{} was denied access to {} '{}' ({}). The identity may lack the 'Key Vault Secrets"
              + " User' role on the vault or, if the vault uses access policies, the 'get' secret"
              + " permission. Further denials of this store are not logged again",
          storeDescription,
          kind,
          secretName,
          AzureKeyVaultErrors.describe(e));
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static io.camunda.secretstore.SecretErrorCode.ACCESS_DENIED;
import static io.camunda.secretstore.SecretErrorCode.INVALID_REF;
import static io.camunda.secretstore.SecretErrorCode.NOT_FOUND;

import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.response.LogicalResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves every reference as its own KV entry, {@code <mount>/<pathPrefix><name>} (on KV version 2
 * with {@code data/} after the mount), and returns its {@code field}.
 *
 * <p>A reference that is not {@link HashiCorpVaultSecretStore#isValidName a plain name} is refused
 * as invalid before Vault is called. The {@code pathPrefix} is joined to the name as written, with
 * no {@code /} added.
 *
 * <p>Each name gets its own result: the value, or not found for a missing entry (404), a missing
 * field or an empty value, or invalid for a value that is not text, or access denied when Vault
 * denies the path. A value is returned as Vault holds it, whitespace included. A failed read, a
 * status not listed here, and an answer without secret data are reported by throwing {@link
 * SecretStoreUnavailableException}, which fails the whole call: no message built here holds a
 * value.
 *
 * <p>The engine passes whole sets of names. {@code ConcurrentSecretStore} splits them into
 * single-name calls ({@link #namesPerCall()} is 1) only when {@code max-concurrency} is above 1;
 * otherwise the names are read one after another here, each with its own call timeout, and one
 * unavailable name fails the whole call.
 *
 * <p>Reading Vault is not implemented for {@link #list()} yet (camunda/camunda#71208): it returns
 * no names.
 */
final class OneByOneSecretResolver implements HashiCorpVaultSecretResolver {

  private static final String READ = "read a secret";

  private final HashiCorpVaultClients clients;
  private final HashiCorpVaultSession session;
  private final String pathPrefix;
  private final String field;

  OneByOneSecretResolver(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    this.clients = clients;
    this.session = session;
    pathPrefix = config.pathPrefix() == null ? "" : config.pathPrefix();
    field = config.field();
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    final Map<String, SecretResolutionResult> results = new LinkedHashMap<>(names.size());
    for (final var name : names) {
      results.put(name, resolveOne(name));
    }
    return results;
  }

  private SecretResolutionResult resolveOne(final String name) {
    if (!HashiCorpVaultSecretStore.isValidName(name)) {
      // the only message without the name: an invalid name is not echoed into logs and responses
      return new Failed(
          INVALID_REF,
          "Invalid secret reference: a reference may only hold letters, digits, '.', '_' and '-',"
              + " and must not be '.' or '..'",
          null);
    }
    final var path = clients.fullPath(pathPrefix + name);
    final LogicalResponse response;
    try {
      response = session.call(READ, vault -> vault.logical().read(path));
    } catch (final VaultException e) {
      // no cause: the driver's message for an HTTP error embeds Vault's answer
      throw HashiCorpVaultClients.unavailable(READ, HashiCorpVaultClients.describe(e));
    }
    final var status = response.getRestResponse().getStatus();
    return switch (status) {
      case 200 -> fieldOf(name, response);
      case 403 -> denied(name);
      case 404 -> new Failed(NOT_FOUND, "Secret not found: " + name, null);
      default -> throw HashiCorpVaultClients.unavailable(READ, "HTTP " + status);
    };
  }

  /**
   * The result for a 200: the driver swallows parse errors and leaves the data object null, so a
   * null data object may be an unparsable body, while a real answer always holds one.
   */
  private SecretResolutionResult fieldOf(final String name, final LogicalResponse response) {
    final var data = response.getDataObject();
    if (data == null) {
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: the answer to reading a secret holds no secret data");
    }
    final var value = data.get(field);
    if (value == null || value.isNull()) {
      return new Failed(
          NOT_FOUND,
          "Secret not found: " + name + " (the entry has no field '" + field + "')",
          null);
    }
    // asString() on another type throws a message that embeds the value
    if (!value.isString()) {
      return new Failed(
          INVALID_REF,
          "Invalid secret reference: " + name + " (the field '" + field + "' is not text)",
          null);
    }
    final var text = value.asString();
    if (text.isEmpty()) {
      return new Failed(NOT_FOUND, "Secret not found: " + name + " (its value is empty)", null);
    }
    return new Resolved(text);
  }

  private static Failed denied(final String name) {
    return new Failed(
        ACCESS_DENIED,
        "Access denied for secret: " + name + " (check the policy of the store's role)",
        null);
  }

  @Override
  public List<String> list() {
    return List.of();
  }

  /** One request per name, so the store fans a request out across names. */
  @Override
  public int namesPerCall() {
    return 1;
  }
}

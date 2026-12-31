/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static io.camunda.secretstore.SecretErrorCode.INVALID_REF;

import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Denied;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Found;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Missing;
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

  private final HashiCorpVaultEntryReader reader;
  private final String pathPrefix;
  private final String field;

  OneByOneSecretResolver(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    reader = new HashiCorpVaultEntryReader(clients, session);
    pathPrefix = config.pathPrefixOrEmpty();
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
    return switch (reader.read(pathPrefix + name)) {
      case Found(final var data) ->
          HashiCorpVaultEntryReader.fieldResult(
              name,
              data,
              field,
              "the entry has no field '" + field + "'",
              "the field '" + field + "' is not text");
      case Denied denied -> HashiCorpVaultEntryReader.denied(name);
      case Missing missing -> HashiCorpVaultEntryReader.notFound(name);
    };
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

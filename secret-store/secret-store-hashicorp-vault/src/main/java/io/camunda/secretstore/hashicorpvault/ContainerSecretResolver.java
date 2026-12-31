/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static io.camunda.secretstore.SecretErrorCode.INVALID_REF;
import static java.util.Objects.requireNonNull;

import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Denied;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Entry;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Found;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultEntryReader.Missing;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves every reference as a field of one KV entry, {@code <mount>/<pathPrefix><containerPath>}
 * (on KV version 2 with {@code data/} after the mount), read with one request per {@link #resolve}
 * call whatever the number of names ({@link HashiCorpVaultSession#call} may repeat it after a 403).
 * The {@code field} setting is not used: the name is the field.
 *
 * <p>The {@code pathPrefix} is joined to the container path as written, with no {@code /} added.
 * Field names follow Vault's rules, not the reference rules of one-by-one mode: a field is no path
 * segment, so only the empty name is refused as invalid, without a read.
 *
 * <p>The entry decides first: a missing entry (404) is not found for every name and a denied entry
 * (a 403 while the token is still accepted) is access denied for every name; a 403 that is not
 * passed on as an answer is unavailable. Then each name gets its own result: the value, or not
 * found for a missing field or an empty value, or invalid for a value that is not text. A value is
 * returned as Vault holds it, whitespace included. A failed read, a status not listed here and an
 * answer without secret data are reported by throwing {@link SecretStoreUnavailableException},
 * which fails the whole call: no message built here holds a value of the entry.
 *
 * <p>Whoever can reference this store can read every field of the entry, and an entry that cannot
 * be read fails every name alike.
 *
 * <p>Reading Vault is not implemented for {@link #list()} yet (camunda/camunda#71208): it returns
 * no names.
 */
final class ContainerSecretResolver implements HashiCorpVaultSecretResolver {

  // the name is the field, so these texts do not repeat it
  private static final String MISSING_FIELD = "the container entry has no field of that name";
  private static final String FIELD_NOT_TEXT = "the field is not text";

  private final HashiCorpVaultEntryReader reader;
  private final String entryPath;

  ContainerSecretResolver(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    reader = new HashiCorpVaultEntryReader(clients, session);
    entryPath = config.pathPrefixOrEmpty() + requireNonNull(config.containerPath());
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    final var fields = new LinkedHashSet<>(names);
    final var refused = fields.remove("");
    final Map<String, SecretResolutionResult> results = new LinkedHashMap<>(names.size());
    if (refused) {
      results.put(
          "",
          new Failed(INVALID_REF, "Invalid secret reference: a reference must not be empty", null));
    }
    if (fields.isEmpty()) {
      return results;
    }
    final var entry = reader.read(entryPath);
    for (final var name : fields) {
      results.put(name, resultFor(entry, name));
    }
    return results;
  }

  private static SecretResolutionResult resultFor(final Entry entry, final String name) {
    return switch (entry) {
      case Found(final var data) ->
          HashiCorpVaultEntryReader.fieldResult(name, data, name, MISSING_FIELD, FIELD_NOT_TEXT);
      case Denied denied -> HashiCorpVaultEntryReader.denied(name);
      case Missing missing -> HashiCorpVaultEntryReader.notFound(name);
    };
  }

  @Override
  public List<String> list() {
    return List.of();
  }
}

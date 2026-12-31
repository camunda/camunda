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
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.response.LogicalResponse;

/**
 * Reads one KV entry and turns Vault's answer into what both resolvers need, so the status table
 * and the texts of the results exist once.
 *
 * <p>A 200 is {@link Found}, a 404 is {@link Missing} and a 403 is {@link Denied}. Any other
 * status, a failed read and a 200 without secret data are reported by throwing {@link
 * SecretStoreUnavailableException}: no message built here holds a value.
 */
final class HashiCorpVaultEntryReader {

  private static final String READ = "read a secret";

  private final HashiCorpVaultClients clients;
  private final HashiCorpVaultSession session;

  HashiCorpVaultEntryReader(
      final HashiCorpVaultClients clients, final HashiCorpVaultSession session) {
    this.clients = clients;
    this.session = session;
  }

  /**
   * @param pathInMount the entry path below the mount, as written (it is encoded here)
   * @throws SecretStoreUnavailableException if Vault cannot be read, answers with a status that is
   *     not listed above, or answers a 200 that holds no secret data
   */
  Entry read(final String pathInMount) {
    final var path = clients.fullPath(pathInMount);
    final LogicalResponse response;
    try {
      response = session.call(READ, vault -> vault.logical().read(path));
    } catch (final VaultException e) {
      // no cause: the driver's message for an HTTP error embeds Vault's answer
      throw HashiCorpVaultClients.unavailable(READ, HashiCorpVaultClients.describe(e));
    }
    final var status = response.getRestResponse().getStatus();
    return switch (status) {
      case 200 -> found(response);
      case 403 -> new Denied();
      case 404 -> new Missing();
      default -> throw HashiCorpVaultClients.unavailable(READ, "HTTP " + status);
    };
  }

  /**
   * The driver swallows parse errors and leaves the data object null, so a null data object may be
   * an unparsable body, while a real answer always holds one.
   */
  private static Found found(final LogicalResponse response) {
    final var data = response.getDataObject();
    if (data == null) {
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: the answer to reading a secret holds no secret data");
    }
    return new Found(data);
  }

  /**
   * The result for one name from the field of an entry that was read.
   *
   * @param missing says in a few words that the entry has no such field, for the text of the result
   * @param notText says in a few words that the field holds no text, for the text of the result
   */
  static SecretResolutionResult fieldResult(
      final String name,
      final JsonObject data,
      final String field,
      final String missing,
      final String notText) {
    final var value = data.get(field);
    if (value == null || value.isNull()) {
      return new Failed(NOT_FOUND, "Secret not found: " + name + " (" + missing + ")", null);
    }
    // asString() on another type throws a message that embeds the value
    if (!value.isString()) {
      return new Failed(
          INVALID_REF, "Invalid secret reference: " + name + " (" + notText + ")", null);
    }
    final var text = value.asString();
    if (text.isEmpty()) {
      return new Failed(NOT_FOUND, "Secret not found: " + name + " (its value is empty)", null);
    }
    return new Resolved(text);
  }

  static Failed notFound(final String name) {
    return new Failed(NOT_FOUND, "Secret not found: " + name, null);
  }

  static Failed denied(final String name) {
    return new Failed(
        ACCESS_DENIED,
        "Access denied for secret: " + name + " (check the policy of the store's role)",
        null);
  }

  /** What Vault answered for the entry. */
  sealed interface Entry permits Found, Missing, Denied {}

  /** The entry exists; {@code data} holds its fields. Never log or print it: it holds secrets. */
  record Found(JsonObject data) implements Entry {

    @Override
    public String toString() {
      return "Found[data=<hidden>]";
    }
  }

  /** Vault answered 404: no entry, or a deleted or destroyed one. */
  record Missing() implements Entry {}

  /** Vault answered 403 and the token is still accepted: the policy denies the path. */
  record Denied() implements Entry {}
}

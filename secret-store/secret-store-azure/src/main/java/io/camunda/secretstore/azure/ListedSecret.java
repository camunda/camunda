/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import com.azure.security.keyvault.secrets.models.SecretProperties;
import io.camunda.secretstore.SecretStatus;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.jspecify.annotations.Nullable;

/**
 * One secret as Key Vault lists it: the reference name, without the path prefix, and only the
 * properties that decide its {@link SecretStates state}, as Key Vault returned them, so {@link
 * AzureKeyVaultSecretStore#listEntries} derives the state with the same clock and rule as
 * resolution, without another call. Never a value, nor any other property such as tags, so a long
 * listing holds no more than it needs.
 *
 * <p>In container mode, it is one field of the container secret, with the container secret's
 * properties, as a field has none of its own.
 *
 * @param name the reference name: the Key Vault secret name without the path prefix, or the
 *     container secret's field name
 * @param enabled whether the secret is enabled; {@code null} when Key Vault did not say
 * @param expiresOn when the secret expires, or {@code null} for never
 * @param notBefore when the secret becomes active, or {@code null} for always
 */
record ListedSecret(
    String name,
    @Nullable Boolean enabled,
    @Nullable OffsetDateTime expiresOn,
    @Nullable OffsetDateTime notBefore) {

  /**
   * @param properties the secret's properties; {@code null} only defensively, as the SDK always
   *     returns them, and then listed as {@link SecretStatus#ACTIVE}
   */
  static ListedSecret of(final String name, final @Nullable SecretProperties properties) {
    return properties == null
        ? new ListedSecret(name, null, null, null)
        : new ListedSecret(
            name, properties.isEnabled(), properties.getExpiresOn(), properties.getNotBefore());
  }

  /**
   * @param now what the dates are compared with
   */
  SecretStatus status(final Instant now) {
    return SecretStates.of(enabled, expiresOn, notBefore, now);
  }
}

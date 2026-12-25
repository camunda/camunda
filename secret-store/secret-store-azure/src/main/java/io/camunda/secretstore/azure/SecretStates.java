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
 * The {@link SecretStatus} of a Key Vault secret, from its {@code enabled}, {@code expiresOn} and
 * {@code notBefore} properties. Key Vault treats both dates as informational, so the store applies
 * them itself. Resolution and listing share this rule, so a secret listed as {@link
 * SecretStatus#ACTIVE} is not refused for its state; it can still fail to resolve for its value.
 */
final class SecretStates {

  private SecretStates() {}

  /**
   * The state of a secret with these properties, by {@link #of(Boolean, OffsetDateTime,
   * OffsetDateTime, Instant)}.
   *
   * <p>A secret without properties is {@link SecretStatus#ACTIVE}, as resolution does not refuse
   * it. The SDK always returns properties, so that case is only defensive.
   *
   * @param now what the dates are compared with
   */
  static SecretStatus of(final @Nullable SecretProperties properties, final Instant now) {
    if (properties == null) {
      return SecretStatus.ACTIVE;
    }
    return of(properties.isEnabled(), properties.getExpiresOn(), properties.getNotBefore(), now);
  }

  /**
   * Disabled wins over expired, which wins over not active yet. A secret expires at its expiry date
   * and becomes active at its activation date.
   *
   * @param enabled whether the secret is enabled; {@code null} counts as enabled
   * @param expiresOn when the secret expires, or {@code null} for never
   * @param notBefore when the secret becomes active, or {@code null} for always
   * @param now what the dates are compared with
   */
  static SecretStatus of(
      final @Nullable Boolean enabled,
      final @Nullable OffsetDateTime expiresOn,
      final @Nullable OffsetDateTime notBefore,
      final Instant now) {
    if (Boolean.FALSE.equals(enabled)) {
      return SecretStatus.DISABLED;
    }
    if (expiresOn != null && !expiresOn.toInstant().isAfter(now)) {
      return SecretStatus.EXPIRED;
    }
    if (notBefore != null && notBefore.toInstant().isAfter(now)) {
      return SecretStatus.NOT_YET_ACTIVE;
    }
    return SecretStatus.ACTIVE;
  }

  /**
   * Why a secret with these properties is refused, or {@code null} when it is {@link
   * SecretStatus#ACTIVE} or, defensively, has no properties.
   *
   * @param subject names the secret, e.g. {@code "Secret api-key"}
   * @param now what the dates are compared with
   */
  static @Nullable String refusal(
      final String subject, final @Nullable SecretProperties properties, final Instant now) {
    if (properties == null) {
      return null;
    }
    return switch (of(properties, now)) {
      case ACTIVE -> null;
      case DISABLED -> disabledRefusal(subject);
      case EXPIRED -> refused(subject, "expired on " + properties.getExpiresOn().toInstant());
      case NOT_YET_ACTIVE ->
          refused(subject, "is not active until " + properties.getNotBefore().toInstant());
    };
  }

  /** The refusal of a disabled secret, which Key Vault answers with 403 rather than a bundle. */
  static String disabledRefusal(final String subject) {
    return refused(subject, "is disabled in Azure Key Vault");
  }

  private static String refused(final String subject, final String reason) {
    return subject + " " + reason + " and is refused";
  }
}

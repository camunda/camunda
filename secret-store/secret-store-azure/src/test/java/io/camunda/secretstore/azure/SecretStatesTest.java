/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static org.assertj.core.api.Assertions.assertThat;

import com.azure.security.keyvault.secrets.models.SecretProperties;
import io.camunda.secretstore.SecretStatus;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class SecretStatesTest {

  private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

  @Test
  void shouldReportADisabledSecretAsDisabledEvenWhenItIsAlsoExpired() {
    // given
    final var properties =
        new SecretProperties()
            .setEnabled(false)
            .setExpiresOn(NOW.minusSeconds(60).atOffset(ZoneOffset.UTC));

    // when
    final var status = SecretStates.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.DISABLED);
  }

  @Test
  void shouldReportASecretPastBothDatesAsExpiredRatherThanNotYetActive() {
    // given
    final var properties =
        new SecretProperties()
            .setEnabled(true)
            .setExpiresOn(NOW.minusSeconds(60).atOffset(ZoneOffset.UTC))
            .setNotBefore(NOW.plusSeconds(60).atOffset(ZoneOffset.UTC));

    // when
    final var status = SecretStates.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.EXPIRED);
  }

  @Test
  void shouldReportASecretWithoutDatesAsActive() {
    // given
    final var properties = new SecretProperties();

    // when
    final var status = SecretStates.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.ACTIVE);
  }

  @Test
  void shouldNotRefuseAnActiveSecretOrOneWithoutProperties() {
    // when
    final var active = SecretStates.refusal("Secret a", new SecretProperties(), NOW);
    final var withoutProperties = SecretStates.refusal("Secret a", null, NOW);

    // then
    assertThat(active).isNull();
    assertThat(withoutProperties).isNull();
  }

  @Test
  void shouldRefuseAnInactiveSecretNamingTheReason() {
    // given
    final var disabled = new SecretProperties().setEnabled(false);
    final var expired =
        new SecretProperties().setEnabled(true).setExpiresOn(NOW.atOffset(ZoneOffset.UTC));
    final var notYetActive =
        new SecretProperties()
            .setEnabled(true)
            .setNotBefore(NOW.plusSeconds(60).atOffset(ZoneOffset.UTC));

    // when / then — expiry is inclusive: a secret expiring now is refused
    assertThat(SecretStates.refusal("Secret a", disabled, NOW))
        .isEqualTo("Secret a is disabled in Azure Key Vault and is refused")
        .isEqualTo(SecretStates.disabledRefusal("Secret a"));
    assertThat(SecretStates.refusal("Secret a", expired, NOW))
        .isEqualTo("Secret a expired on 2026-06-01T12:00:00Z and is refused");
    assertThat(SecretStates.refusal("Container secret c", notYetActive, NOW))
        .isEqualTo("Container secret c is not active until 2026-06-01T12:01:00Z and is refused");
  }

  @Test
  void shouldReportASecretWithoutPropertiesAsActive() {
    // given — defensive: the SDK always returns a secret's properties
    final SecretProperties properties = null;

    // when
    final var status = SecretStates.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.ACTIVE);
  }

  @Test
  void shouldExpireASecretAtItsExpiryDate() {
    // given
    final var expiringNow = NOW;
    final var expiringLater = NOW.plusSeconds(1);

    // when
    final var atExpiry = stateOf(expiringNow, null);
    final var beforeExpiry = stateOf(expiringLater, null);

    // then
    assertThat(atExpiry).isEqualTo(SecretStatus.EXPIRED);
    assertThat(beforeExpiry).isEqualTo(SecretStatus.ACTIVE);
  }

  @Test
  void shouldActivateASecretAtItsActivationDate() {
    // given
    final var activeFromNow = NOW;
    final var activeFromLater = NOW.plusSeconds(1);

    // when
    final var atActivation = stateOf(null, activeFromNow);
    final var beforeActivation = stateOf(null, activeFromLater);

    // then
    assertThat(atActivation).isEqualTo(SecretStatus.ACTIVE);
    assertThat(beforeActivation).isEqualTo(SecretStatus.NOT_YET_ACTIVE);
  }

  private static SecretStatus stateOf(
      final @Nullable Instant expiresOn, final @Nullable Instant notBefore) {
    final var properties =
        new SecretProperties()
            .setEnabled(true)
            .setExpiresOn(utc(expiresOn))
            .setNotBefore(utc(notBefore));
    return SecretStates.of(properties, NOW);
  }

  private static @Nullable OffsetDateTime utc(final @Nullable Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}

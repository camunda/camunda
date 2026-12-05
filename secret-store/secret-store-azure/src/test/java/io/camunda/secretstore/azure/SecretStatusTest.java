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
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class SecretStatusTest {

  private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

  @Test
  void shouldReportADisabledSecretAsDisabledEvenWhenItIsAlsoExpired() {
    // given
    final var properties =
        new SecretProperties()
            .setEnabled(false)
            .setExpiresOn(NOW.minusSeconds(60).atOffset(ZoneOffset.UTC));

    // when
    final var status = SecretStatus.of(properties, NOW);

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
    final var status = SecretStatus.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.EXPIRED);
  }

  @Test
  void shouldReportASecretWithoutDatesAsActive() {
    // given
    final var properties = new SecretProperties();

    // when
    final var status = SecretStatus.of(properties, NOW);

    // then
    assertThat(status).isEqualTo(SecretStatus.ACTIVE);
  }

  @Test
  void shouldNotRefuseAnActiveSecretOrOneWithoutProperties() {
    // when
    final var active = SecretStatus.refusal("Secret a", new SecretProperties(), NOW);
    final var withoutProperties = SecretStatus.refusal("Secret a", null, NOW);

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
    assertThat(SecretStatus.refusal("Secret a", disabled, NOW))
        .isEqualTo("Secret a is disabled in Azure Key Vault and is refused")
        .isEqualTo(SecretStatus.disabledRefusal("Secret a"));
    assertThat(SecretStatus.refusal("Secret a", expired, NOW))
        .isEqualTo("Secret a expired on 2026-06-01T12:00:00Z and is refused");
    assertThat(SecretStatus.refusal("Container secret c", notYetActive, NOW))
        .isEqualTo("Container secret c is not active until 2026-06-01T12:01:00Z and is refused");
  }
}

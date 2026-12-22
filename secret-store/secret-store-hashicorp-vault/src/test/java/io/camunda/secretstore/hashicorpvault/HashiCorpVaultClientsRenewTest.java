/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.secretstore.SecretStoreUnavailableException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

final class HashiCorpVaultClientsRenewTest {

  private static final String RENEW_PATH = "/v1/auth/token/renew-self";

  @Test
  void shouldRenewOnTheTokenBackendWithTheClientsTokenAndReturnTheNewLease() throws Exception {
    // given: the auth mount is the sign-in's, not the token backend's
    try (final var vault =
            StubVault.http()
                .answering(
                    200,
                    "{\"auth\":{\"client_token\":\"t\",\"lease_duration\":30,\"renewable\":true}}");
        final var clients = new HashiCorpVaultClients(appRole(vault).build())) {
      final var client = clients.create("the-token");

      // when
      final var lease = clients.renew(client);

      // then
      assertThat(lease).isEqualTo(30);
      assertThat(vault.requests())
          .singleElement()
          .satisfies(
              request -> {
                assertThat(request.method()).isEqualTo("POST");
                assertThat(request.rawPath()).isEqualTo(RENEW_PATH);
                assertThat(request.header("X-vault-token")).containsExactly("the-token");
              });
    }
  }

  @Test
  void shouldReportAFailedRenewalWithTheStatusAndWithoutVaultsAnswer() throws Exception {
    // given: Vault refuses the token, and again answers as if it were sealed; both echo the token
    for (final var status : new int[] {403, 503}) {
      try (final var vault =
              StubVault.http().answering(status, "{\"errors\":[\"bad token the-token\"]}");
          final var clients = new HashiCorpVaultClients(appRole(vault).build())) {
        final var client = clients.create("the-token");

        // when
        assertThatThrownBy(() -> clients.renew(client))
            // then
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("HTTP " + status)
            .hasMessageNotContaining("the-token")
            .hasNoCause();
      }
    }
  }

  @Test
  void shouldRefuseARenewalWhoseAnswerHoldsNoTtlAsItWouldLookLikeATokenThatNeverExpires()
      throws Exception {
    // given: the driver reads each of these as a TTL of 0, which at sign-in means "never expires"
    for (final var answer :
        new String[] {
          "{}",
          "not json",
          "{\"auth\":{}}",
          "{\"auth\":{\"client_token\":\"t\",\"lease_duration\":0,\"renewable\":true}}"
        }) {
      try (final var vault = StubVault.http().answering(200, answer);
          final var clients = new HashiCorpVaultClients(appRole(vault).build())) {
        final var client = clients.create("the-token");

        // when
        assertThatThrownBy(() -> clients.renew(client))
            // then
            .as(answer)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("holds no TTL")
            .hasNoCause();
      }
    }
  }

  @Test
  void shouldBoundARenewalByTheCallTimeout() throws Exception {
    // given: Vault sends the headers and then stalls, which the driver's own timeout does not cover
    try (final var vault = StubVault.http().stallingBody()) {
      final var config = appRole(vault);
      config.callTimeout = Duration.ofMillis(500);
      try (final var clients = new HashiCorpVaultClients(config.build())) {
        final var client = clients.create("the-token");
        final long start = System.nanoTime();

        // when
        assertThatThrownBy(() -> clients.renew(client))
            // then
            .isInstanceOf(SecretStoreUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
      }
    }
  }

  private static TestConfig appRole(final StubVault vault) {
    return TestConfig.at(vault.address("http")).appRole("r", null, "ENV");
  }
}

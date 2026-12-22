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
import org.junit.jupiter.api.Test;

final class HashiCorpVaultClientsSignInTest {

  private static final String TOKEN_HEADER = "X-vault-token";

  @Test
  void shouldSignInWithAppRoleOnTheConfiguredAuthMount() throws Exception {
    // given
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("the-role", null, "ENV");
      config.authMount = "team/approle";
      config.namespace = "team-a";
      try (final var clients = new HashiCorpVaultClients(config.build())) {

        // when
        final var signedIn = clients.loginWithAppRole("the-role", "the-secret-id");
        final var client = signedIn.vault();
        client.logical().read(clients.fullPath("api-key"));

        // then: the login carried the credentials, the next call carries the issued token
        assertThat(vault.requests()).hasSize(2);
        final var login = vault.requests().get(0);
        assertThat(login.method()).isEqualTo("POST");
        assertThat(login.rawPath()).isEqualTo("/v1/auth/team/approle/login");
        assertThat(login.hasHeader(TOKEN_HEADER)).isFalse();
        assertThat(login.header("X-vault-namespace")).containsExactly("team-a");
        assertThat(login.body())
            .contains("\"role_id\":\"the-role\"", "\"secret_id\":\"the-secret-id\"");
        assertThat(vault.requests().get(1).header(TOKEN_HEADER)).containsExactly("signed-in-token");
        assertThat(signedIn.lease()).isEqualTo(60);
        assertThat(signedIn.renewable()).isTrue();
      }
    }
  }

  @Test
  void shouldSignInWithKubernetesOnTheConfiguredAuthMount() throws Exception {
    // given
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("the-role");
      config.authMount = "k8s/prod";
      try (final var clients = new HashiCorpVaultClients(config.build())) {

        // when
        final var client = clients.loginWithKubernetes("the-role", "the-jwt").vault();
        client.logical().read(clients.fullPath("api-key"));

        // then
        final var login = vault.requests().get(0);
        assertThat(login.rawPath()).isEqualTo("/v1/auth/k8s/prod/login");
        assertThat(login.body()).contains("\"role\":\"the-role\"", "\"jwt\":\"the-jwt\"");
        assertThat(vault.requests().get(1).header(TOKEN_HEADER)).containsExactly("signed-in-token");
      }
    }
  }

  @Test
  void shouldEncodeTheAuthMountInTheSignInPath() throws Exception {
    // given: a mount that would otherwise change the request URL
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "ENV");
      config.authMount = "my mount/50%";
      final var kubernetes = TestConfig.at(vault.address("http")).kubernetes("r");
      kubernetes.authMount = "my mount/50%";
      try (final var approle = new HashiCorpVaultClients(config.build());
          final var k8s = new HashiCorpVaultClients(kubernetes.build())) {

        // when
        approle.loginWithAppRole("r", "s");
        k8s.loginWithKubernetes("r", "j");

        // then
        assertThat(vault.requests())
            .extracting(StubVault.Request::rawPath)
            .containsExactly("/v1/auth/my%20mount/50%25/login", "/v1/auth/my%20mount/50%25/login");
      }
    }
  }

  @Test
  void shouldAcceptASignInAnswerWithoutARenewableFlag() throws Exception {
    // given
    try (final var vault =
            StubVault.http()
                .answering(
                    200, "{\"auth\":{\"client_token\":\"the-token\",\"lease_duration\":60}}");
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).appRole("r", null, "ENV").build())) {

      // when
      final var signedIn = clients.loginWithAppRole("r", "s");
      signedIn.vault().logical().read(clients.fullPath("api-key"));

      // then
      assertThat(signedIn.renewable()).isFalse();
      assertThat(signedIn.lease()).isEqualTo(60);
      assertThat(vault.requests().get(1).header(TOKEN_HEADER)).containsExactly("the-token");
    }
  }

  @Test
  void shouldReportARefusalWithoutVaultsAnswerWhenSigningInIsRefused() throws Exception {
    // given: Vault refuses, and its answer echoes the credential
    try (final var vault =
            StubVault.http().answering(403, "{\"errors\":[\"bad secret_id the-secret-id\"]}");
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).appRole("r", null, "ENV").build())) {

      // when
      assertThatThrownBy(() -> clients.loginWithAppRole("r", "the-secret-id"))
          // then
          .isInstanceOf(SignInRefusedException.class)
          .hasMessageContaining("HTTP 403")
          .hasMessageNotContaining("the-secret-id")
          .hasNoCause();
    }
  }

  @Test
  void shouldReportAnUnavailableStoreWhenVaultFailsToAnswerSignIn() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).appRole("r", null, "ENV").build())) {

      // when
      assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
          // then: a refusal is not an outage
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("HTTP 503");
    }
  }

  @Test
  void shouldTellEveryRefusalFromAnOutage() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).appRole("r", null, "ENV").build())) {

      for (final int status : new int[] {400, 401, 403}) {
        vault.answering(status, "{\"errors\":[\"no\"]}");

        // when
        assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
            // then
            .as("HTTP %d", status)
            .isInstanceOf(SignInRefusedException.class)
            .hasMessageContaining("HTTP " + status);
      }
    }
  }

  @Test
  void shouldNotFollowAStandbysRedirectAndReportAnOutage() throws Exception {
    // given: a standby node answers a login with a redirect to the active one
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).appRole("r", null, "ENV").build())) {
      vault.redirectingTo(307, vault.address("http") + "/active");

      // when
      assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
          // then: the credential was sent once, to the node that was asked
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("HTTP 307");
      assertThat(vault.requests()).hasSize(1);
    }
  }

  @Test
  void shouldReportAnUnavailableStoreWhenTheAnswerHasNoAuthBlockOrIsNotJson() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).kubernetes("r").build())) {

      for (final var body : new String[] {"{\"data\":{}}", "<html>proxy error</html>"}) {
        vault.answering(200, body);

        // when
        assertThatThrownBy(() -> clients.loginWithKubernetes("r", "j"))
            // then
            .as(body)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("holds no token")
            .hasMessageNotContaining("proxy error");
      }
    }
  }

  @Test
  void shouldReportAnUnavailableStoreWhenTheAnswerHoldsNoToken() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(200, "{\"auth\":{\"client_token\":\"\"}}");
        final var clients =
            new HashiCorpVaultClients(
                TestConfig.at(vault.address("http")).kubernetes("r").build())) {

      // when
      assertThatThrownBy(() -> clients.loginWithKubernetes("r", "j"))
          // then
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("holds no token");
    }
  }
}

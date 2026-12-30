/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretStoreUnavailableException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultSecretStoreTest {

  @TempDir private Path tempDir;

  @Test
  void shouldFanOutOneNamePerCallWhenEveryReferenceIsItsOwnEntry() {
    // when
    try (final var store = HashiCorpVaultSecretStore.fromConfig(config(null, null))) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(1);
    }
  }

  @Test
  void shouldCoverEveryNameInOneCallInContainerMode() {
    // when
    try (final var store = HashiCorpVaultSecretStore.fromConfig(config("camunda-secrets", null))) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(Integer.MAX_VALUE);
    }
  }

  @Test
  void shouldListNoNamesUntilListingIsImplemented() {
    // given
    try (final var store = signedInStore("token-1", null)) {

      // when
      await()
          .untilAsserted(
              () -> assertThatCode(() -> store.resolve(Set.of())).doesNotThrowAnyException());

      // then
      assertThat(store.list()).isEmpty();
    }
  }

  @Test
  void shouldReportEveryNameAsNotFoundInContainerModeUntilItIsImplemented() {
    // given
    try (final var store = signedInStore("token-1", "camunda-secrets")) {
      await()
          .untilAsserted(
              () -> assertThatCode(() -> store.resolve(Set.of())).doesNotThrowAnyException());

      // when
      final var results = store.resolve(Set.of("a", "b"));

      // then
      assertThat(results).containsOnlyKeys("a", "b");
      assertThat(results.values())
          .allSatisfy(
              result ->
                  assertThat(result)
                      .isInstanceOfSatisfying(
                          Failed.class,
                          failed ->
                              assertThat(failed.code()).isEqualTo(SecretErrorCode.NOT_FOUND)));
    }
  }

  @Test
  void shouldRefuseToBuildWithACaBundleWithNoCertificate() throws Exception {
    // given
    final var empty = Files.writeString(tempDir.resolve("empty.pem"), "");

    // when
    assertThatThrownBy(() -> HashiCorpVaultSecretStore.fromConfig(config(null, empty.toString())))
        // then
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ca-bundle-path");
  }

  @Test
  void shouldStopCallingVaultOnceClosed() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(TestConfig.at(vault.address("http")).build())) {
      final var config = TestConfig.at(vault.address("http")).build();
      final var session = new HashiCorpVaultSession(config, clients, name -> null);
      final var store =
          new HashiCorpVaultSecretStore(
              new OneByOneSecretResolver(config, clients, session), clients, session);
      final var client = clients.create("store-token");

      // when
      store.close();

      // then
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          .isInstanceOf(Exception.class);
      assertThat(vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldReportUnavailableUntilSignedIn() throws Exception {
    // given: Vault is sealed, so signing in keeps failing
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var store =
            HashiCorpVaultSecretStore.fromConfig(
                TestConfig.at(vault.address("http")).appRole("r", null, "SECRET_ID").build(),
                name -> "the-secret-id")) {

      // when / then: never a NullPointerException
      assertThatThrownBy(() -> store.resolve(Set.of("a")))
          .isInstanceOf(SecretStoreUnavailableException.class);
      assertThatThrownBy(store::list).isInstanceOf(SecretStoreUnavailableException.class);

      // and once Vault is unsealed, the store recovers by itself. A second sign-in request proves
      // the first was refused, so the store really goes from unavailable to available
      await().atMost(Duration.ofSeconds(10)).until(() -> vault.requests().size() >= 2);
      vault.answering(200, StubVault.OK_BODY);
      await()
          .atMost(Duration.ofSeconds(10))
          .ignoreException(SecretStoreUnavailableException.class)
          .untilAsserted(() -> store.resolve(Set.of("a")));
    }
  }

  /** Never calls {@code resolve} for a name in one-by-one mode: that reads {@code address}. */
  private static HashiCorpVaultSecretStore signedInStore(
      final String token, final @Nullable String containerPath) {
    final var config = TestConfig.valid();
    config.containerPath = containerPath;
    config.tokenFile = null;
    config.tokenEnv = "TOKEN";
    return HashiCorpVaultSecretStore.fromConfig(config.build(), name -> token);
  }

  private static HashiCorpVaultStoreConfig config(
      final @Nullable String containerPath, final @Nullable String caBundlePath) {
    final var config = TestConfig.valid().kubernetes("camunda");
    config.containerPath = containerPath;
    config.caBundlePath = caBundlePath;
    return config.build();
  }
}

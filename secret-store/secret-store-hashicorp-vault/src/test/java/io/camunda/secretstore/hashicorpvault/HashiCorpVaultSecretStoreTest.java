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

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import java.nio.file.Files;
import java.nio.file.Path;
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
  void shouldReportEveryNameAsNotFoundUntilResolutionIsImplemented() {
    // given
    try (final var store = HashiCorpVaultSecretStore.fromConfig(config(null, null))) {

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
      assertThat(store.list()).isEmpty();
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
            new HashiCorpVaultClients(TestConfig.at(vault.address("http")).build());
        final var store = new HashiCorpVaultSecretStore(new OneByOneSecretResolver(), clients)) {
      final var client = clients.create("store-token");

      // when
      store.close();

      // then
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          .isInstanceOf(Exception.class);
      assertThat(vault.requests()).isEmpty();
    }
  }

  private static HashiCorpVaultStoreConfig config(
      final @Nullable String containerPath, final @Nullable String caBundlePath) {
    final var config = TestConfig.valid().kubernetes("camunda");
    config.containerPath = containerPath;
    config.caBundlePath = caBundlePath;
    return config.build();
  }
}

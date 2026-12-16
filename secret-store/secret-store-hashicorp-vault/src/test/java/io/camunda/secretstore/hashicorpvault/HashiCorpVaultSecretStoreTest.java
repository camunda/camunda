/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

final class HashiCorpVaultSecretStoreTest {

  private static final String ADDRESS = "https://vault.example.com:8200";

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

  private static HashiCorpVaultStoreConfig config(
      final @Nullable String containerPath, final @Nullable String caBundlePath) {
    final var defaults = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.KUBERNETES);
    return new HashiCorpVaultStoreConfig(
        defaults.address(),
        defaults.allowInsecure(),
        defaults.namespace(),
        defaults.kvVersion(),
        defaults.mount(),
        defaults.pathPrefix(),
        containerPath,
        defaults.field(),
        defaults.authMethod(),
        defaults.authMount(),
        "camunda",
        defaults.secretIdFile(),
        defaults.secretIdEnv(),
        defaults.jwtPath(),
        defaults.tokenFile(),
        defaults.tokenEnv(),
        caBundlePath,
        defaults.callTimeout());
  }
}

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

import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import java.time.Duration;
import org.junit.jupiter.api.Test;

final class HashiCorpVaultStoreConfigTest {

  private static final String ADDRESS = "https://vault.example.com:8200";

  @Test
  void shouldDefaultEverySettingButAddressAndAuthMethod() {
    // when
    final var config = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.KUBERNETES);

    // then
    assertThat(config.address()).isEqualTo(ADDRESS);
    assertThat(config.allowInsecure()).isFalse();
    assertThat(config.namespace()).isNull();
    assertThat(config.kvVersion()).isEqualTo(2);
    assertThat(config.mount()).isEqualTo("secret");
    assertThat(config.pathPrefix()).isNull();
    assertThat(config.containerPath()).isNull();
    assertThat(config.field()).isEqualTo("value");
    assertThat(config.authMethod()).isEqualTo(AuthMethod.KUBERNETES);
    assertThat(config.authMount()).isEqualTo("kubernetes");
    assertThat(config.role()).isNull();
    assertThat(config.secretIdFile()).isNull();
    assertThat(config.secretIdEnv()).isNull();
    assertThat(config.jwtPath()).isEqualTo("/var/run/secrets/kubernetes.io/serviceaccount/token");
    assertThat(config.tokenFile()).isNull();
    assertThat(config.tokenEnv()).isNull();
    assertThat(config.caBundlePath()).isNull();
    assertThat(config.callTimeout()).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  void shouldDefaultTheAuthMountToTheMethodsConventionalPath() {
    // when
    final var kubernetes = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.KUBERNETES);
    final var appRole = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.APPROLE);
    final var token = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.TOKEN);

    // then
    assertThat(kubernetes.authMount()).isEqualTo("kubernetes");
    assertThat(appRole.authMount()).isEqualTo("approle");
    assertThat(token.authMount()).isEqualTo("token");
  }

  @Test
  void shouldRefuseACallTimeoutThatIsNotPositive() {
    // when / then
    assertThatThrownBy(() -> withCallTimeout(Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("callTimeout must be positive");
    assertThatThrownBy(() -> withCallTimeout(Duration.ofSeconds(-1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("callTimeout must be positive");
  }

  private static HashiCorpVaultStoreConfig withCallTimeout(final Duration callTimeout) {
    final var defaults = HashiCorpVaultStoreConfig.of(ADDRESS, AuthMethod.KUBERNETES);
    return new HashiCorpVaultStoreConfig(
        defaults.address(),
        defaults.allowInsecure(),
        defaults.namespace(),
        defaults.kvVersion(),
        defaults.mount(),
        defaults.pathPrefix(),
        defaults.containerPath(),
        defaults.field(),
        defaults.authMethod(),
        defaults.authMount(),
        defaults.role(),
        defaults.secretIdFile(),
        defaults.secretIdEnv(),
        defaults.jwtPath(),
        defaults.tokenFile(),
        defaults.tokenEnv(),
        defaults.caBundlePath(),
        callTimeout);
  }
}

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

import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

final class HashiCorpVaultStoreConfigTest {

  @Test
  void shouldDefaultTheAuthMountToTheMethodsConventionalPath() {
    // when / then
    assertThat(AuthMethod.KUBERNETES.defaultMount()).isEqualTo("kubernetes");
    assertThat(AuthMethod.APPROLE.defaultMount()).isEqualTo("approle");
    assertThat(AuthMethod.TOKEN.defaultMount()).isEqualTo("token");
  }

  @Test
  void shouldAcceptAValidConfigForEverySignInMethod() {
    // given
    final var token = TestConfig.valid();
    final var tokenFromEnv = TestConfig.valid();
    tokenFromEnv.tokenFile = null;
    tokenFromEnv.tokenEnv = "VAULT_STORE_TOKEN";
    final var appRoleFromFile = TestConfig.valid().appRole("role-id", "/etc/secret-id", null);
    final var appRoleFromEnv = TestConfig.valid().appRole("role-id", null, "SECRET_ID");
    final var kubernetes = TestConfig.valid().kubernetes("camunda");

    // when / then
    Stream.of(token, tokenFromEnv, appRoleFromFile, appRoleFromEnv, kubernetes)
        .forEach(config -> assertThatCode(config::build).doesNotThrowAnyException());
  }

  @Test
  void shouldAcceptEverySettingAtItsBoundary() {
    // given
    final var config = TestConfig.at("http://localhost:8200");
    config.namespace = "team-a/prod";
    config.kvVersion = 1;
    config.mount = "kv/team-a";
    config.pathPrefix = "camunda/";
    config.containerPath = "apps/all-secrets";
    config.authMount = "auth/kubernetes-eu";
    config.callTimeout = Duration.ofNanos(1);

    // when / then
    assertThatCode(config::build).doesNotThrowAnyException();
  }

  @Test
  void shouldAcceptAnAddressWithAPathForAServerBehindAProxy() {
    // given
    final var config = TestConfig.at("https://proxy.example.com/vault");

    // when / then
    assertThatCode(config::build).doesNotThrowAnyException();
  }

  @Test
  void shouldAcceptALongCallTimeoutLikeTheOtherStores() {
    // given
    final var config = TestConfig.valid();
    config.callTimeout = Duration.ofMinutes(10);

    // when / then
    assertThatCode(config::build).doesNotThrowAnyException();
  }

  @TestFactory
  Stream<DynamicTest> shouldRefuseAnInvalidSettingNamingIt() {
    return invalidSettings()
        .map(
            invalid ->
                DynamicTest.dynamicTest(
                    invalid.description(),
                    () -> {
                      // given
                      final var config = TestConfig.valid();
                      invalid.change().accept(config);

                      // when
                      assertThatThrownBy(config::build)
                          // then
                          .isInstanceOf(IllegalArgumentException.class)
                          .hasMessage(invalid.message());
                    }));
  }

  @TestFactory
  Stream<DynamicTest> shouldNeverRepeatTheAddressWhenRefusingIt() {
    return Stream.of(
            "https://user:s3cr3t@vault.example.com",
            "https://vault.example.com?token=s3cr3t",
            "https://vault.example.com#s3cr3t",
            "s3cr3t not a url")
        .map(
            address ->
                DynamicTest.dynamicTest(
                    address,
                    () -> {
                      // given
                      final var config = TestConfig.at(address);

                      // when
                      assertThatThrownBy(config::build)
                          // then
                          .isInstanceOf(IllegalArgumentException.class)
                          .message()
                          .startsWith("address ")
                          .doesNotContain("s3cr3t");
                    }));
  }

  @TestFactory
  Stream<DynamicTest> shouldRefuseAPathThatCouldLeaveItsMount() {
    return Stream.of("mount", "path-prefix", "container-path", "auth-mount")
        .flatMap(
            setting ->
                Stream.of(
                        "/kv",
                        "kv//team",
                        "kv/./team",
                        "kv/../team",
                        "..",
                        ".",
                        "kv?x=1",
                        "kv#x",
                        "kv/team//")
                    .map(
                        path ->
                            DynamicTest.dynamicTest(
                                setting + " " + path,
                                () -> {
                                  // given
                                  final var config = TestConfig.valid();
                                  setPath(config, setting, path);

                                  // when
                                  assertThatThrownBy(config::build)
                                      // then
                                      .isInstanceOf(IllegalArgumentException.class)
                                      .message()
                                      .startsWith(setting + " must");
                                })));
  }

  @TestFactory
  Stream<DynamicTest> shouldRefuseATrailingSlashOutsideThePathPrefix() {
    return Stream.of("mount", "container-path", "auth-mount")
        .map(
            setting ->
                DynamicTest.dynamicTest(
                    setting,
                    () -> {
                      // given
                      final var config = TestConfig.valid();
                      setPath(config, setting, "kv/");

                      // when
                      assertThatThrownBy(config::build)
                          // then
                          .isInstanceOf(IllegalArgumentException.class)
                          .hasMessage(
                              setting
                                  + " must not contain empty, '.' or '..' segments or end with"
                                  + " '/'");
                    }));
  }

  private static void setPath(final TestConfig config, final String setting, final String path) {
    switch (setting) {
      case "mount" -> config.mount = path;
      case "path-prefix" -> config.pathPrefix = path;
      case "container-path" -> config.containerPath = path;
      case "auth-mount" -> config.authMount = path;
      default -> throw new IllegalArgumentException(setting);
    }
  }

  private static Stream<Invalid> invalidSettings() {
    return Stream.of(
        refused(
            "blank address",
            c -> c.address = " ",
            // checked first so that the host's VAULT_ADDR is never used
            "address must be set"),
        refused(
            "relative address",
            c -> c.address = "vault.example.com:8200/v1",
            "address must be an absolute URL with a host"),
        refused(
            "address without host",
            c -> c.address = "https:///v1",
            "address must be an absolute URL with a host"),
        refused(
            "http without allow-insecure",
            c -> c.address = "http://vault.example.com:8200",
            "address must use https; plain http is only accepted with allow-insecure"),
        refused(
            "another scheme", c -> c.address = "ftp://vault.example.com", "address must use https"),
        refused(
            "user info in address",
            c -> c.address = "https://user:pass@vault.example.com",
            "address must not contain user info; credentials come only from a file or an"
                + " environment variable"),
        refused(
            "query in address",
            c -> c.address = "https://vault.example.com?x=1",
            "address must not contain a query or a fragment"),
        refused(
            "fragment in address",
            c -> c.address = "https://vault.example.com#x",
            "address must not contain a query or a fragment"),
        refused(
            // a second spelling of one proxy route would hide that two stores share it
            "empty segment in the address path",
            c -> c.address = "https://proxy.example.com//team-a",
            "address must not contain empty, '.' or '..' path segments"),
        refused(
            "dot segment in the address path",
            c -> c.address = "https://proxy.example.com/./team-a",
            "address must not contain empty, '.' or '..' path segments"),
        refused(
            // a proxy decodes it, so it would be a second spelling of one route
            "percent-encoded character in the address path",
            c -> c.address = "https://proxy.example.com/team%2Da",
            "address must not contain percent-encoded characters"),
        refused(
            "dot-dot segment in the address path",
            c -> c.address = "https://proxy.example.com/a/../team-a",
            "address must not contain empty, '.' or '..' path segments"),
        refused("empty namespace", c -> c.namespace = "", "namespace must not be blank when set"),
        refused("blank namespace", c -> c.namespace = "  ", "namespace must not be blank when set"),
        refused(
            // Vault reads it as team-a, so a second spelling would hide a shared namespace
            "namespace with a trailing slash",
            c -> c.namespace = "team-a/",
            "namespace must not start or end with '/'"),
        refused(
            // Vault strips a leading slash too
            "namespace with a leading slash",
            c -> c.namespace = "/team-a",
            "namespace must not start or end with '/'"),
        refused(
            "namespace with an empty segment",
            c -> c.namespace = "team-a//prod",
            "namespace must not contain empty, '.' or '..' segments"),
        refused(
            "namespace with a dot-dot segment",
            c -> c.namespace = "team-a/../prod",
            "namespace must not contain empty, '.' or '..' segments"),
        refused(
            "token sign-in with a secret-id-env left over",
            c -> c.secretIdEnv = "SECRET_ID",
            "secret-id-env is not used by auth-method token; remove it"),
        refused(
            "token sign-in with a secret-id-file left over",
            c -> c.secretIdFile = "/etc/secret-id",
            "secret-id-file is not used by auth-method token; remove it"),
        refused(
            "AppRole with a token-env left over",
            c -> c.appRole("role-id", "/etc/secret-id", null).tokenEnv = "VAULT_STORE_TOKEN",
            "token-env is not used by auth-method approle; remove it"),
        refused(
            "AppRole with a token-file left over",
            c -> c.appRole("role-id", "/etc/secret-id", null).tokenFile = "/etc/token",
            "token-file is not used by auth-method approle; remove it"),
        refused(
            "Kubernetes with a secret-id-file left over",
            c -> c.kubernetes("camunda").secretIdFile = "/etc/secret-id",
            "secret-id-file is not used by auth-method kubernetes; remove it"),
        refused(
            "Kubernetes with a token-env left over",
            c -> c.kubernetes("camunda").tokenEnv = "VAULT_STORE_TOKEN",
            "token-env is not used by auth-method kubernetes; remove it"),
        refused("blank jwt-path for another method", c -> c.jwtPath = " ", "jwt-path must be set"),
        refused("kv-version 0", c -> c.kvVersion = 0, "kv-version must be 1 or 2, but was 0"),
        refused("kv-version 3", c -> c.kvVersion = 3, "kv-version must be 1 or 2, but was 3"),
        refused("empty mount", c -> c.mount = "", "mount must be set"),
        refused("blank field", c -> c.field = " ", "field must be set"),
        refused(
            "no auth-method",
            c -> c.authMethod = null,
            "auth-method must be set (kubernetes, approle or token)"),
        refused(
            "AppRole without role",
            c -> c.appRole(null, "/etc/secret-id", null),
            "role must be set"),
        refused(
            "AppRole without a secret id source",
            c -> c.appRole("role-id", null, null),
            "secret-id-file or secret-id-env: exactly one must be set for auth-method approle"),
        refused(
            "AppRole with both secret id sources",
            c -> c.appRole("role-id", "/etc/secret-id", "SECRET_ID"),
            "secret-id-file or secret-id-env: exactly one must be set for auth-method approle"),
        refused(
            "AppRole with a blank secret-id-env",
            c -> c.appRole("role-id", "/etc/secret-id", " "),
            "secret-id-env must not be blank when set"),
        refused(
            "AppRole with a blank secret-id-file",
            c -> c.appRole("role-id", "", null),
            "secret-id-file must not be blank when set"),
        refused("Kubernetes without role", c -> c.kubernetes(" "), "role must be set"),
        refused(
            "Kubernetes with a blank jwt-path",
            c -> c.kubernetes("camunda").jwtPath = "",
            "jwt-path must be set"),
        refused(
            "TOKEN without a token source",
            c -> c.tokenFile = null,
            "token-file or token-env: exactly one must be set for auth-method token"),
        refused(
            "TOKEN with both token sources",
            c -> c.tokenEnv = "VAULT_STORE_TOKEN",
            "token-file or token-env: exactly one must be set for auth-method token"),
        refused(
            "TOKEN with a blank token-file",
            c -> c.tokenFile = " ",
            "token-file must not be blank when set"),
        refused(
            "TOKEN with a blank token-env",
            c -> {
              c.tokenFile = null;
              c.tokenEnv = "";
            },
            "token-env must not be blank when set"),
        refused(
            "blank ca-bundle-path",
            c -> c.caBundlePath = " ",
            "ca-bundle-path must not be blank when set"),
        refused(
            "zero call-timeout",
            c -> c.callTimeout = Duration.ZERO,
            "call-timeout must be positive, but was PT0S"),
        refused(
            "negative call-timeout",
            c -> c.callTimeout = Duration.ofSeconds(-1),
            "call-timeout must be positive, but was PT-1S"),
        refused(
            "missing call-timeout",
            c -> c.callTimeout = null,
            "call-timeout must be positive, but was null"));
  }

  private static Invalid refused(
      final String description, final Consumer<TestConfig> change, final String message) {
    return new Invalid(description, change, message);
  }

  private record Invalid(String description, Consumer<TestConfig> change, String message) {}
}

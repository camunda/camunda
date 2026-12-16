/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * Builds a {@link HashiCorpVaultStoreConfig} for tests: valid by default (token sign-in from a
 * file, against an https address), so a test only sets what it is about.
 */
final class TestConfig {

  static final String ADDRESS = "https://vault.example.com:8200";

  String address = ADDRESS;
  boolean allowInsecure;
  @Nullable String namespace;
  int kvVersion = HashiCorpVaultStoreConfig.DEFAULT_KV_VERSION;
  String mount = HashiCorpVaultStoreConfig.DEFAULT_MOUNT;
  @Nullable String pathPrefix;
  @Nullable String containerPath;
  String field = HashiCorpVaultStoreConfig.DEFAULT_FIELD;
  @Nullable AuthMethod authMethod = AuthMethod.TOKEN;
  String authMount = AuthMethod.TOKEN.defaultMount();
  @Nullable String role;
  @Nullable String secretIdFile;
  @Nullable String secretIdEnv;
  String jwtPath = HashiCorpVaultStoreConfig.DEFAULT_JWT_PATH;
  @Nullable String tokenFile = "/etc/camunda/vault/token";
  @Nullable String tokenEnv;
  @Nullable String caBundlePath;
  @Nullable Duration callTimeout = HashiCorpVaultStoreConfig.DEFAULT_CALL_TIMEOUT;

  static TestConfig valid() {
    return new TestConfig();
  }

  /** A valid config for the given address; an {@code http} one is allowed as insecure. */
  static TestConfig at(final String address) {
    final var config = new TestConfig();
    config.address = address;
    config.allowInsecure = address.startsWith("http:");
    return config;
  }

  TestConfig appRole(
      final @Nullable String role,
      final @Nullable String secretIdFile,
      final @Nullable String secretIdEnv) {
    authMethod = AuthMethod.APPROLE;
    authMount = AuthMethod.APPROLE.defaultMount();
    this.role = role;
    this.secretIdFile = secretIdFile;
    this.secretIdEnv = secretIdEnv;
    tokenFile = null;
    return this;
  }

  TestConfig kubernetes(final @Nullable String role) {
    authMethod = AuthMethod.KUBERNETES;
    authMount = AuthMethod.KUBERNETES.defaultMount();
    this.role = role;
    tokenFile = null;
    return this;
  }

  @SuppressWarnings("DataFlowIssue") // tests pass invalid values on purpose
  HashiCorpVaultStoreConfig build() {
    return new HashiCorpVaultStoreConfig(
        address,
        allowInsecure,
        namespace,
        kvVersion,
        mount,
        pathPrefix,
        containerPath,
        field,
        authMethod,
        authMount,
        role,
        secretIdFile,
        secretIdEnv,
        jwtPath,
        tokenFile,
        tokenEnv,
        caBundlePath,
        callTimeout);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * Configuration for a {@link HashiCorpVaultSecretStore}.
 *
 * <p>No credential is accepted here by design: only where one is read from (a file or an
 * environment variable name).
 *
 * <p>Only the Kubernetes method is free of a credential in the Camunda configuration. AppRole needs
 * a {@code secret_id}, which the operator must provide in a file or an environment variable, and
 * token sign-in needs the token itself.
 *
 * @param address the base URL of the HashiCorp Vault (or OpenBao) server, for example {@code
 *     https://vault.example.com:8200}
 * @param allowInsecure allow a plain {@code http} address, for local development only
 * @param namespace the Vault Enterprise or OpenBao namespace, sent with every call, signing in
 *     included; {@code null} for none
 * @param kvVersion the version of the KV secrets engine mounted at {@code mount}, {@code 1} or
 *     {@code 2}
 * @param mount the mount path of the KV secrets engine, for example {@code secret} or {@code
 *     kv/team-a}
 * @param pathPrefix the path inside the mount under which every entry lives, for example {@code
 *     camunda/}; {@code null} for the root of the mount, which {@link #pathPrefixOrEmpty()} reports
 *     as the empty string
 * @param containerPath opt-in: when set, every reference is a field of this one entry, under {@code
 *     pathPrefix}, instead of its own entry; {@code null} keeps one entry per reference
 * @param field the field read from each entry when every reference is its own entry; not used with
 *     a {@code containerPath}
 * @param authMethod how the store signs in
 * @param authMount the mount path of the auth method; token sign-in makes no call, so it is not
 *     used for it
 * @param role the Kubernetes role name, or the AppRole {@code role_id}
 * @param secretIdFile AppRole: the file holding the {@code secret_id}
 * @param secretIdEnv AppRole: the environment variable holding the {@code secret_id}
 * @param jwtPath Kubernetes: the file holding the service account token
 * @param tokenFile token sign-in: the file holding the token
 * @param tokenEnv token sign-in: the environment variable holding the token
 * @param caBundlePath a PEM file with the CA certificates to trust for {@code address}, instead of
 *     the JVM's; {@code null} for the JVM's
 * @param callTimeout how long a call to Vault is waited for, reading the whole answer included:
 *     past it the caller stops waiting and requests an interrupt of the call. The background
 *     resolution calls this store from an IO-bound actor thread shared with every partition's
 *     exporter, so an unbounded call there stalls exporting broker-wide (camunda/camunda#62869)
 */
public record HashiCorpVaultStoreConfig(
    String address,
    boolean allowInsecure,
    @Nullable String namespace,
    int kvVersion,
    String mount,
    @Nullable String pathPrefix,
    @Nullable String containerPath,
    String field,
    AuthMethod authMethod,
    String authMount,
    @Nullable String role,
    @Nullable String secretIdFile,
    @Nullable String secretIdEnv,
    String jwtPath,
    @Nullable String tokenFile,
    @Nullable String tokenEnv,
    @Nullable String caBundlePath,
    Duration callTimeout) {

  /** Default KV secrets engine version: version 2 is what {@code vault server -dev} mounts. */
  public static final int DEFAULT_KV_VERSION = 2;

  /** Default KV mount path: where {@code vault server -dev} mounts its KV engine. */
  public static final String DEFAULT_MOUNT = "secret";

  /** Default field read from each entry when every reference is its own entry. */
  public static final String DEFAULT_FIELD = "value";

  /** Where Kubernetes mounts a pod's service account token. */
  public static final String DEFAULT_JWT_PATH =
      "/var/run/secrets/kubernetes.io/serviceaccount/token";

  /**
   * Default upper bound on one call, matching the AWS, GCP and Azure stores, so that a store that
   * has stopped answering is reported unavailable within a few resolution cycles.
   */
  public static final Duration DEFAULT_CALL_TIMEOUT = Duration.ofSeconds(5);

  /**
   * Checks every setting, so that every path into the store is checked once.
   *
   * @throws IllegalArgumentException if a setting can never work or is not safe, naming the setting
   *     by its property name, such as {@code kv-version}; see {@link HashiCorpVaultSettingsRules}
   */
  public HashiCorpVaultStoreConfig {
    HashiCorpVaultSettingsRules.address(address, allowInsecure);
    HashiCorpVaultSettingsRules.namespace(namespace);
    HashiCorpVaultSettingsRules.kvVersion(kvVersion);
    HashiCorpVaultSettingsRules.path("mount", mount, false);
    if (pathPrefix != null) {
      HashiCorpVaultSettingsRules.path("path-prefix", pathPrefix, true);
    }
    if (containerPath != null) {
      HashiCorpVaultSettingsRules.path("container-path", containerPath, false);
    }
    HashiCorpVaultSettingsRules.notBlank("field", field);
    HashiCorpVaultSettingsRules.path("auth-mount", authMount, false);
    HashiCorpVaultSettingsRules.signIn(
        authMethod, role, secretIdFile, secretIdEnv, jwtPath, tokenFile, tokenEnv);
    HashiCorpVaultSettingsRules.optionalNotBlank("ca-bundle-path", caBundlePath);
    HashiCorpVaultSettingsRules.callTimeout(callTimeout);
  }

  /** The path prefix, the empty string for the root of the mount. */
  public String pathPrefixOrEmpty() {
    return pathPrefix == null ? "" : pathPrefix;
  }

  /** How the store signs in to HashiCorp Vault. */
  public enum AuthMethod {
    /** With the pod's service account token. */
    KUBERNETES("kubernetes"),
    /** With an AppRole {@code role_id} and {@code secret_id}. */
    APPROLE("approle"),
    /** With a static token, for development and testing. */
    TOKEN("token");

    private final String defaultMount;

    AuthMethod(final String defaultMount) {
      this.defaultMount = defaultMount;
    }

    /** The path Vault mounts this auth method at unless told otherwise. */
    public String defaultMount() {
      return defaultMount;
    }
  }
}

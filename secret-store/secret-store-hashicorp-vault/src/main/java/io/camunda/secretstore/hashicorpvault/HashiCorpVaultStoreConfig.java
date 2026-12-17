/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Configuration for a {@link HashiCorpVaultSecretStore}.
 *
 * <p>No credential is accepted here by design: only where one is read from (a file or an
 * environment variable name). Binding and validating these settings is camunda/camunda#71198.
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
 *     camunda/}; {@code null} for the root of the mount
 * @param containerPath opt-in: when set, every reference is a field of this one entry, under {@code
 *     pathPrefix}, instead of its own entry; {@code null} keeps one entry per reference
 * @param field the field read from each entry when every reference is its own entry
 * @param authMethod how the store signs in
 * @param authMount the mount path of the auth method
 * @param role the Kubernetes role name, or the AppRole {@code role_id}
 * @param secretIdFile AppRole: the file holding the {@code secret_id}
 * @param secretIdEnv AppRole: the environment variable holding the {@code secret_id}
 * @param jwtPath Kubernetes: the file holding the service account token
 * @param tokenFile token sign-in: the file holding the token
 * @param tokenEnv token sign-in: the environment variable holding the token
 * @param caBundlePath a PEM file with the CA certificates to trust for {@code address}, instead of
 *     the JVM's; {@code null} for the JVM's
 * @param callTimeout upper bound on connecting to Vault and on waiting for each answer's headers;
 *     reading an answer's body is not bounded. The background resolution calls this store from an
 *     IO-bound actor thread shared with every partition's exporter, so an unbounded call there
 *     stalls exporting broker-wide (camunda/camunda#62869)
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

  public HashiCorpVaultStoreConfig {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(mount, "mount");
    Objects.requireNonNull(field, "field");
    Objects.requireNonNull(authMethod, "authMethod");
    Objects.requireNonNull(authMount, "authMount");
    Objects.requireNonNull(jwtPath, "jwtPath");
    // the client derives its timeouts from it, and a zero or negative timeout would disable them
    if (callTimeout == null || !callTimeout.isPositive()) {
      throw new IllegalArgumentException("callTimeout must be positive, but was " + callTimeout);
    }
  }

  /**
   * Creates a config for the given server and sign-in method with every other setting at its
   * default: https only, no namespace, KV version 2 mounted at {@code secret}, one entry per
   * reference with its value in field {@code value}, the method's conventional auth mount, the
   * pod's service account token for Kubernetes, the JVM's CAs, and a 5 second call timeout.
   */
  public static HashiCorpVaultStoreConfig of(final String address, final AuthMethod authMethod) {
    return new HashiCorpVaultStoreConfig(
        address,
        false,
        null,
        DEFAULT_KV_VERSION,
        DEFAULT_MOUNT,
        null,
        null,
        DEFAULT_FIELD,
        authMethod,
        authMethod.defaultMount(),
        null,
        null,
        null,
        DEFAULT_JWT_PATH,
        null,
        null,
        null,
        DEFAULT_CALL_TIMEOUT);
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

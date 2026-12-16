/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretStore;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@link SecretStore} backed by a HashiCorp Vault KV secrets engine.
 *
 * <p>How a reference is looked up is delegated to one {@link HashiCorpVaultSecretResolver}, chosen
 * once at construction from {@link HashiCorpVaultStoreConfig#containerPath()}: {@link
 * OneByOneSecretResolver} (one entry per reference) or {@link ContainerSecretResolver} (every
 * reference is a field of one entry).
 *
 * <p>Signing in and reading Vault are not implemented yet (camunda/camunda#67230,
 * camunda/camunda#67231): until then {@link #resolve} reports every name as not found and {@link
 * #list} returns no names.
 *
 * <p>This class is thread-safe: it and its resolvers keep no mutable state.
 */
public final class HashiCorpVaultSecretStore implements SecretStore {

  private final HashiCorpVaultSecretResolver resolver;

  HashiCorpVaultSecretStore(final HashiCorpVaultSecretResolver resolver) {
    this.resolver = resolver;
  }

  /** Builds a store from configuration, with the resolver its container path setting selects. */
  public static HashiCorpVaultSecretStore fromConfig(final HashiCorpVaultStoreConfig config) {
    final HashiCorpVaultSecretResolver resolver =
        config.containerPath() != null
            ? new ContainerSecretResolver()
            : new OneByOneSecretResolver();
    return new HashiCorpVaultSecretStore(resolver);
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    return resolver.resolve(names);
  }

  @Override
  public List<String> list() {
    return resolver.list();
  }

  @Override
  public int namesPerCall() {
    return resolver.namesPerCall();
  }
}

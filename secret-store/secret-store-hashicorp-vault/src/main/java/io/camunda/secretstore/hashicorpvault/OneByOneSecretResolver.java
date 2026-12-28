/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretResolutionResult;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves every reference as its own KV entry, {@code <mount>/<pathPrefix><name>}.
 *
 * <p>Reading Vault is not implemented yet (camunda/camunda#67231): until then every name is
 * reported as not found and no names are listed.
 */
final class OneByOneSecretResolver implements HashiCorpVaultSecretResolver {

  private final HashiCorpVaultClients clients;
  private final HashiCorpVaultSession session;
  private final String pathPrefix;
  private final String field;

  OneByOneSecretResolver(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    this.clients = clients;
    this.session = session;
    pathPrefix = config.pathPrefix() == null ? "" : config.pathPrefix();
    field = config.field();
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    return HashiCorpVaultSecretResolver.notFound(names);
  }

  @Override
  public List<String> list() {
    return List.of();
  }

  /** One request per name, so the store fans a request out across names. */
  @Override
  public int namesPerCall() {
    return 1;
  }
}

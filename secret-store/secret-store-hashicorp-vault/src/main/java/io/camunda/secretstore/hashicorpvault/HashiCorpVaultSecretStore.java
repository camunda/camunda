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
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A {@link SecretStore} backed by a HashiCorp Vault KV secrets engine.
 *
 * <p>How a reference is looked up is delegated to one {@link HashiCorpVaultSecretResolver}, chosen
 * once at construction from {@link HashiCorpVaultStoreConfig#containerPath()}: {@link
 * OneByOneSecretResolver} (one entry per reference) or {@link ContainerSecretResolver} (every
 * reference is a field of one entry). Every call to Vault goes through the store's one {@link
 * HashiCorpVaultClients}, closed with the store.
 *
 * <p>The store signs in in the background, with its own {@link HashiCorpVaultSession}; until that
 * has worked, {@link #resolve} and {@link #list} throw {@link
 * io.camunda.secretstore.SecretStoreUnavailableException}. Once signed in, {@link #resolve} reads
 * one entry per reference ({@link OneByOneSecretResolver}) or, in container mode, one entry per
 * call ({@link ContainerSecretResolver}). {@link #list} returns no names until
 * camunda/camunda#71208.
 *
 * <p>This class is thread-safe: it and its resolvers keep no mutable state of their own.
 */
public final class HashiCorpVaultSecretStore implements SecretStore {

  /**
   * What a reference may hold to be one entry name: letters, digits, {@code .}, {@code _} and
   * {@code -}. Names become path segments, so this refuses {@code /}, {@code ?}, {@code #}, {@code
   * %} and everything else that could change the path.
   */
  private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_.-]+");

  private final HashiCorpVaultSecretResolver resolver;
  private final HashiCorpVaultClients clients;
  private final HashiCorpVaultSession session;

  HashiCorpVaultSecretStore(
      final HashiCorpVaultSecretResolver resolver,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    this.resolver = resolver;
    this.clients = clients;
    this.session = session;
  }

  /**
   * Builds a store from configuration, with the resolver its container path setting selects.
   *
   * <p>Returns once the store has checked that Vault accepts its token, see {@link StartupCheck}:
   * about twice the call timeout at most, whatever the outcome.
   *
   * @param meterRegistry where the store registers its meters, which the registry tags with the
   *     physical tenant
   * @throws IllegalArgumentException if {@code caBundlePath} is set but cannot be read or holds no
   *     certificate
   */
  public static HashiCorpVaultSecretStore fromConfig(
      final String physicalTenantId,
      final String storeId,
      final HashiCorpVaultStoreConfig config,
      final MeterRegistry meterRegistry) {
    return fromConfig(
        new StoreIdentity(physicalTenantId, storeId),
        config,
        System::getenv,
        meterRegistry,
        StartupCheck::probe);
  }

  /**
   * @param environment where {@code secretIdEnv} and {@code tokenEnv} are read from
   * @param startupCheck what is done once the store has started to sign in, before it is returned
   */
  static HashiCorpVaultSecretStore fromConfig(
      final StoreIdentity identity,
      final HashiCorpVaultStoreConfig config,
      final Function<String, @Nullable String> environment,
      final MeterRegistry meterRegistry,
      final StartupCheck startupCheck) {
    HashiCorpVaultClients clients = null;
    HashiCorpVaultSession session = null;
    try {
      clients = new HashiCorpVaultClients(config, identity);
      final var metrics = new HashiCorpVaultMetrics(meterRegistry, identity.storeId());
      session = new HashiCorpVaultSession(config, clients, environment, identity, metrics);
      session.start();
      startupCheck.run(session, clients, config, identity);
      return new HashiCorpVaultSecretStore(resolverFor(config, clients, session), clients, session);
    } catch (final Throwable e) {
      // what was built holds threads, and the caller gets no store to close
      try {
        if (session != null) {
          session.close();
        }
        if (clients != null) {
          clients.close();
        }
      } catch (final Throwable closing) {
        e.addSuppressed(closing);
      }
      throw e;
    }
  }

  private static HashiCorpVaultSecretResolver resolverFor(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultSession session) {
    return config.containerPath() != null
        ? new ContainerSecretResolver(config, clients, session)
        : new OneByOneSecretResolver(config, clients, session);
  }

  /** Whether {@code name} is {@link #NAME_PATTERN} and not {@code .} or {@code ..}. */
  static boolean isValidName(final String name) {
    return NAME_PATTERN.matcher(name).matches() && !".".equals(name) && !"..".equals(name);
  }

  @Override
  public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
    session.client();
    return resolver.resolve(names);
  }

  @Override
  public List<String> list() {
    session.client();
    return resolver.list();
  }

  @Override
  public int namesPerCall() {
    return resolver.namesPerCall();
  }

  /** Synchronized, so a second caller cannot shut the clients down while the first revokes. */
  @Override
  public synchronized void close() {
    try {
      // before the clients: revoking the token is a call through them
      session.close();
    } finally {
      clients.close();
    }
  }
}

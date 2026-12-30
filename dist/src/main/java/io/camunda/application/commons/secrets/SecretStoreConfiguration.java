/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.Secrets;
import io.camunda.configuration.Secrets.AwsSecretsManagerStore;
import io.camunda.configuration.Secrets.AzureKeyVaultStore;
import io.camunda.configuration.Secrets.EnvStore;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.Secrets.GcpSecretManagerStore;
import io.camunda.configuration.Secrets.HashiCorpVaultStore;
import io.camunda.configuration.Secrets.InternalConfig;
import io.camunda.configuration.Secrets.Stores;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.secretstore.ConcurrentSecretStore;
import io.camunda.secretstore.NoopSecretStore;
import io.camunda.secretstore.SecretCacheFactory;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.secretstore.aws.AwsSecretsManagerSecretStore;
import io.camunda.secretstore.aws.AwsSecretsManagerStoreConfig;
import io.camunda.secretstore.azure.AzureKeyVaultSecretStore;
import io.camunda.secretstore.azure.AzureKeyVaultStoreConfig;
import io.camunda.secretstore.env.EnvVarSecretStore;
import io.camunda.secretstore.env.EnvVarSecretStoreConfig;
import io.camunda.secretstore.file.FileBasedSecretStore;
import io.camunda.secretstore.gcp.GcpSecretManagerSecretStore;
import io.camunda.secretstore.gcp.GcpSecretManagerStoreConfig;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultSecretStore;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.camunda.zeebe.shared.management.ActorClockService;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers one {@link SecretStoreRegistry} per physical tenant, keyed by physical tenant ID. */
@Configuration(proxyBeanMethods = false)
public class SecretStoreConfiguration {

  /**
   * One entry per supported secret store type. Adding a new backend means adding a single binding
   * here (plus its factory method and scope); the code below doesn't need to change.
   */
  static final List<StoreBinding<?>> STORE_BINDINGS =
      List.of(
          new StoreBinding<>(
              "file",
              "file",
              Stores::getFile,
              InternalConfig::getFile,
              StoreFactory.unmetered(SecretStoreConfiguration::fileStore),
              StoreScope::of),
          new StoreBinding<>(
              "aws",
              "AWS Secrets Manager",
              Stores::getAws,
              InternalConfig::getAws,
              StoreFactory.unmetered(SecretStoreConfiguration::awsStore),
              StoreScope::of),
          new StoreBinding<>(
              "gcp",
              "GCP Secret Manager",
              Stores::getGcp,
              InternalConfig::getGcp,
              StoreFactory.unmetered(SecretStoreConfiguration::gcpStore),
              StoreScope::of),
          new StoreBinding<>(
              "env",
              "environment variable",
              Stores::getEnv,
              InternalConfig::getEnv,
              StoreFactory.unmetered(SecretStoreConfiguration::envStore),
              StoreScope::of),
          new StoreBinding<>(
              "azure",
              "Azure Key Vault",
              Stores::getAzure,
              InternalConfig::getAzure,
              SecretStoreConfiguration::azureStore,
              StoreScope::of),
          new StoreBinding<>(
              "hashicorp-vault",
              "HashiCorp Vault",
              Stores::getHashicorpVault,
              InternalConfig::getHashicorpVault,
              SecretStoreConfiguration::hashicorpVaultStore,
              StoreScope::of));

  private static final Logger LOG = LoggerFactory.getLogger(SecretStoreConfiguration.class);
  private static final NoopSecretStore NOOP_STORE = new NoopSecretStore();
  private static final String INTERNAL_CONFIG = "internal-config";

  /**
   * @param meterRegistry the cluster-wide registry each physical tenant's secret cache meters are
   *     forwarded to. Each tenant gets its own {@link MicrometerUtil#wrap wrapped registry} tagging
   *     them with {@link PartitionKeyNames#PHYSICAL_TENANT}, as {@code RdbmsDataSources} does for
   *     its pools — a store ID is unique only within a tenant, so without that tag two tenants
   *     using the same store ID would register the same series twice: Micrometer hands back the
   *     meter that already exists, and the two caches silently share it.
   */
  @Bean
  public SecretStoreRegistries secretStoreRegistries(
      final PhysicalTenantResolver resolver,
      final ActorClockService clockService,
      final MeterRegistry meterRegistry) {
    final var timeSource = new ActorClockInstantSource(clockService);
    final var registries =
        new SecretStoreRegistries(
            (tenantId, secrets) -> build(tenantId, secrets, timeSource, meterRegistry));
    try {
      secretsDefaultFirst(resolver).forEach(registries::put);
    } catch (final Throwable e) {
      try {
        registries.close();
      } catch (final Throwable closeFailure) {
        // keeps the startup failure as the root cause an operator sees
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
    return registries;
  }

  static TenantSecretStores build(
      final String tenantId,
      final Secrets secrets,
      final InstantSource timeSource,
      final MeterRegistry meterRegistry) {
    final var resources = new SecretStoreResources();
    try {
      return new TenantSecretStores(
          buildRegistry(tenantId, secrets, resources, timeSource, meterRegistry), resources);
    } catch (final Throwable e) {
      try {
        resources.close();
      } catch (final Throwable closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  /**
   * The secrets configuration of every physical tenant, default first: every tenant inherits the
   * root configuration, so an invalid root value is reported under the root property, where the
   * operator wrote it.
   */
  static Map<String, Secrets> secretsDefaultFirst(final PhysicalTenantResolver resolver) {
    return secretsDefaultFirst(resolver.getAll());
  }

  static Map<String, Secrets> secretsDefaultFirst(final Map<String, Camunda> physicalTenants) {
    final var secrets = new LinkedHashMap<String, Secrets>();
    physicalTenants.entrySet().stream()
        .sorted(
            Comparator.comparing(
                entry -> !PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(entry.getKey())))
        .forEachOrdered(entry -> secrets.put(entry.getKey(), entry.getValue().getSecrets()));
    return secrets;
  }

  /**
   * Fails if any tenant's job store can read a tenant's configuration secrets. Tenants share the
   * node's environment and filesystem, and their cloud stores may share an account.
   */
  static void requireConfigurationStoresApart(final Map<String, Secrets> secretsByTenant) {
    secretsByTenant.forEach(
        (tenantId, secrets) ->
            secretsByTenant.forEach(
                (jobTenantId, jobSecrets) ->
                    STORE_BINDINGS.forEach(
                        binding ->
                            binding.requireApart(
                                tenantId,
                                secrets.getInternalConfig(),
                                jobTenantId,
                                jobSecrets.getStores()))));
  }

  /** Builds the configuration secrets store of one physical tenant, if it configures one. */
  static @Nullable SecretStore buildConfigurationStore(
      final String tenantId, final Secrets secrets) {
    final InternalConfig config = secrets.getInternalConfig();
    final var property = internalConfigProperty(tenantId);
    final var configured =
        STORE_BINDINGS.stream().filter(binding -> binding.configures(config)).toList();
    if (configured.isEmpty()) {
      return null;
    }
    if (configured.size() > 1) {
      throw new IllegalStateException(
          "Physical tenant '%s' has %d configuration secrets stores configured under %s, but only one is supported"
              .formatted(tenantId, configured.size(), property));
    }
    final var store =
        configured
            .getFirst()
            .buildConfigurationStore(tenantId, property, secrets.getStores(), config);
    LOG.info("Registered configuration secrets store for physical tenant '{}'", tenantId);
    return store;
  }

  private static SecretStoreRegistry buildRegistry(
      final String tenantId,
      final Secrets secrets,
      final SecretStoreResources resources,
      final InstantSource timeSource,
      final MeterRegistry meterRegistry) {
    final Stores config = secrets.getStores();
    // cap is one store total per tenant, counted across all store types combined
    final long totalStores =
        STORE_BINDINGS.stream().mapToLong(binding -> binding.ids(config).size()).sum();
    if (totalStores > 1) {
      throw new IllegalStateException(
          "Physical tenant '"
              + tenantId
              + "' has "
              + totalStores
              + " secret stores configured, but only one is supported at this time"
              + (PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(tenantId)
                  ? ""
                  : "; stores under camunda.secrets.stores.* are inherited by every physical"
                      + " tenant and count towards this limit"));
    }
    // both rules are checked before any store is built, so the operator gets the configuration
    // error rather than whatever the store's own construction fails with — an AWS or GCP store
    // eagerly builds a client and probes credentials, which would otherwise surface first for a
    // configuration that is rejected anyway
    STORE_BINDINGS.forEach(binding -> binding.requireSupportedStoreIds(config, tenantId));
    // read before any store is built, for the same reason: an out-of-bounds ttl/max-size fails
    // startup without first constructing an AWS/GCP client only to roll it back again
    final Secrets.Cache cacheConfig;
    try {
      // validates as a side effect, see Secrets#getCache
      cacheConfig = secrets.getCache();
    } catch (final IllegalArgumentException e) {
      // the config object carries no tenant identity, so the property path it reports is the
      // canonical one; name the tenant here, where it is known, or an operator running several
      // cannot tell whose override is at fault
      throw new IllegalArgumentException(
          "Physical tenant '"
              + tenantId
              + "' has an invalid secret cache configuration: "
              + e.getMessage(),
          e);
    }
    final int maxConcurrency;
    try {
      maxConcurrency = secrets.getMaxConcurrency();
    } catch (final IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "Physical tenant '"
              + tenantId
              + "' has an invalid secret max-concurrency configuration: "
              + e.getMessage(),
          e);
    }
    final Map<String, SecretStore> stores = new LinkedHashMap<>();
    // created lazily, so a tenant that configures no store never leaves a registry behind, and
    // before the stores, since a store that signs in publishes its own meters to it
    final var tenantMeterRegistry = new TenantMeterRegistry(meterRegistry, tenantId, resources);
    STORE_BINDINGS.forEach(
        binding -> binding.registerAll(config, stores, resources, tenantId, tenantMeterRegistry));
    if (stores.isEmpty()) {
      stores.put(SecretStoreRegistry.DEFAULT_STORE_ID, NOOP_STORE);
      LOG.info("No secret stores configured for physical tenant '{}', using noop store", tenantId);
      // the three-argument constructor leaves the default cache publishing nothing: the noop store
      // caches nothing, so its hit rate would read 0% forever against no TTL or size to tune
      return new SecretStoreRegistry(Map.copyOf(stores), Map.of(), timeSource);
    }
    // one pool and one semaphore shared by every store this tenant configures (today always at
    // most one store, see the totalStores check above), rather than one per store, since nothing
    // here needs them kept apart. Built only for a store whose cost scales with the number of
    // sequential backend calls it issues: wrapping a noop, container, or already-single-call store
    // would only add a thread hop with nothing to overlap. Threads are virtual (one per chunk, not
    // one per permit), so the semaphore alone bounds how many backend calls are in flight at once;
    // the pool holds no threads while idle and is shut down with the registries on close.
    //
    // computed once, rather than calling namesPerCall() again per store below, since a store
    // answers with the same value for the life of this method
    final var concurrencyEligibleIds =
        stores.entrySet().stream()
            .filter(entry -> entry.getValue().namesPerCall() < Integer.MAX_VALUE)
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    if (maxConcurrency > 1 && !concurrencyEligibleIds.isEmpty()) {
      final var pool =
          Executors.newThreadPerTaskExecutor(
              Thread.ofVirtual().name("secret-resolution-" + tenantId + "-", 0).factory());
      resources.addPool(pool);
      final var semaphore = new Semaphore(maxConcurrency, true);
      stores.replaceAll(
          (id, store) ->
              concurrencyEligibleIds.contains(id)
                  ? new ConcurrentSecretStore(store, pool, semaphore)
                  : store);
    }
    return new SecretStoreRegistry(
        Map.copyOf(stores), cacheFactory(cacheConfig, timeSource, tenantMeterRegistry.get()));
  }

  /**
   * Builds one cache per store the registry wraps, at the configured ttl and max-size, publishing
   * what it does under the store ID it was built for. A fresh instance per call is what the factory
   * contract requires: a cache is keyed by the bare secret name, so an instance shared by two
   * stores would let one store's value answer for another store's secret of the same name.
   *
   * <p>Handed to the registry rather than applied to a map of prebuilt caches so that a store that
   * caches natively never reaches this at all. Only the registry knows it leaves such a store
   * unwrapped, so building a cache for every configured store ID here would register the meters of
   * a cache nothing ever resolves through — seven series stuck at zero, for a store {@link
   * io.camunda.secretstore.SecretCacheMetricsDoc} promises emits none.
   *
   * <p>The registry is already wrapped per tenant, so the meters carry both the tenant and the
   * store ID they belong to.
   */
  private static SecretCacheFactory cacheFactory(
      final Secrets.Cache config,
      final InstantSource timeSource,
      final MeterRegistry meterRegistry) {
    return SecretCacheFactory.metered(
        config.getMaxSize(), config.getTtl(), timeSource, meterRegistry);
  }

  private static void registerStore(
      final Map<String, SecretStore> stores,
      final SecretStoreResources resources,
      final String normalizedId,
      final String tenantId,
      final String storeType,
      final SecretStore store) {
    stores.put(normalizedId, store);
    resources.addStore(store);
    LOG.info(
        "Registered {} secret store '{}' for physical tenant '{}'",
        storeType,
        normalizedId,
        tenantId);
  }

  /** The store ID as it is registered and looked up: trimmed and case-insensitive. */
  private static String normalizeStoreId(final String storeId) {
    return storeId.trim().toLowerCase();
  }

  /**
   * Rejects a store under an ID no secret reference can address. A {@code camunda.secrets.<name>}
   * reference addresses {@link SecretStoreRegistry#DEFAULT_STORE_ID} and the store lookup that
   * resolves it is exact, so a store under any other ID would never be reached.
   *
   * @param storeId the ID as the operator wrote it, so the property this names is the one to find
   *     in their configuration; the rule itself is checked against the normalized form
   */
  private static void requireSupportedStoreId(
      final String storeId, final String tenantId, final String storeTypeProperty) {
    if (SecretStoreRegistry.DEFAULT_STORE_ID.equals(normalizeStoreId(storeId))) {
      return;
    }
    final var storesProperty = storesProperty(tenantId, storeTypeProperty);
    throw new IllegalStateException(
        "Physical tenant '%s' configures secret store '%s', but the only supported store id is '%s'; rename %s.%s to %s.%s"
            .formatted(
                tenantId,
                storeId,
                SecretStoreRegistry.DEFAULT_STORE_ID,
                storesProperty,
                storeId,
                storesProperty,
                SecretStoreRegistry.DEFAULT_STORE_ID));
  }

  /** The property under which the tenant configures its configuration secrets store. */
  private static String internalConfigProperty(final String tenantId) {
    return (PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(tenantId)
            ? "camunda."
            : "camunda.physical-tenants." + tenantId + ".")
        + "secrets.internal-config";
  }

  /** The property under which the tenant configures stores of the given type. */
  private static String storesProperty(final String tenantId, final String storeTypeProperty) {
    return (PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(tenantId)
            ? "camunda.secrets.stores."
            : "camunda.physical-tenants." + tenantId + ".secrets.stores.")
        + storeTypeProperty;
  }

  private static SecretStore fileStore(
      final String storeId, final String tenantId, final String property, final FileStore config) {
    final var path = config.getPath();
    if (path.isBlank()) {
      throw new IllegalStateException(
          "File store '%s' for physical tenant '%s' has no %s.path configured"
              .formatted(storeId, tenantId, property));
    }
    return new FileBasedSecretStore(Path.of(path));
  }

  private static SecretStore awsStore(
      final String storeId,
      final String tenantId,
      final String property,
      final AwsSecretsManagerStore config) {
    config.validate(property);
    return AwsSecretsManagerSecretStore.fromConfig(
        new AwsSecretsManagerStoreConfig(
            config.getRegion(),
            config.getPathPrefix(),
            config.getContainerSecretId(),
            null,
            AwsSecretsManagerStoreConfig.DEFAULT_MAX_RETRIES,
            config.isBatchEnabled(),
            config.getBatchSize(),
            config.getCallTimeout(),
            config.getAttemptTimeout()));
  }

  private static SecretStore gcpStore(
      final String storeId,
      final String tenantId,
      final String property,
      final GcpSecretManagerStore config) {
    config.validate(property);
    return GcpSecretManagerSecretStore.fromConfig(
        new GcpSecretManagerStoreConfig(
            config.getProjectId(),
            config.getPathPrefix(),
            config.getEndpoint(),
            config.getContainerSecretId(),
            false,
            config.getCallTimeout()));
  }

  private static SecretStore azureStore(
      final String storeId,
      final String tenantId,
      final String property,
      final AzureKeyVaultStore config,
      final Supplier<MeterRegistry> meterRegistry) {
    final var vaultUrl = config.getVaultUrl();
    if (vaultUrl == null || vaultUrl.isEmpty()) {
      throw new IllegalStateException(
          "Azure Key Vault store '%s' for physical tenant '%s' has no %s.vault-url configured"
              .formatted(storeId, tenantId, property));
    }
    config.validate(property);
    return AzureKeyVaultSecretStore.fromConfig(
        tenantId,
        // the store tags its meters with this ID, which must match the registered one
        normalizeStoreId(storeId),
        new AzureKeyVaultStoreConfig(
            vaultUrl,
            config.getPathPrefix(),
            config.getContainerSecretId(),
            config.getManagedIdentityClientId(),
            config.getAuthorityHost(),
            config.getMaxRetries(),
            config.getCallTimeout(),
            config.getAttemptTimeout()),
        meterRegistry.get());
  }

  /**
   * Builds the store, which checks every setting itself. Its message names the setting by its
   * property name, so prefixing the store's property makes it name the property to fix.
   */
  private static SecretStore hashicorpVaultStore(
      final String storeId,
      final String tenantId,
      final String property,
      final HashiCorpVaultStore config,
      final Supplier<MeterRegistry> meterRegistry) {
    final var address = config.getAddress();
    if (address == null || address.isEmpty()) {
      throw new IllegalStateException(
          "HashiCorp Vault store '%s' for physical tenant '%s' has no %s.address configured"
              .formatted(storeId, tenantId, property));
    }
    final var configuredAuthMethod = config.getAuthMethod();
    if (configuredAuthMethod == null) {
      throw new IllegalStateException(
          "HashiCorp Vault store '%s' for physical tenant '%s' has no %s.auth-method configured; set it to kubernetes, approle or token"
              .formatted(storeId, tenantId, property));
    }
    final var authMethod =
        switch (configuredAuthMethod) {
          case KUBERNETES -> AuthMethod.KUBERNETES;
          case APPROLE -> AuthMethod.APPROLE;
          case TOKEN -> AuthMethod.TOKEN;
        };
    final HashiCorpVaultStoreConfig storeConfig;
    try {
      storeConfig =
          new HashiCorpVaultStoreConfig(
              address,
              config.isAllowInsecure(),
              config.getNamespace(),
              config.getKvVersion(),
              config.getMount(),
              config.getPathPrefix(),
              config.getContainerPath(),
              config.getField(),
              authMethod,
              Objects.requireNonNullElse(config.getAuthMount(), authMethod.defaultMount()),
              config.getRole(),
              config.getSecretIdFile(),
              config.getSecretIdEnv(),
              Objects.requireNonNullElse(
                  config.getJwtPath(), HashiCorpVaultStoreConfig.DEFAULT_JWT_PATH),
              config.getTokenFile(),
              config.getTokenEnv(),
              config.getCaBundlePath(),
              config.getCallTimeout());
    } catch (final IllegalArgumentException invalid) {
      throw misconfiguredHashiCorpVaultStore(storeId, tenantId, property, invalid);
    }
    if (address.regionMatches(true, 0, "http:", 0, "http:".length())) {
      // only an http address gets here with allow-insecure set: the record refuses it otherwise
      LOG.warn(
          "HashiCorp Vault store '{}' for physical tenant '{}' uses a plain http address, allowed by {}.allow-insecure: Vault tokens and secrets cross the network unencrypted. Use it for local development only.",
          storeId,
          tenantId,
          property);
    }
    try {
      return HashiCorpVaultSecretStore.fromConfig(
          // the store tags its meters and logs with this ID, which must match the registered one
          tenantId, normalizeStoreId(storeId), storeConfig, meterRegistry.get());
    } catch (final IllegalArgumentException invalid) {
      throw misconfiguredHashiCorpVaultStore(storeId, tenantId, property, invalid);
    }
  }

  private static IllegalArgumentException misconfiguredHashiCorpVaultStore(
      final String storeId,
      final String tenantId,
      final String property,
      final IllegalArgumentException invalid) {
    return new IllegalArgumentException(
        "HashiCorp Vault store '%s' for physical tenant '%s' is misconfigured: %s.%s"
            .formatted(storeId, tenantId, property, invalid.getMessage()),
        invalid);
  }

  private static SecretStore envStore(
      final String storeId, final String tenantId, final String property, final EnvStore config) {
    final var prefix = config.getPrefix();
    final SecretStore store;
    try {
      store = EnvVarSecretStore.fromConfig(new EnvVarSecretStoreConfig(prefix, System.getenv()));
    } catch (final IllegalArgumentException invalidPrefix) {
      throw new IllegalStateException(
          "Environment-variable store '%s' for physical tenant '%s' has an invalid %s.prefix: %s"
              .formatted(storeId, tenantId, property, invalidPrefix.getMessage()),
          invalidPrefix);
    }
    LOG.info(
        "Environment-variable secret store '{}' for physical tenant '{}' reads variables prefixed '{}'",
        storeId,
        tenantId,
        prefix);
    return store;
  }

  /**
   * Adapts {@link ActorClockService}, which exposes only epoch millis, into an {@link
   * InstantSource} for the secret cache's expiry — so {@code /actuator/clock} time travel reaches
   * cached secrets, and both broker and gateway share the same time source as the rest of the
   * platform.
   *
   * <p>Overrides {@link #millis()} rather than relying on the default {@code
   * instant().toEpochMilli()}, since the cache reads its ticker on every lookup, including on the
   * job-activation path where an allocation per lookup is exactly what that path's contract rules
   * out. {@link io.camunda.zeebe.scheduler.clock.ActorClock} overrides the same pair for the same
   * reason.
   */
  private record ActorClockInstantSource(ActorClockService clockService) implements InstantSource {

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(clockService.epochMilli());
    }

    @Override
    public long millis() {
      return clockService.epochMilli();
    }
  }

  /**
   * Binds a secret store type to the config entries it reads and the factory that turns one such
   * entry into a {@link SecretStore}. The type parameter {@code C} keeps the selected config type
   * and the factory's input type in lock-step, so the registration loop can iterate a heterogeneous
   * {@code List<StoreBinding<?>>} without any casts.
   *
   * @param propertyKey the {@code camunda.secrets.stores.<key>} segment this type binds to, so a
   *     configuration error can name the exact property the operator has to change
   * @param displayName human-readable store type name used in log messages
   * @param selector reads this type's {@code storeId -> config} entries from the tenant's stores
   * @param configurationSelector reads the configuration secrets store, if it is of this type
   * @param factory builds a store from one entry, applying any per-type validation
   * @param scope the secret ids a store of this type can reach
   */
  record StoreBinding<C>(
      String propertyKey,
      String displayName,
      Function<Stores, Map<String, C>> selector,
      Function<InternalConfig, @Nullable C> configurationSelector,
      StoreFactory<C> factory,
      Function<C, StoreScope> scope) {

    private boolean configures(final InternalConfig config) {
      return configurationSelector.apply(config) != null;
    }

    private SecretStore buildConfigurationStore(
        final String tenantId,
        final String property,
        final Stores jobs,
        final InternalConfig config) {
      requireApart(tenantId, config, tenantId, jobs);
      final var entry = Objects.requireNonNull(configurationSelector.apply(config));
      return factory.create(
          INTERNAL_CONFIG,
          tenantId,
          property + "." + propertyKey,
          entry,
          // meters of configuration secrets stores aren't published
          CompositeMeterRegistry::new);
    }

    /**
     * Fails if one of the job tenant's stores of this type can read the tenant's configuration
     * secrets.
     */
    private void requireApart(
        final String tenantId,
        final InternalConfig config,
        final String jobTenantId,
        final Stores jobs) {
      final var entry = configurationSelector.apply(config);
      if (entry == null) {
        return;
      }
      final var configurationScope = scope.apply(entry);
      selector
          .apply(jobs)
          .forEach(
              (storeId, job) -> {
                if (scope.apply(job).overlaps(configurationScope)) {
                  throw new IllegalStateException(
                      "Physical tenant '%s' configures a configuration secrets store under %s that shares secrets with the job secret store under %s; give them scopes that don't overlap, so that jobs can't read configuration secrets"
                          .formatted(
                              tenantId,
                              internalConfigProperty(tenantId) + "." + propertyKey,
                              storesProperty(jobTenantId, propertyKey) + "." + storeId));
                }
              });
    }

    private Set<String> ids(final Stores config) {
      return selector.apply(config).keySet();
    }

    private void requireSupportedStoreIds(final Stores config, final String tenantId) {
      ids(config).forEach(storeId -> requireSupportedStoreId(storeId, tenantId, propertyKey));
    }

    private void registerAll(
        final Stores config,
        final Map<String, SecretStore> stores,
        final SecretStoreResources resources,
        final String tenantId,
        final Supplier<MeterRegistry> meterRegistry) {
      selector
          .apply(config)
          .forEach(
              (storeId, entry) ->
                  registerStore(
                      stores,
                      resources,
                      normalizeStoreId(storeId),
                      tenantId,
                      displayName,
                      // the raw id is what the operator wrote, so it is what a factory names in its
                      // own validation errors
                      factory.create(
                          storeId,
                          tenantId,
                          storesProperty(tenantId, propertyKey) + "." + storeId,
                          entry,
                          meterRegistry)));
    }
  }

  /**
   * Builds one {@link SecretStore} from a single configured entry of a given store type.
   *
   * <p>{@code meterRegistry} is the tenant's registry, already tagged with its physical tenant ID,
   * for a store that publishes meters of its own; asking for it creates it.
   */
  @FunctionalInterface
  interface StoreFactory<C> {
    SecretStore create(
        String storeId,
        String tenantId,
        String property,
        C config,
        Supplier<MeterRegistry> meterRegistry);

    /** Adapts the factory of a store type that publishes no meters of its own. */
    static <C> StoreFactory<C> unmetered(final UnmeteredStoreFactory<C> factory) {
      return (storeId, tenantId, property, config, meterRegistry) ->
          factory.create(storeId, tenantId, property, config);
    }
  }

  @FunctionalInterface
  private interface UnmeteredStoreFactory<C> {
    SecretStore create(String storeId, String tenantId, String property, C config);
  }

  /**
   * The tenant's view of the cluster-wide registry, tagging every meter with its {@link
   * PartitionKeyNames#PHYSICAL_TENANT}, as {@code RdbmsDataSources} does for its pools: a store ID
   * is unique only within a tenant. Created on first use and closed with the tenant's resources.
   * Not thread-safe: a tenant's stores are built on one thread.
   */
  private static final class TenantMeterRegistry implements Supplier<MeterRegistry> {

    private final MeterRegistry meterRegistry;
    private final String tenantId;
    private final SecretStoreResources resources;
    private @Nullable MeterRegistry tenantMeterRegistry;

    private TenantMeterRegistry(
        final MeterRegistry meterRegistry,
        final String tenantId,
        final SecretStoreResources resources) {
      this.meterRegistry = meterRegistry;
      this.tenantId = tenantId;
      this.resources = resources;
    }

    @Override
    public MeterRegistry get() {
      if (tenantMeterRegistry == null) {
        final var staging = new SimpleMeterRegistry();
        final var registry =
            MicrometerUtil.wrap(
                staging, Tags.of(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId));
        resources.addMeterRegistry(registry);
        resources.onPublish(
            () -> {
              // Micrometer gives the added registry zero-valued meters and does not replay what
              // was counted before, so the staged counts are carried over. Read before the add, a
              // count made in between is lost; read after, it would be counted twice. Stores are
              // built before this runs, so neither is expected. Gauges and function meters read
              // live and need no carrying over.
              final var staged = stagedCounts(staging);
              registry.add(meterRegistry);
              staged.forEach(
                  (id, count) ->
                      registry.counter(id.getName(), id.getTagsAsIterable()).increment(count));
              registry.remove(staging);
            });
        tenantMeterRegistry = registry;
      }
      return tenantMeterRegistry;
    }

    private static Map<Meter.Id, Double> stagedCounts(final MeterRegistry staging) {
      final Map<Meter.Id, Double> counts = new LinkedHashMap<>();
      staging.forEachMeter(
          meter -> {
            if (meter instanceof final Counter counter && counter.count() > 0) {
              counts.put(counter.getId(), counter.count());
            }
          });
      return counts;
    }
  }
}

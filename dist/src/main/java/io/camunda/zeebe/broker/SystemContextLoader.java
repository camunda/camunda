/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker;

import io.atomix.cluster.AtomixCluster;
import io.camunda.application.commons.secrets.SecretStoreRegistries;
import io.camunda.application.commons.security.EngineSecurityConfigFactory;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.physicaltenants.CpuAllocationValidation;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.configuration.system.CpuAllocation;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.service.UserServices;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterLoadException;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.broker.system.SystemContext;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.engine.DefaultEngineFactory;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.util.jar.ExternalJarLoadException;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * Builds a {@link SystemContext} from raw broker collaborators, translating the per-physical-tenant
 * {@link Camunda} configuration into a {@link PhysicalTenantContext} for every tenant.
 *
 * <p>This logic used to live inline in {@link BrokerModuleConfiguration}, which — being a Spring
 * {@code @Configuration} with a large constructor — was impractical to unit test. Extracting it
 * into a plain builder lets the per-tenant configuration translation (security config, broker
 * config selection, exporter loading and validation) be exercised directly. {@link
 * BrokerModuleConfiguration} now only wires its injected beans into the {@code withXxx} setters and
 * calls {@link #createSystemContext()}.
 */
public final class SystemContextLoader {

  private static final Logger LOGGER = Loggers.SYSTEM_LOGGER;

  private Duration shutdownTimeout;
  private BrokerCfg rootBrokerCfg;
  private Camunda rootCamunda;
  private ActorScheduler actorScheduler;
  private PhysicalTenantActorSchedulers physicalTenantActorSchedulers;
  private AtomixCluster cluster;
  private ClusterGossiper clusterGossiper;
  private BrokerClient brokerClient;
  private MeterRegistry meterRegistry;
  private OpenTelemetry openTelemetry = OpenTelemetry.noop();
  private PhysicalTenantResolver physicalTenantResolver;
  private Function<String, UserServices> userServicesForTenant;
  private PasswordEncoder passwordEncoder;
  private Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory;
  private Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory;
  private SearchClientsProxy searchClientsProxy;
  private NodeIdProvider nodeIdProvider;
  private Path workingDirectory;
  private List<ExporterDescriptor> exporterDescriptors;
  private Map<String, IntFunction<Long>> exportedPositionSuppliers = Map.of();
  private SecretStoreRegistries secretStoreRegistries = new SecretStoreRegistries(Map.of());
  private ResolvedDataDirectory resolvedDataDirectory;
  private FanoutFactory hubFanoutFactory = FanoutFactories.NOT_CONNECTED;

  public SystemContextLoader withShutdownTimeout(final Duration shutdownTimeout) {
    this.shutdownTimeout = shutdownTimeout;
    return this;
  }

  /**
   * The broker configuration for the default tenant. Also carries the broker-wide configuration
   * consumed by {@link SystemContext} directly. This is the fully-initialized root {@code
   * BrokerCfg} (node id stamped, {@code init()} already applied), which preserves legacy {@code
   * zeebe.broker.*} property support for the default tenant.
   */
  public SystemContextLoader withRootBrokerCfg(final BrokerCfg rootBrokerCfg) {
    this.rootBrokerCfg = rootBrokerCfg;
    return this;
  }

  /**
   * The root {@link Camunda} configuration. Used to detect, by identity, which resolved tenant is
   * the default tenant so that it reuses {@link #rootBrokerCfg} instead of being converted again.
   */
  public SystemContextLoader withRootCamunda(final Camunda rootCamunda) {
    this.rootCamunda = rootCamunda;
    return this;
  }

  public SystemContextLoader withActorScheduler(final ActorScheduler actorScheduler) {
    this.actorScheduler = actorScheduler;
    return this;
  }

  public SystemContextLoader withPhysicalTenantActorSchedulers(
      final PhysicalTenantActorSchedulers physicalTenantActorSchedulers) {
    this.physicalTenantActorSchedulers = physicalTenantActorSchedulers;
    return this;
  }

  public SystemContextLoader withCluster(final AtomixCluster cluster) {
    this.cluster = cluster;
    return this;
  }

  public SystemContextLoader withClusterGossiper(final ClusterGossiper clusterGossiper) {
    this.clusterGossiper = clusterGossiper;
    return this;
  }

  public SystemContextLoader withBrokerClient(final BrokerClient brokerClient) {
    this.brokerClient = brokerClient;
    return this;
  }

  public SystemContextLoader withOpenTelemetry(final OpenTelemetry openTelemetry) {
    this.openTelemetry = openTelemetry;
    return this;
  }

  public SystemContextLoader withMeterRegistry(final MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
    return this;
  }

  /**
   * The resolver holding the per-tenant {@link Camunda} configuration, keyed by physical tenant id.
   * Also passed to {@link SystemContext} as the {@link io.camunda.cluster.PhysicalTenantIds} of
   * known tenants, since {@link PhysicalTenantResolver} implements that interface.
   */
  public SystemContextLoader withPhysicalTenantResolver(
      final PhysicalTenantResolver physicalTenantResolver) {
    this.physicalTenantResolver = physicalTenantResolver;
    return this;
  }

  public SystemContextLoader withUserServicesForTenant(
      final Function<String, UserServices> userServicesForTenant) {
    this.userServicesForTenant = userServicesForTenant;
    return this;
  }

  public SystemContextLoader withPasswordEncoder(final PasswordEncoder passwordEncoder) {
    this.passwordEncoder = passwordEncoder;
    return this;
  }

  public SystemContextLoader withJwtDecoderFactory(
      final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory) {
    this.jwtDecoderFactory = jwtDecoderFactory;
    return this;
  }

  public SystemContextLoader withOidcClaimsProviderFactory(
      final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory) {
    this.oidcClaimsProviderFactory = oidcClaimsProviderFactory;
    return this;
  }

  public SystemContextLoader withSearchClientsProxy(final SearchClientsProxy searchClientsProxy) {
    this.searchClientsProxy = searchClientsProxy;
    return this;
  }

  public SystemContextLoader withNodeIdProvider(final NodeIdProvider nodeIdProvider) {
    this.nodeIdProvider = nodeIdProvider;
    return this;
  }

  /** The broker working directory, used to resolve relative paths in overridden tenant configs. */
  public SystemContextLoader withWorkingDirectory(final Path workingDirectory) {
    this.workingDirectory = workingDirectory;
    return this;
  }

  public SystemContextLoader withExporterDescriptors(
      final List<ExporterDescriptor> exporterDescriptors) {
    this.exporterDescriptors = exporterDescriptors;
    return this;
  }

  public SystemContextLoader withExportedPositionSupplier(
      final Map<String, IntFunction<Long>> exportedPositionSuppliers) {
    this.exportedPositionSuppliers = exportedPositionSuppliers;
    return this;
  }

  /**
   * The configured secret stores and their caches per physical tenant. The same instances back the
   * Spring-side bean and the broker partitions, so the background secret-resolution flow and job
   * activation read and populate the same caches.
   */
  public SystemContextLoader withSecretStoreRegistries(
      final SecretStoreRegistries secretStoreRegistries) {
    this.secretStoreRegistries = secretStoreRegistries;
    return this;
  }

  /**
   * The fan-out client that reads the feed of Hub; {@link FanoutFactories#NOT_CONNECTED} if the
   * cluster is not connected to Hub. One factory serves every physical tenant: each hub-managed one
   * reads the feed of its configured Hub target.
   */
  public SystemContextLoader withHubFanoutFactory(final FanoutFactory hubFanoutFactory) {
    this.hubFanoutFactory = hubFanoutFactory;
    return this;
  }

  /**
   * The data directory resolved for this node, e.g. by a dynamic node id provider. Applied to every
   * physical tenant's {@code BrokerCfg} so all tenants share the same node-level data directory
   * root instead of each independently re-deriving it from raw configuration.
   */
  public SystemContextLoader withResolvedDataDirectory(
      final ResolvedDataDirectory resolvedDataDirectory) {
    this.resolvedDataDirectory = resolvedDataDirectory;
    return this;
  }

  public SystemContext createSystemContext() {
    final var cpuAllocation = rootCamunda.getSystem().getCpuAllocation();
    CpuAllocationValidation.validate(
        cpuAllocation,
        rootCamunda.getSystem().getActorPool().isEnabled(),
        physicalTenantResolver.getAll());

    final Map<String, PhysicalTenantContext> physicalTenantContexts = new LinkedHashMap<>();
    physicalTenantResolver
        .getAll()
        .forEach(
            (physicalTenantId, camunda) ->
                physicalTenantContexts.put(
                    physicalTenantId, buildPhysicalTenantContext(physicalTenantId, camunda)));

    return new SystemContext(
        shutdownTimeout,
        rootBrokerCfg,
        actorScheduler,
        physicalTenantActorSchedulers,
        cluster,
        clusterGossiper,
        brokerClient,
        meterRegistry,
        openTelemetry,
        Collections.unmodifiableMap(physicalTenantContexts),
        userServicesForTenant,
        passwordEncoder,
        jwtDecoderFactory,
        oidcClaimsProviderFactory,
        searchClientsProxy,
        exportedPositionSuppliers,
        nodeIdProvider,
        physicalTenantResolver,
        toBrokerCpuAllocationConfiguration(cpuAllocation));
  }

  private static CpuAllocationConfiguration toBrokerCpuAllocationConfiguration(
      final CpuAllocation allocation) {
    return switch (allocation.getMode()) {
      case NONE -> CpuAllocationConfiguration.disabled();
      case FIXED ->
          CpuAllocationConfiguration.enabled(
              allocation.getSamplePeriod(), allocation.getReservedFraction());
    };
  }

  private PhysicalTenantContext buildPhysicalTenantContext(
      final String physicalTenantId, final Camunda camunda) {
    final var securityConfig = EngineSecurityConfigFactory.create(camunda.getSecurity());
    final var authorizationConverter = new BrokerRequestAuthorizationConverter(securityConfig);

    final BrokerCfg brokerConfig;
    if (camunda == rootCamunda) {
      // this is for default tenant, with no override
      // This special handling is required so that legacy properties defined via `zeebe.broker.*`
      // are still applied to the default tenant. Its data directory is already the node-id-
      // provider-resolved one, since this is the very same BrokerCfg singleton that
      // NodeIdProviderConfiguration.resolvedDataDirectory() mutated.
      brokerConfig = rootBrokerCfg;
    } else {
      brokerConfig = BrokerBasedPropertiesOverride.convert(camunda);

      // repeat the initialization done for the root broker config.
      final var clusterCfg = brokerConfig.getCluster();
      final var currentInstance = nodeIdProvider.currentNodeInstance();
      clusterCfg.setNodeId(currentInstance.id());
      clusterCfg.setNodeVersion(currentInstance.version().version());
      brokerConfig.init(workingDirectory.toAbsolutePath().toString());

      // Every physical tenant shares the same node-level data directory root, resolved once for
      // this node (e.g. by a dynamic node id provider), rather than each tenant's BrokerCfg
      // deriving it independently from its own raw configuration.
      brokerConfig.getData().setDirectory(resolvedDataDirectory.directory());
    }

    final var featureFlags = brokerConfig.getExperimental().getFeatures().toFeatureFlags();

    final var exporterRepository =
        buildExporterRepository(predefinedExporterRepository(), brokerConfig);

    return new PhysicalTenantContext(
        securityConfig,
        authorizationConverter,
        featureFlags,
        brokerConfig,
        exporterRepository,
        secretStoreRegistries.forPhysicalTenant(physicalTenantId),
        new DefaultEngineFactory(),
        camunda.getSystem().getCpuAllocation().getShare(),
        hubFanoutFactory);
  }

  private ExporterRepository predefinedExporterRepository() {
    if (exporterDescriptors != null && !exporterDescriptors.isEmpty()) {
      LOGGER.info("Create ExporterRepository with predefined exporter descriptors.");
      return new ExporterRepository(exporterDescriptors);
    } else {
      return new ExporterRepository();
    }
  }

  private ExporterRepository buildExporterRepository(
      final ExporterRepository exporterRepository, final BrokerCfg cfg) {
    validateExporters(cfg.getExporters());
    exporterRepository.setLicenseKey(cfg.getLicenseKey());
    final var exporterEntries = cfg.getExporters().entrySet();
    for (final var exporterEntry : exporterEntries) {
      final var id = exporterEntry.getKey();
      final var exporterCfg = exporterEntry.getValue();
      try {
        exporterRepository.load(id, exporterCfg);
      } catch (final ExporterLoadException | ExternalJarLoadException e) {
        throw new IllegalStateException(
            "Failed to load exporter with configuration: " + exporterCfg, e);
      }
    }

    return exporterRepository;
  }

  private static void validateExporters(final Map<String, ExporterCfg> exporters) {
    final Set<Entry<String, ExporterCfg>> entries = exporters.entrySet();
    final var badExportersNames =
        entries.stream()
            .filter(entry -> entry.getValue().getClassName() == null)
            .map(Entry::getKey)
            .toList();

    if (!badExportersNames.isEmpty()) {
      throw new IllegalArgumentException(
          "Expected to find a 'className' configured for the exporter. Couldn't find a valid one for the following exporters "
              + badExportersNames);
    }
  }
}

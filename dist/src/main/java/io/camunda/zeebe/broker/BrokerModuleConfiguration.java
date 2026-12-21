/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker;

import io.atomix.cluster.AtomixCluster;
import io.camunda.application.commons.configuration.BrokerBasedConfiguration;
import io.camunda.application.commons.configuration.WorkingDirectoryConfiguration.WorkingDirectory;
import io.camunda.application.commons.exporter.DeclaredCredentialArguments;
import io.camunda.application.commons.exporter.RefreshableExporters;
import io.camunda.application.commons.pt.SchemaInitializer;
import io.camunda.application.commons.search.SearchExporterChecks;
import io.camunda.application.commons.secrets.ConfigurationSanitization;
import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.application.commons.secrets.SecretStoreRegistries;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.spring.oidc.ScopedJwtDecoderFactory;
import io.camunda.security.spring.oidc.ScopedOidcClaimsProviderFactory;
import io.camunda.service.UserServices;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.hub.HubFanoutConfiguration;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.broker.system.SystemContext;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.gateway.GatewayFactory;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.util.CloseableSilently;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * Entry point for the broker modules by using the the {@link io.camunda.application.Profile#BROKER}
 * profile, so that the appropriate broker application properties are applied.
 */
@Configuration(proxyBeanMethods = false)
@ComponentScan(
    basePackages = {
      "io.camunda.zeebe.broker",
      "io.camunda.zeebe.shared",
    })
@Profile("broker")
public class BrokerModuleConfiguration implements CloseableSilently {
  private static final Logger LOGGER = Loggers.SYSTEM_LOGGER;

  private final BrokerBasedConfiguration configuration;
  private final SpringBrokerBridge springBrokerBridge;
  private final ActorScheduler actorScheduler;
  private final PhysicalTenantActorSchedulers physicalTenantActorSchedulers;
  private final AtomixCluster cluster;
  private final BrokerClient brokerClient;
  private final BrokerShutdownHelper shutdownHelper;
  private final MeterRegistry meterRegistry;
  private final OpenTelemetry openTelemetry;
  private final UnifiedConfiguration unifiedConfiguration;
  private final PhysicalTenantResolver physicalTenantResolver;
  private final ServiceRegistry serviceRegistry;
  private final PasswordEncoder passwordEncoder;
  private final ScopedJwtDecoderFactory scopedJwtDecoderFactory;
  private final ScopedOidcClaimsProviderFactory scopedOidcClaimsProviderFactory;
  private final SearchClientsProxy searchClientsProxy;
  private final Map<String, IntFunction<Long>> rdbmsExportedPositionSuppliers;
  private final NodeIdProvider nodeIdProvider;
  private final WorkingDirectory workingDirectory;
  private final SecretStoreRegistries secretStoreRegistries;
  private final ResolvedDataDirectory resolvedDataDirectory;
  private final ObjectProvider<SchemaInitializer> schemaInitializer;
  private final FanoutFactory hubFanoutFactory;
  private final ObjectProvider<RefreshableClients> refreshableClients;
  private final ConfigurationSanitization sanitization;
  private final Environment environment;

  private Broker broker;
  private @Nullable RefreshableExporters refreshableExporters;

  @Autowired
  public BrokerModuleConfiguration(
      final BrokerBasedConfiguration configuration,
      final SpringBrokerBridge springBrokerBridge,
      final ActorScheduler actorScheduler,
      final PhysicalTenantActorSchedulers physicalTenantActorSchedulers,
      final AtomixCluster cluster,
      final BrokerClient brokerClient,
      final BrokerShutdownHelper shutdownHelper,
      final MeterRegistry meterRegistry,
      final UnifiedConfiguration unifiedConfiguration,
      final PhysicalTenantResolver physicalTenantResolver,
      // The ServiceRegistry is not available if you want to start-up the Standalone Broker
      @Autowired(required = false) final ServiceRegistry serviceRegistry,
      final PasswordEncoder passwordEncoder,
      @Autowired(required = false) final ScopedJwtDecoderFactory scopedJwtDecoderFactory,
      @Autowired(required = false)
          final ScopedOidcClaimsProviderFactory scopedOidcClaimsProviderFactory,
      @Autowired(required = false) final SearchClientsProxy searchClientsProxy,
      @Autowired(required = false) final Map<String, RdbmsMapperBundle> rdbmsMapperBundles,
      final NodeIdProvider nodeIdProvider,
      final WorkingDirectory workingDirectory,
      final SecretStoreRegistries secretStoreRegistries,
      final ResolvedDataDirectory resolvedDataDirectory,
      final ObjectProvider<SchemaInitializer> schemaInitializer,
      // none without camunda.hub.base-url: the cluster is not connected to Hub
      final ObjectProvider<FanoutFactory> hubFanoutFactory,
      final ObjectProvider<RefreshableClients> refreshableClients,
      final ConfigurationSanitization sanitization,
      final Environment environment,
      // Spring Boot provides a bean also when the SDK is disabled; none exists only without its
      // autoconfiguration
      final ObjectProvider<OpenTelemetry> openTelemetry) {
    this.configuration = configuration;
    this.springBrokerBridge = springBrokerBridge;
    this.actorScheduler = actorScheduler;
    this.physicalTenantActorSchedulers = physicalTenantActorSchedulers;
    this.cluster = cluster;
    this.brokerClient = brokerClient;
    this.shutdownHelper = shutdownHelper;
    this.meterRegistry = meterRegistry;
    this.openTelemetry = openTelemetry.getIfAvailable(OpenTelemetry::noop);
    this.unifiedConfiguration = unifiedConfiguration;
    this.physicalTenantResolver = physicalTenantResolver;
    this.serviceRegistry = serviceRegistry;
    this.passwordEncoder = passwordEncoder;
    this.scopedJwtDecoderFactory = scopedJwtDecoderFactory;
    this.scopedOidcClaimsProviderFactory = scopedOidcClaimsProviderFactory;
    this.searchClientsProxy = searchClientsProxy;
    rdbmsExportedPositionSuppliers = exportedPositionSuppliers(rdbmsMapperBundles);
    this.nodeIdProvider = nodeIdProvider;
    this.workingDirectory = workingDirectory;
    this.secretStoreRegistries = secretStoreRegistries;
    this.resolvedDataDirectory = resolvedDataDirectory;
    this.schemaInitializer = schemaInitializer;
    this.hubFanoutFactory = HubFanoutConfiguration.fanoutFactory(hubFanoutFactory);
    this.refreshableClients = refreshableClients;
    this.sanitization = sanitization;
    this.environment = environment;
  }

  @Bean(destroyMethod = "close")
  @DependsOn("bpmnParserPropertiesOverride")
  public Broker broker(
      @Autowired(required = false) final List<ExporterDescriptor> exporterDescriptors) {
    final Function<String, UserServices> userServicesForTenant =
        physicalTenantId -> serviceRegistry.userServices(physicalTenantId);
    final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory =
        GatewayFactory.jwtDecoderFactory(scopedJwtDecoderFactory);
    final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory =
        authentication -> scopedOidcClaimsProviderFactory.buildClaimsProvider(authentication);

    final SystemContext systemContext =
        new SystemContextLoader()
            .withShutdownTimeout(configuration.shutdownTimeout())
            .withRootBrokerCfg(configuration.config())
            .withRootCamunda(unifiedConfiguration.getCamunda())
            .withActorScheduler(actorScheduler)
            .withPhysicalTenantActorSchedulers(physicalTenantActorSchedulers)
            .withCluster(cluster)
            .withBrokerClient(brokerClient)
            .withMeterRegistry(meterRegistry)
            .withOpenTelemetry(openTelemetry)
            .withPhysicalTenantResolver(physicalTenantResolver)
            .withUserServicesForTenant(userServicesForTenant)
            .withPasswordEncoder(passwordEncoder)
            .withJwtDecoderFactory(jwtDecoderFactory)
            .withOidcClaimsProviderFactory(oidcClaimsProviderFactory)
            .withSearchClientsProxy(searchClientsProxy)
            .withNodeIdProvider(nodeIdProvider)
            .withWorkingDirectory(workingDirectory.path())
            .withExporterDescriptors(exporterDescriptors)
            .withExportedPositionSupplier(rdbmsExportedPositionSuppliers)
            .withSecretStoreRegistries(secretStoreRegistries)
            .withResolvedDataDirectory(resolvedDataDirectory)
            .withHubFanoutFactory(hubFanoutFactory)
            .createSystemContext();
    springBrokerBridge.registerShutdownHelper(shutdownHelper::initiateShutdown);
    springBrokerBridge.registerSchemaInitializerLookup(schemaInitializerLookupSupplier());
    processDeclaredCredentialArguments(systemContext);
    broker = new Broker(systemContext, springBrokerBridge, Collections.emptyList());
    refreshableClients.ifAvailable(
        clients ->
            refreshableExporters =
                RefreshableExporters.register(
                    physicalTenantResolver.getAll(),
                    exporters(systemContext),
                    clients,
                    SearchExporterChecks::of,
                    this::restartExporter));

    // already initiate starting the broker
    // to ensure that the necessary ports
    // get opened and other apps like
    // Operate can connect
    startBroker();

    return broker;
  }

  protected void startBroker() {
    broker.start();
  }

  protected void stopBroker() {
    try {
      if (refreshableExporters != null) {
        refreshableExporters.close();
      }
      if (broker != null) {
        broker.close();
      }
    } finally {
      cleanupWorkingDirectory();
    }
  }

  private void processDeclaredCredentialArguments(final SystemContext systemContext) {
    final Map<String, Map<String, Optional<Set<String>>>> declared = new LinkedHashMap<>();
    final Map<String, Map<String, Exporter>> ownExporters = new LinkedHashMap<>();
    systemContext
        .getPhysicalTenantContexts()
        .forEach(
            (tenantId, tenant) -> {
              declared.put(tenantId, registerExporterCredentials(tenantId, tenant));
              ownExporters.put(tenantId, boundExporters("camunda.physical-tenants." + tenantId));
            });
    DeclaredCredentialArguments.validate(
        boundExporters("camunda"),
        ownExporters,
        physicalTenantResolver.getAll(),
        declared,
        unifiedConfiguration.getCamunda().getSecrets().isRejectLiteralCredentials());
  }

  private Map<String, Optional<Set<String>>> registerExporterCredentials(
      final String tenantId, final PhysicalTenantContext tenant) {
    final var root = unifiedConfiguration.getCamunda().getData().getExporters();
    final var resolved =
        physicalTenantResolver.forPhysicalTenant(tenantId).getData().getExporters();
    // Only the implicit default tenant uses the root broker configuration with legacy overrides.
    final var usesRootBrokerConfig = tenant.config() == configuration.config();
    final Map<String, Optional<Set<String>>> declared = new LinkedHashMap<>();
    for (final var exporter : tenant.exporterRepository().getExporters().entrySet()) {
      final var id = exporter.getKey();
      final var paths = exporter.getValue().credentialArguments();
      declared.put(id, paths);
      final var effective = tenant.config().getExporters().get(id);
      if (effective == null) {
        continue;
      }
      final var values =
          DeclaredCredentialArguments.valuesToMask(
              paths.orElseGet(Set::of), root.get(id), resolved.get(id), effective);
      if (usesRootBrokerConfig && !root.containsKey(id)) {
        sanitization.registerLoadedLegacyExporter(id, values);
      } else {
        sanitization.registerLoadedExporter(tenantId, id, values);
      }
    }
    return declared;
  }

  // as configured, with secret references unresolved
  private Map<String, Exporter> boundExporters(final String prefix) {
    return Binder.get(environment)
        .bind(prefix + ".data.exporters", Bindable.mapOf(String.class, Exporter.class))
        .orElseGet(Map::of);
  }

  private static Map<String, Map<String, ExporterCfg>> exporters(
      final SystemContext systemContext) {
    final Map<String, Map<String, ExporterCfg>> exporters = new LinkedHashMap<>();
    systemContext
        .getPhysicalTenantContexts()
        .forEach((tenantId, tenant) -> exporters.put(tenantId, tenant.config().getExporters()));
    return exporters;
  }

  private CompletableFuture<Void> restartExporter(
      final String physicalTenantId,
      final String exporterId,
      final Map<String, @Nullable Object> args) {
    return springBrokerBridge
        .getAdminService(physicalTenantId)
        .map(adminService -> adminService.restartExporter(exporterId, args))
        .orElseGet(
            () ->
                CompletableFuture.failedFuture(
                    new IllegalStateException("The broker hasn't started yet")));
  }

  private static Map<String, IntFunction<Long>> exportedPositionSuppliers(
      final @Nullable Map<String, RdbmsMapperBundle> rdbmsMapperBundles) {
    if (rdbmsMapperBundles == null) {
      return Map.of();
    }
    final Map<String, IntFunction<Long>> suppliers = new HashMap<>();
    rdbmsMapperBundles.forEach(
        (physicalTenantId, rdbmsMapperBundle) ->
            suppliers.put(physicalTenantId, exportedPositionSupplier(rdbmsMapperBundle)));
    return Map.copyOf(suppliers);
  }

  private static IntFunction<Long> exportedPositionSupplier(
      final RdbmsMapperBundle rdbmsMapperBundle) {
    final var exporterPositionMapper = rdbmsMapperBundle.exporterPositionMapper();
    return partition -> {
      final var position = exporterPositionMapper.findOne(partition);
      return position == null ? null : position.lastExportedPosition();
    };
  }

  private @NonNull Function<String, Runnable> schemaInitializerLookupSupplier() {
    return tenantId -> {
      final var initializer = schemaInitializer.getIfAvailable();
      return initializer == null ? null : () -> initializer.initializeNow(tenantId);
    };
  }

  private void cleanupWorkingDirectory() {
    final var workingDirectory = configuration.workingDirectory();
    if (!workingDirectory.isTemporary()) {
      return;
    }

    LOGGER.debug("Deleting broker temporary working directory {}", workingDirectory.path());
    try {
      FileUtil.deleteFolderIfExists(workingDirectory.path());
    } catch (final IOException e) {
      LOGGER.warn("Failed to delete temporary directory {}", workingDirectory.path());
    }
  }

  @Override
  public void close() {
    stopBroker();
  }
}

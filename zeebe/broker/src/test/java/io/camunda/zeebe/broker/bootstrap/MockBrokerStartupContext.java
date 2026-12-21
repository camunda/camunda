/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.messaging.ManagedMessagingService;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.service.UserServices;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.PartitionRaftListener;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServicesImpl;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.jobstream.JobStreamService;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.management.BrokerAdminServiceImpl;
import io.camunda.zeebe.broker.system.management.CheckpointSchedulingService;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.broker.test.TestEngineFactory;
import io.camunda.zeebe.broker.transport.adminapi.AdminApiRequestHandler;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbResources;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.regioncontroller.RegionController;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.FeatureFlags;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.agrona.concurrent.SnowflakeIdGenerator;
import org.jspecify.annotations.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

public class MockBrokerStartupContext implements BrokerStartupContext {

  private BrokerInfo brokerInfo = mock(BrokerInfo.class);
  private BrokerCfg brokerConfiguration = mock(BrokerCfg.class);
  private SpringBrokerBridge springBrokerBridge = mock(SpringBrokerBridge.class);
  private ActorSchedulingService actorSchedulingService = mock(ActorSchedulingService.class);
  private ConcurrencyControl concurrencyControl = mock(ConcurrencyControl.class);
  private BrokerHealthCheckService healthCheckService = mock(BrokerHealthCheckService.class);
  private SearchClientsProxy searchClientsProxy = mock(SearchClientsProxy.class);
  private final Map<String, IntFunction<Long>> exportedPositionSuppliers = new LinkedHashMap<>();
  private List<PartitionListener> partitionListeners = List.of();
  private List<PartitionRaftListener> partitionRaftListeners = List.of();
  private ClusterServicesImpl clusterServices = mock(ClusterServicesImpl.class, RETURNS_DEEP_STUBS);
  private AdminApiRequestHandler adminApiService = mock(AdminApiRequestHandler.class);
  private AtomixServerTransport gatewayBrokerTransport = mock(AtomixServerTransport.class);
  private ManagedMessagingService apiMessagingService = mock(ManagedMessagingService.class);
  private DiskSpaceUsageMonitor diskSpaceUsageMonitor = mock(DiskSpaceUsageMonitor.class);
  private final ExporterRepository exporterRepository = mock(ExporterRepository.class);
  private final Map<String, JobStreamService> jobStreamServices = new LinkedHashMap<>();
  private PhysicalTenantActorSchedulers physicalTenantActorSchedulers =
      PhysicalTenantActorSchedulers.shared(mock(ActorScheduler.class));
  private final Map<String, PartitionManager> partitionManagers = new LinkedHashMap<>();
  private RocksDbResources sharedRocksDbResources;
  private final Map<String, BrokerAdminServiceImpl> brokerAdminServices = new LinkedHashMap<>();
  private ClusterConfigurationService clusterConfigurationService =
      mock(ClusterConfigurationService.class);
  private BrokerClient brokerClient = mock(BrokerClient.class);
  private Duration shutdownTimeout = Duration.ofSeconds(30);
  private SnowflakeIdGenerator requestIdGenerator = mock(SnowflakeIdGenerator.class);
  private ClusterBehaviorTracker clusterBehaviorTracker = mock(ClusterBehaviorTracker.class);
  private MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final EngineSecurityConfig securityConfiguration =
      EngineSecurityConfigurations.defaultConfig();
  private UserServices userServices = mock(UserServices.class);
  private PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
  private JwtDecoder jwtDecoder = mock(JwtDecoder.class);
  private OidcClaimsProvider oidcClaimsProvider = (jwtClaims, tokenValue) -> jwtClaims;
  private BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter =
      mock(BrokerRequestAuthorizationConverter.class);
  private FeatureFlags featureFlags = FeatureFlags.createDefaultForTests();
  private final Map<String, PhysicalTenantContext> physicalTenantContexts = new LinkedHashMap<>();
  private CheckpointSchedulingService checkpointSchedulingService =
      mock(CheckpointSchedulingService.class);
  private NodeIdProvider nodeIdProvider = mock(NodeIdProvider.class);
  private @Nullable SystemPartition systemPartition;
  private @Nullable SystemPartitionMetaStore metaStore;
  private @Nullable RegionController regionController;
  private PhysicalTenantIds physicalTenantIds = PhysicalTenantIds.DEFAULT;

  @Override
  public BrokerInfo getBrokerInfo() {
    return brokerInfo;
  }

  public void setBrokerInfo(final BrokerInfo brokerInfo) {
    this.brokerInfo = brokerInfo;
  }

  @Override
  public BrokerCfg getBrokerConfiguration() {
    return brokerConfiguration;
  }

  public void setBrokerConfiguration(final BrokerCfg brokerConfiguration) {
    this.brokerConfiguration = brokerConfiguration;
  }

  @Override
  public SpringBrokerBridge getSpringBrokerBridge() {
    return springBrokerBridge;
  }

  public void setSpringBrokerBridge(final SpringBrokerBridge springBrokerBridge) {
    this.springBrokerBridge = springBrokerBridge;
  }

  @Override
  public ActorSchedulingService getActorSchedulingService() {
    return actorSchedulingService;
  }

  @Override
  public PhysicalTenantActorSchedulers getPhysicalTenantActorSchedulers() {
    return physicalTenantActorSchedulers;
  }

  public void setPhysicalTenantActorSchedulers(
      final PhysicalTenantActorSchedulers physicalTenantActorSchedulers) {
    this.physicalTenantActorSchedulers = physicalTenantActorSchedulers;
  }

  public void setActorSchedulingService(final ActorSchedulingService actorSchedulingService) {
    this.actorSchedulingService = actorSchedulingService;
  }

  @Override
  public ConcurrencyControl getConcurrencyControl() {
    return concurrencyControl;
  }

  public void setConcurrencyControl(final ConcurrencyControl concurrencyControl) {
    this.concurrencyControl = concurrencyControl;
  }

  @Override
  public BrokerHealthCheckService getHealthCheckService() {
    return healthCheckService;
  }

  public void setHealthCheckService(final BrokerHealthCheckService healthCheckService) {
    this.healthCheckService = healthCheckService;
  }

  @Override
  public SearchClientsProxy getSearchClientsProxy() {
    return searchClientsProxy;
  }

  public void setSearchClientsProxy(final SearchClientsProxy searchClientsProxy) {
    this.searchClientsProxy = searchClientsProxy;
  }

  @Override
  public IntFunction<Long> getExportedPositionSupplier(final String physicalTenantId) {
    return exportedPositionSuppliers.get(physicalTenantId);
  }

  public void setExportedPositionSupplier(
      final String physicalTenantId, final IntFunction<Long> exportedPositionSupplier) {
    exportedPositionSuppliers.put(physicalTenantId, exportedPositionSupplier);
  }

  @Override
  public void addPartitionListener(final PartitionListener partitionListener) {}

  @Override
  public void removePartitionListener(final PartitionListener partitionListener) {}

  @Override
  public void addPartitionRaftListener(final PartitionRaftListener partitionListener) {}

  @Override
  public void removePartitionRaftListener(final PartitionRaftListener partitionListener) {}

  @Override
  public List<PartitionListener> getPartitionListeners() {
    return partitionListeners;
  }

  public void setPartitionListeners(final List<PartitionListener> partitionListeners) {
    this.partitionListeners = partitionListeners;
  }

  @Override
  public List<PartitionRaftListener> getPartitionRaftListeners() {
    return partitionRaftListeners;
  }

  public void setPartitionRaftListeners(final List<PartitionRaftListener> partitionRaftListeners) {
    this.partitionRaftListeners = partitionRaftListeners;
  }

  @Override
  public ClusterServicesImpl getClusterServices() {
    return clusterServices;
  }

  public void setClusterServices(final ClusterServicesImpl clusterServices) {
    this.clusterServices = clusterServices;
  }

  @Override
  public AdminApiRequestHandler getAdminApiService() {
    return adminApiService;
  }

  @Override
  public void setAdminApiService(final AdminApiRequestHandler adminApiService) {
    this.adminApiService = adminApiService;
  }

  @Override
  public AtomixServerTransport getGatewayBrokerTransport() {
    return gatewayBrokerTransport;
  }

  @Override
  public void setGatewayBrokerTransport(final AtomixServerTransport gatewayBrokerTransport) {
    this.gatewayBrokerTransport = gatewayBrokerTransport;
  }

  @Override
  public ManagedMessagingService getApiMessagingService() {
    return apiMessagingService;
  }

  @Override
  public void setApiMessagingService(final ManagedMessagingService apiMessagingService) {
    this.apiMessagingService = apiMessagingService;
  }

  @Override
  public DiskSpaceUsageMonitor getDiskSpaceUsageMonitor() {
    return diskSpaceUsageMonitor;
  }

  @Override
  public void setDiskSpaceUsageMonitor(final DiskSpaceUsageMonitor diskSpaceUsageMonitor) {
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
  }

  @Override
  public Map<String, PartitionManager> getPartitionManagers() {
    return Collections.unmodifiableMap(partitionManagers);
  }

  @Override
  public void addPartitionManager(
      final String physicalTenantId, final PartitionManager partitionManager) {
    partitionManagers.put(physicalTenantId, partitionManager);
  }

  @Override
  public void removePartitionManager(final String physicalTenantId) {
    partitionManagers.remove(physicalTenantId);
  }

  @Override
  public RocksDbResources getRocksDbResources() {
    return sharedRocksDbResources;
  }

  @Override
  public void setRocksDbResources(final RocksDbResources sharedRocksDbResources) {
    this.sharedRocksDbResources = sharedRocksDbResources;
  }

  @Override
  public BackupReadRateLimiter getBackupReadRateLimiter() {
    return BackupReadRateLimiter.unlimited();
  }

  @Override
  public BackupCompressionBudget getBackupCompressionBudget() {
    return BackupCompressionBudget.withConcurrency(1);
  }

  @Override
  public BrokerAdminServiceImpl getBrokerAdminService(final String physicalTenantId) {
    return brokerAdminServices.get(physicalTenantId);
  }

  @Override
  public void addBrokerAdminService(
      final String physicalTenantId, final BrokerAdminServiceImpl brokerAdminService) {
    brokerAdminServices.put(physicalTenantId, brokerAdminService);
  }

  @Override
  public void removeBrokerAdminService(final String physicalTenantId) {
    brokerAdminServices.remove(physicalTenantId);
  }

  @Override
  public JobStreamService getJobStreamService(final String physicalTenantId) {
    return jobStreamServices.get(physicalTenantId);
  }

  @Override
  public void addJobStreamService(final String physicalTenantId, final JobStreamService service) {
    jobStreamServices.put(physicalTenantId, service);
  }

  @Override
  public void removeJobStreamService(final String physicalTenantId) {
    jobStreamServices.remove(physicalTenantId);
  }

  @Override
  public ClusterConfigurationService getClusterConfigurationService() {
    return clusterConfigurationService;
  }

  @Override
  public void setClusterConfigurationService(
      final ClusterConfigurationService clusterConfigurationService) {
    this.clusterConfigurationService = clusterConfigurationService;
  }

  @Override
  public BrokerClient getBrokerClient() {
    return brokerClient;
  }

  public void setBrokerClient(final BrokerClient brokerClient) {
    this.brokerClient = brokerClient;
  }

  @Override
  public Duration getShutdownTimeout() {
    return shutdownTimeout;
  }

  public void setShutdownTimeout(final Duration shutdownTimeout) {
    this.shutdownTimeout = shutdownTimeout;
  }

  @Override
  public SnowflakeIdGenerator getRequestIdGenerator() {
    return requestIdGenerator;
  }

  @Override
  public void setRequestIdGenerator(final SnowflakeIdGenerator requestIdGenerator) {
    this.requestIdGenerator = requestIdGenerator;
  }

  @Override
  public ClusterBehaviorTracker getClusterBehaviorTracker() {
    return clusterBehaviorTracker;
  }

  @Override
  public void setClusterBehaviorTracker(final ClusterBehaviorTracker clusterBehaviorTracker) {
    this.clusterBehaviorTracker = clusterBehaviorTracker;
  }

  @Override
  public MeterRegistry getMeterRegistry() {
    return meterRegistry;
  }

  public void setMeterRegistry(final MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  @Override
  public PhysicalTenantContext getPhysicalTenantContext(final String physicalTenantId) {
    return physicalTenantContexts.computeIfAbsent(
        physicalTenantId,
        id ->
            new PhysicalTenantContext(
                securityConfiguration,
                brokerRequestAuthorizationConverter,
                featureFlags,
                brokerConfiguration,
                exporterRepository,
                new SecretStoreRegistry(Map.of()),
                TestEngineFactory.create(),
                null,
                FanoutFactories.NOT_CONNECTED));
  }

  @Override
  public Function<String, UserServices> getUserServicesForTenant() {
    return tenantId -> userServices;
  }

  @Override
  public PasswordEncoder getPasswordEncoder() {
    return passwordEncoder;
  }

  public void setPasswordEncoder(final PasswordEncoder passwordEncoder) {
    this.passwordEncoder = passwordEncoder;
  }

  @Override
  public Function<AuthenticationConfiguration, JwtDecoder> getJwtDecoderFactory() {
    return authConfig -> jwtDecoder;
  }

  @Override
  public Function<AuthenticationConfiguration, OidcClaimsProvider> getOidcClaimsProviderFactory() {
    return authConfig -> oidcClaimsProvider;
  }

  @Override
  public CheckpointSchedulingService getCheckpointSchedulingService() {
    return checkpointSchedulingService;
  }

  @Override
  public void setCheckpointSchedulingService(
      final CheckpointSchedulingService checkpointSchedulingService) {
    this.checkpointSchedulingService = checkpointSchedulingService;
  }

  @Override
  public NodeIdProvider getNodeIdProvider() {
    return nodeIdProvider;
  }

  public void setNodeIdProvider(final NodeIdProvider nodeIdProvider) {
    this.nodeIdProvider = nodeIdProvider;
  }

  @Override
  public CpuAllocationConfiguration getCpuAllocationConfiguration() {
    return CpuAllocationConfiguration.disabled();
  }

  @Override
  public PhysicalTenantCpuAccounting getPhysicalTenantCpuAccounting() {
    return null;
  }

  @Override
  public void setPhysicalTenantCpuAccounting(final PhysicalTenantCpuAccounting accounting) {
    throw new UnsupportedOperationException("CPU accounting is disabled");
  }

  @Override
  public PhysicalTenantIds getPhysicalTenantIds() {
    return physicalTenantIds;
  }

  public void setPhysicalTenantIds(final PhysicalTenantIds physicalTenantIds) {
    this.physicalTenantIds = physicalTenantIds;
  }

  public void setPhysicalTenantContext(
      final String physicalTenantId, final PhysicalTenantContext context) {
    physicalTenantContexts.put(physicalTenantId, context);
  }

  public void setUserServices(final UserServices userServices) {
    this.userServices = userServices;
  }

  public void setJwtDecoder(final JwtDecoder jwtDecoder) {
    this.jwtDecoder = jwtDecoder;
  }

  public void setOidcClaimsProvider(final OidcClaimsProvider oidcClaimsProvider) {
    this.oidcClaimsProvider = oidcClaimsProvider;
  }

  public void setBrokerRequestAuthorizationConverter(
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter) {
    this.brokerRequestAuthorizationConverter = brokerRequestAuthorizationConverter;
  }

  public void setFeatureFlags(final FeatureFlags featureFlags) {
    this.featureFlags = featureFlags;
  }

  @Override
  public @Nullable SystemPartition getSystemPartition() {
    return systemPartition;
  }

  @Override
  public void setSystemPartition(final @Nullable SystemPartition systemPartition) {
    this.systemPartition = systemPartition;
  }

  @Override
  public @Nullable SystemPartitionMetaStore getMetaStore() {
    return metaStore;
  }

  @Override
  public void setMetaStore(final @Nullable SystemPartitionMetaStore metaStore) {
    this.metaStore = metaStore;
  }

  @Override
  public @Nullable RegionController getRegionController() {
    return regionController;
  }

  @Override
  public void setRegionController(final @Nullable RegionController regionController) {
    this.regionController = regionController;
  }
}

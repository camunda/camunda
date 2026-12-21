/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static java.util.Collections.unmodifiableList;
import static java.util.Objects.requireNonNull;

import io.atomix.cluster.messaging.ManagedMessagingService;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.service.UserServices;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.PartitionRaftListener;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServicesImpl;
import io.camunda.zeebe.broker.jobstream.JobStreamService;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreFactory;
import io.camunda.zeebe.broker.system.management.BrokerAdminServiceImpl;
import io.camunda.zeebe.broker.system.management.CheckpointSchedulingService;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.broker.transport.adminapi.AdminApiRequestHandler;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbResources;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.regioncontroller.RegionController;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.agrona.concurrent.SnowflakeIdGenerator;
import org.jspecify.annotations.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

public final class BrokerStartupContextImpl implements BrokerStartupContext {

  private final BrokerInfo brokerInfo;
  private final BrokerCfg configuration;
  private final SpringBrokerBridge springBrokerBridge;
  private final ActorSchedulingService actorScheduler;
  private final PhysicalTenantActorSchedulers physicalTenantActorSchedulers;
  private final BrokerHealthCheckService healthCheckService;
  private final ClusterServicesImpl clusterServices;
  private final BrokerClient brokerClient;
  private final List<PartitionListener> partitionListeners = new ArrayList<>();
  private final List<PartitionRaftListener> partitionRaftListeners = new ArrayList<>();
  private final Duration shutdownTimeout;
  private final MeterRegistry meterRegistry;
  private final OpenTelemetry openTelemetry;
  private final Map<String, PhysicalTenantContext> physicalTenantContexts;
  private final Function<String, UserServices> userServicesForTenant;
  private final PasswordEncoder passwordEncoder;
  private final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory;
  private final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory;
  private final SearchClientsProxy searchClientsProxy;
  private final Map<String, IntFunction<Long>> exportedPositionSuppliers;
  private final NodeIdProvider nodeIdProvider;
  private final PhysicalTenantIds physicalTenantIds;
  private final CpuAllocationConfiguration cpuAllocationConfiguration;
  private @Nullable PhysicalTenantCpuAccounting physicalTenantCpuAccounting;

  private ConcurrencyControl concurrencyControl;
  private DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private AtomixServerTransport gatewayBrokerTransport;
  private SnowflakeIdGenerator requestIdGenerator;
  private ClusterBehaviorTracker clusterBehaviorTracker;
  private ManagedMessagingService commandApiMessagingService;
  private AdminApiRequestHandler adminApiService;
  private final Map<String, JobStreamService> jobStreamServices = new LinkedHashMap<>();
  private final Map<String, PartitionManager> partitionManagers = new ConcurrentHashMap<>();
  private final Map<String, BrokerAdminServiceImpl> brokerAdminServices = new LinkedHashMap<>();
  private RocksDbResources sharedRocksDbResources;
  private final BackupReadRateLimiter backupReadRateLimiter;
  private final BackupCompressionBudget backupCompressionBudget = BackupCompressionBudget.create();
  private ClusterConfigurationService clusterConfigurationService;
  private CheckpointSchedulingService checkpointSchedulingService;
  private @Nullable SystemPartition systemPartition;
  private @Nullable SystemPartitionMetaStore metaStore;
  private @Nullable RegionController regionController;

  public BrokerStartupContextImpl(
      final BrokerInfo brokerInfo,
      final BrokerCfg configuration,
      final SpringBrokerBridge springBrokerBridge,
      final ActorSchedulingService actorScheduler,
      final PhysicalTenantActorSchedulers physicalTenantActorSchedulers,
      final BrokerHealthCheckService healthCheckService,
      final ClusterServicesImpl clusterServices,
      final BrokerClient brokerClient,
      final List<PartitionListener> additionalPartitionListeners,
      final Duration shutdownTimeout,
      final MeterRegistry meterRegistry,
      final OpenTelemetry openTelemetry,
      final Map<String, PhysicalTenantContext> physicalTenantContexts,
      final Function<String, UserServices> userServicesForTenant,
      final PasswordEncoder passwordEncoder,
      final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory,
      final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory,
      final SearchClientsProxy searchClientsProxy,
      final Map<String, IntFunction<Long>> exportedPositionSuppliers,
      final NodeIdProvider nodeIdProvider,
      final PhysicalTenantIds physicalTenantIds,
      final CpuAllocationConfiguration cpuAllocationConfiguration) {

    this.brokerInfo = requireNonNull(brokerInfo);
    this.configuration = requireNonNull(configuration);
    this.springBrokerBridge = requireNonNull(springBrokerBridge);
    this.actorScheduler = requireNonNull(actorScheduler);
    this.physicalTenantActorSchedulers = requireNonNull(physicalTenantActorSchedulers);
    this.healthCheckService = requireNonNull(healthCheckService);
    this.clusterServices = requireNonNull(clusterServices);
    this.brokerClient = brokerClient;
    this.shutdownTimeout = shutdownTimeout;
    this.meterRegistry = requireNonNull(meterRegistry);
    this.openTelemetry = requireNonNull(openTelemetry);
    this.physicalTenantContexts = Map.copyOf(physicalTenantContexts);
    this.userServicesForTenant = userServicesForTenant;
    this.passwordEncoder = passwordEncoder;
    this.jwtDecoderFactory = jwtDecoderFactory;
    this.oidcClaimsProviderFactory = oidcClaimsProviderFactory;
    this.searchClientsProxy = searchClientsProxy;
    this.exportedPositionSuppliers = Map.copyOf(exportedPositionSuppliers);
    this.nodeIdProvider = requireNonNull(nodeIdProvider);
    this.physicalTenantIds = requireNonNull(physicalTenantIds);
    this.cpuAllocationConfiguration = requireNonNull(cpuAllocationConfiguration);
    partitionListeners.addAll(additionalPartitionListeners);
    backupReadRateLimiter =
        BackupStoreFactory.createReadRateLimiter(
            configuration.getData().getBackup(),
            this.physicalTenantContexts.values().stream()
                .map(context -> context.config().getData().getBackup())
                .toList());
  }

  @Override
  public String toString() {
    return "BrokerStartupContextImpl{" + "broker=" + brokerInfo.brokerIdStr() + '}';
  }

  @Override
  public BrokerInfo getBrokerInfo() {
    return brokerInfo;
  }

  @Override
  public BrokerCfg getBrokerConfiguration() {
    return configuration;
  }

  @Override
  public SpringBrokerBridge getSpringBrokerBridge() {
    return springBrokerBridge;
  }

  @Override
  public ActorSchedulingService getActorSchedulingService() {
    return actorScheduler;
  }

  @Override
  public PhysicalTenantActorSchedulers getPhysicalTenantActorSchedulers() {
    return physicalTenantActorSchedulers;
  }

  @Override
  public ConcurrencyControl getConcurrencyControl() {
    return concurrencyControl;
  }

  public void setConcurrencyControl(final ConcurrencyControl concurrencyControl) {
    this.concurrencyControl = Objects.requireNonNull(concurrencyControl);
  }

  @Override
  public BrokerHealthCheckService getHealthCheckService() {
    return healthCheckService;
  }

  @Override
  public SearchClientsProxy getSearchClientsProxy() {
    return searchClientsProxy;
  }

  @Override
  public @Nullable IntFunction<Long> getExportedPositionSupplier(final String physicalTenantId) {
    return exportedPositionSuppliers.get(physicalTenantId);
  }

  @Override
  public void addPartitionListener(final PartitionListener listener) {
    partitionListeners.add(requireNonNull(listener));
  }

  @Override
  public void removePartitionListener(final PartitionListener listener) {
    partitionListeners.remove(requireNonNull(listener));
  }

  @Override
  public void addPartitionRaftListener(final PartitionRaftListener listener) {
    partitionRaftListeners.add(requireNonNull(listener));
  }

  @Override
  public void removePartitionRaftListener(final PartitionRaftListener listener) {
    partitionRaftListeners.remove(requireNonNull(listener));
  }

  @Override
  public List<PartitionListener> getPartitionListeners() {
    return unmodifiableList(partitionListeners);
  }

  @Override
  public List<PartitionRaftListener> getPartitionRaftListeners() {
    return unmodifiableList(partitionRaftListeners);
  }

  @Override
  public ClusterServicesImpl getClusterServices() {
    return clusterServices;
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
    return commandApiMessagingService;
  }

  @Override
  public void setApiMessagingService(final ManagedMessagingService commandApiMessagingService) {
    this.commandApiMessagingService = commandApiMessagingService;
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
    return backupReadRateLimiter;
  }

  @Override
  public BackupCompressionBudget getBackupCompressionBudget() {
    return backupCompressionBudget;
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

  @Override
  public Duration getShutdownTimeout() {
    return shutdownTimeout;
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

  @Override
  public OpenTelemetry getOpenTelemetry() {
    return openTelemetry;
  }

  @Override
  public PhysicalTenantContext getPhysicalTenantContext(final String physicalTenantId) {
    if (!physicalTenantContexts.containsKey(physicalTenantId)) {
      throw new IllegalArgumentException("Unknown physical tenant id '" + physicalTenantId + "'");
    }
    return physicalTenantContexts.get(physicalTenantId);
  }

  @Override
  public Function<String, UserServices> getUserServicesForTenant() {
    return userServicesForTenant;
  }

  @Override
  public PasswordEncoder getPasswordEncoder() {
    return passwordEncoder;
  }

  @Override
  public Function<AuthenticationConfiguration, JwtDecoder> getJwtDecoderFactory() {
    return jwtDecoderFactory;
  }

  @Override
  public Function<AuthenticationConfiguration, OidcClaimsProvider> getOidcClaimsProviderFactory() {
    return oidcClaimsProviderFactory;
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

  @Override
  public CpuAllocationConfiguration getCpuAllocationConfiguration() {
    return cpuAllocationConfiguration;
  }

  @Override
  public @Nullable PhysicalTenantCpuAccounting getPhysicalTenantCpuAccounting() {
    return physicalTenantCpuAccounting;
  }

  @Override
  public void setPhysicalTenantCpuAccounting(
      final @Nullable PhysicalTenantCpuAccounting accounting) {
    physicalTenantCpuAccounting = accounting;
  }

  @Override
  public PhysicalTenantIds getPhysicalTenantIds() {
    return physicalTenantIds;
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

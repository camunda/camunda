/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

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
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.agrona.concurrent.SnowflakeIdGenerator;
import org.jspecify.annotations.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/**
 * Context that is utilized during broker startup and shutdown process. It contains dependencies
 * that are needed during the startup/shutdown. It is a modifiable context and will be updated
 * during startup or shutdown.
 */
public interface BrokerStartupContext {

  BrokerInfo getBrokerInfo();

  /**
   * Return the broker configuration shared across all physical tenants. This should be used only
   * for broker-wide configuration. The components that run per physical tenant must use the
   * configuration from #getPhysicalTenantContext(String physicalTenantId) instead.
   *
   * @return the broker-wide configuration shared across all physical tenants
   */
  BrokerCfg getBrokerConfiguration();

  SpringBrokerBridge getSpringBrokerBridge();

  ActorSchedulingService getActorSchedulingService();

  /** Returns the schedulers on which the partition actors of the physical tenants run. */
  PhysicalTenantActorSchedulers getPhysicalTenantActorSchedulers();

  ConcurrencyControl getConcurrencyControl();

  BrokerHealthCheckService getHealthCheckService();

  SearchClientsProxy getSearchClientsProxy();

  /**
   * Returns the RDBMS exported-position supplier for the given physical tenant, or {@code null} if
   * no RDBMS secondary storage is configured for that tenant.
   */
  @Nullable IntFunction<Long> getExportedPositionSupplier(String physicalTenantId);

  void addPartitionListener(PartitionListener partitionListener);

  void removePartitionListener(PartitionListener partitionListener);

  void addPartitionRaftListener(PartitionRaftListener partitionListener);

  void removePartitionRaftListener(PartitionRaftListener partitionListener);

  List<PartitionListener> getPartitionListeners();

  List<PartitionRaftListener> getPartitionRaftListeners();

  ClusterServicesImpl getClusterServices();

  AdminApiRequestHandler getAdminApiService();

  void setAdminApiService(AdminApiRequestHandler adminApiService);

  AtomixServerTransport getGatewayBrokerTransport();

  void setGatewayBrokerTransport(AtomixServerTransport gatewayBrokerTransport);

  ManagedMessagingService getApiMessagingService();

  void setApiMessagingService(ManagedMessagingService commandApiMessagingService);

  DiskSpaceUsageMonitor getDiskSpaceUsageMonitor();

  void setDiskSpaceUsageMonitor(DiskSpaceUsageMonitor diskSpaceUsageMonitor);

  JobStreamService getJobStreamService(String physicalTenantId);

  void addJobStreamService(String physicalTenantId, JobStreamService service);

  void removeJobStreamService(String physicalTenantId);

  /** Returns all currently registered partition managers, keyed by physical tenant ID. */
  Map<String, PartitionManager> getPartitionManagers();

  /** Registers a partition manager for the given physical tenant ID. */
  void addPartitionManager(String physicalTenantId, PartitionManager partitionManager);

  /** Deregisters the partition manager for the given physical tenant ID. */
  void removePartitionManager(String physicalTenantId);

  /**
   * Returns the broker-wide shared RocksDB cache and write buffer manager. Allocated once per
   * broker and shared across every physical tenant's partition manager.
   */
  RocksDbResources getRocksDbResources();

  void setRocksDbResources(RocksDbResources sharedRocksDbResources);

  /**
   * The limiter for how fast backups read from the data disk. Like {@link #getRocksDbResources()},
   * it is created once per broker and shared across every physical tenant's partition manager, so
   * that all backups of the broker together stay within the configured rate.
   */
  BackupReadRateLimiter getBackupReadRateLimiter();

  /**
   * The broker-wide budget for CPU-intensive backup compression, shared across all physical tenants
   * and partitions so parallel uploads cannot trigger CFS throttling.
   */
  BackupCompressionBudget getBackupCompressionBudget();

  BrokerAdminServiceImpl getBrokerAdminService(String physicalTenantId);

  void addBrokerAdminService(String physicalTenantId, BrokerAdminServiceImpl brokerAdminService);

  void removeBrokerAdminService(String physicalTenantId);

  ClusterConfigurationService getClusterConfigurationService();

  void setClusterConfigurationService(ClusterConfigurationService clusterConfigurationService);

  BrokerClient getBrokerClient();

  Duration getShutdownTimeout();

  SnowflakeIdGenerator getRequestIdGenerator();

  void setRequestIdGenerator(SnowflakeIdGenerator requestIdGenerator);

  /**
   * The tracker of the capabilities this broker supports and the cluster has enabled. Like {@link
   * #getRocksDbResources()}, there is one per broker, shared by the partitions of every physical
   * tenant.
   */
  ClusterBehaviorTracker getClusterBehaviorTracker();

  void setClusterBehaviorTracker(ClusterBehaviorTracker clusterBehaviorTracker);

  MeterRegistry getMeterRegistry();

  default OpenTelemetry getOpenTelemetry() {
    return OpenTelemetry.noop();
  }

  /**
   * Returns the context for the given physical tenant.
   *
   * @throws IllegalArgumentException if the physical tenant id is unknown
   */
  PhysicalTenantContext getPhysicalTenantContext(String physicalTenantId);

  Function<String, UserServices> getUserServicesForTenant();

  PasswordEncoder getPasswordEncoder();

  Function<AuthenticationConfiguration, JwtDecoder> getJwtDecoderFactory();

  Function<AuthenticationConfiguration, OidcClaimsProvider> getOidcClaimsProviderFactory();

  CheckpointSchedulingService getCheckpointSchedulingService();

  void setCheckpointSchedulingService(CheckpointSchedulingService checkpointSchedulingService);

  NodeIdProvider getNodeIdProvider();

  /** Returns the system partition, or {@code null} if it is disabled or not started. */
  @Nullable SystemPartition getSystemPartition();

  void setSystemPartition(@Nullable SystemPartition systemPartition);

  /**
   * Returns the cluster metadata store on the system partition, or {@code null} if the system
   * partition is disabled or not started. It is available to every step after the one that starts
   * it, and its content is complete once its replica has caught up with the log.
   */
  @Nullable SystemPartitionMetaStore getMetaStore();

  void setMetaStore(@Nullable SystemPartitionMetaStore metaStore);

  /** Returns the region controller, or {@code null} if it is disabled or not started. */
  @Nullable RegionController getRegionController();

  void setRegionController(@Nullable RegionController regionController);

  /** Returns the physical tenant IDs this broker should run. */
  PhysicalTenantIds getPhysicalTenantIds();

  CpuAllocationConfiguration getCpuAllocationConfiguration();

  @Nullable PhysicalTenantCpuAccounting getPhysicalTenantCpuAccounting();

  void setPhysicalTenantCpuAccounting(@Nullable PhysicalTenantCpuAccounting accounting);
}

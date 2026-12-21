/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static java.util.Objects.requireNonNull;

import io.atomix.cluster.messaging.ManagedMessagingService;
import io.camunda.zeebe.broker.clustering.ClusterServicesImpl;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.system.management.BrokerAdminService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.regioncontroller.RegionController;
import java.util.Map;
import org.jspecify.annotations.Nullable;

final class BrokerContextImpl implements BrokerContext {

  private final ClusterServicesImpl clusterServices;
  private final DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private final PartitionManager partitionManager;
  private final Map<String, PartitionManager> partitionManagers;
  private final BrokerAdminService brokerAdminService;
  private final ManagedMessagingService apiMessagingService;
  private final @Nullable SystemPartition systemPartition;
  private final @Nullable SystemPartitionMetaStore metaStore;
  private final @Nullable RegionController regionController;

  BrokerContextImpl(
      final DiskSpaceUsageMonitor diskSpaceUsageMonitor,
      final ClusterServicesImpl clusterServices,
      final PartitionManager partitionManager,
      final Map<String, PartitionManager> partitionManagers,
      final BrokerAdminService brokerAdminService,
      final ManagedMessagingService apiMessagingService,
      final @Nullable SystemPartition systemPartition,
      final @Nullable SystemPartitionMetaStore metaStore,
      final @Nullable RegionController regionController) {
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
    this.clusterServices = requireNonNull(clusterServices);
    this.partitionManager = requireNonNull(partitionManager);
    this.partitionManagers = requireNonNull(partitionManagers);
    this.brokerAdminService = requireNonNull(brokerAdminService);
    this.apiMessagingService = requireNonNull(apiMessagingService);
    this.systemPartition = systemPartition;
    this.metaStore = metaStore;
    this.regionController = regionController;
  }

  @Override
  public ClusterServicesImpl getClusterServices() {
    return clusterServices;
  }

  @Override
  public DiskSpaceUsageMonitor getDiskSpaceUsageMonitor() {
    return diskSpaceUsageMonitor;
  }

  @Override
  public PartitionManager getPartitionManager() {
    return partitionManager;
  }

  @Override
  public Map<String, PartitionManager> getPartitionManagers() {
    return partitionManagers;
  }

  @Override
  public BrokerAdminService getBrokerAdminService() {
    return brokerAdminService;
  }

  @Override
  public ManagedMessagingService getApiMessagingService() {
    return apiMessagingService;
  }

  @Override
  public @Nullable SystemPartition getSystemPartition() {
    return systemPartition;
  }

  @Override
  public @Nullable SystemPartitionMetaStore getMetaStore() {
    return metaStore;
  }

  @Override
  public @Nullable RegionController getRegionController() {
    return regionController;
  }
}

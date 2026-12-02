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
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.system.management.BrokerAdminService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

final class BrokerContextImpl implements BrokerContext {

  private final ClusterServicesImpl clusterServices;
  private final DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private final PartitionManager partitionManager;
  private final Map<String, PartitionManager> partitionManagers;
  private final BrokerAdminService brokerAdminService;
  private final ManagedMessagingService apiMessagingService;
  private final @Nullable SystemPartition systemPartition;
  private final @Nullable PhysicalTenantCpuAccounting physicalTenantCpuAccounting;

  BrokerContextImpl(
      final DiskSpaceUsageMonitor diskSpaceUsageMonitor,
      final ClusterServicesImpl clusterServices,
      final PartitionManager partitionManager,
      final Map<String, PartitionManager> partitionManagers,
      final BrokerAdminService brokerAdminService,
      final ManagedMessagingService apiMessagingService,
      final @Nullable SystemPartition systemPartition,
      final @Nullable PhysicalTenantCpuAccounting physicalTenantCpuAccounting) {
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
    this.clusterServices = requireNonNull(clusterServices);
    this.partitionManager = requireNonNull(partitionManager);
    this.partitionManagers = requireNonNull(partitionManagers);
    this.brokerAdminService = requireNonNull(brokerAdminService);
    this.apiMessagingService = requireNonNull(apiMessagingService);
    this.systemPartition = systemPartition;
    this.physicalTenantCpuAccounting = physicalTenantCpuAccounting;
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
  public Optional<CpuUsage> getPhysicalTenantCpuUsage(final String physicalTenantId) {
    return physicalTenantCpuAccounting == null
        ? Optional.empty()
        : physicalTenantCpuAccounting.usage(physicalTenantId);
  }

  @Override
  public ManagedMessagingService getApiMessagingService() {
    return apiMessagingService;
  }

  @Override
  public @Nullable SystemPartition getSystemPartition() {
    return systemPartition;
  }
}

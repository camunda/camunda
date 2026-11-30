/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.configuration;

import io.camunda.zeebe.broker.partitioning.topology.StaticConfigurationGenerator;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ThreadsCfg;
import io.camunda.zeebe.dynamic.config.impl.AssignedPartitionsReader;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Sizes the broker's actor pools from the partitions the broker holds. The pools are fixed when
 * their scheduler is built, so a size is chosen once, when the pool is created.
 *
 * <p>The derived count is the partitions assigned to this broker in the persisted cluster
 * configuration; when nothing is persisted yet, the count the broker is expected to get from the
 * static partition distribution the cluster configuration manager derives on a fresh start.
 *
 * <p>The shared pool is sized at startup, from the file of the previous run: it runs the cluster
 * configuration manager, so it exists before that manager can persist the configuration of the
 * current run. The pool of a physical tenant is created when the tenant's first actor is submitted,
 * which is after the manager has run, so its file is the current one. Pools are not resized when
 * the assignment changes later.
 */
public final class ActorPoolSizing {

  private final BrokerCfg config;
  private final Map<String, Integer> configuredPartitionCountsPerTenant;

  /**
   * @param configuredPartitionCountsPerTenant the configured partition count of each physical
   *     tenant, as the cluster would bootstrap
   */
  public ActorPoolSizing(
      final BrokerCfg config, final Map<String, Integer> configuredPartitionCountsPerTenant) {
    this.config = config;
    this.configuredPartitionCountsPerTenant = configuredPartitionCountsPerTenant;
  }

  /**
   * The CPU and IO thread counts of the broker-wide actor pool. With dedicated tenant pools, the
   * partition actors run on the pools of their tenants, so the shared pool only runs the actors
   * that are not specific to a physical tenant (topology, health, cluster configuration) and keeps
   * the minimum. Without them, it runs the actors of every partition of the broker, and is sized
   * from their count.
   */
  public ThreadCounts sharedCounts() {
    if (config.getThreads().isPhysicalTenantActorPoolEnabled()) {
      return configuredOr(ThreadsCfg.MIN_SHARED_THREAD_COUNT);
    }
    return configuredOr(Math.max(assignedPartitions(), ThreadsCfg.MIN_SHARED_THREAD_COUNT));
  }

  /**
   * The default thread count of the dedicated pool of the given physical tenant: one thread per
   * partition replica of that tenant assigned to this broker. There is no floor like the shared
   * pool has: a tenant pool only runs the actors of its own partitions, so one replica needs one
   * thread.
   *
   * <p>Meant to be read when the pool is created, not when the broker starts, so that a pool
   * created for a tenant whose first partition is assigned later is sized from the assignment it
   * joins.
   */
  public int tenantDefaultCount(final String tenantId) {
    final var memberId = config.getCluster().getMemberId();
    final var persisted =
        AssignedPartitionsReader.readPartitionCounts(
            Path.of(config.getData().getDirectory()), memberId);
    final int assigned =
        persisted.containsKey(tenantId)
            ? persisted.get(tenantId)
            : StaticConfigurationGenerator.expectedPartitionCounts(
                    config, configuredPartitionCountsPerTenant, memberId)
                .getOrDefault(tenantId, 0);
    return Math.max(1, assigned);
  }

  private ThreadCounts configuredOr(final int derived) {
    return new ThreadCounts(
        Objects.requireNonNullElse(config.getThreads().getCpuThreadCount(), derived),
        Objects.requireNonNullElse(config.getThreads().getIoThreadCount(), derived));
  }

  private int assignedPartitions() {
    final var memberId = config.getCluster().getMemberId();
    final var persisted =
        AssignedPartitionsReader.readPartitionCounts(
            Path.of(config.getData().getDirectory()), memberId);
    // an empty map means the persisted assignment is not known, e.g. on the first start
    final var partitionCounts =
        persisted.isEmpty()
            ? StaticConfigurationGenerator.expectedPartitionCounts(
                config, configuredPartitionCountsPerTenant, memberId)
            : persisted;
    return partitionCounts.values().stream().mapToInt(Integer::intValue).sum();
  }

  record ThreadCounts(int cpu, int io) {}
}

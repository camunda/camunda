/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.configuration;

import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.partitioning.topology.StaticConfigurationGenerator;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ThreadsCfg;
import io.camunda.zeebe.dynamic.config.impl.AssignedPartitionsReader;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sizes the broker's actor pools from the partitions the broker holds. The pools are fixed when
 * their scheduler is built, so a size is chosen once, when the pool is created.
 *
 * <p>The derived count is the partitions assigned to this broker in the persisted cluster
 * configuration; when nothing is persisted yet, the count the broker is expected to get from the
 * static partition distribution the cluster configuration manager derives on a fresh start, when
 * that distribution can be derived from the configuration (see {@link #expectedPartitionCounts}).
 *
 * <p>The shared pool is sized at startup, from the file of the previous run: it runs the cluster
 * configuration manager, so it exists before that manager can persist the configuration of the
 * current run. The pool of a physical tenant is created when the tenant's first actor is submitted,
 * which is after the manager has run, so its file is the current one. Pools are not resized when
 * the assignment changes later.
 */
public final class ActorPoolSizing {

  private static final Logger LOGGER = LoggerFactory.getLogger(ActorPoolSizing.class);

  private final BrokerCfg config;
  private final Path dataDirectory;
  private final Map<String, Integer> configuredPartitionCountsPerTenant;

  /**
   * @param configuredPartitionCountsPerTenant the configured partition count of each physical
   *     tenant, as the cluster would bootstrap
   */
  public ActorPoolSizing(
      final BrokerCfg config,
      final ResolvedDataDirectory resolvedDataDirectory,
      final Map<String, Integer> configuredPartitionCountsPerTenant) {
    this.config = config;
    dataDirectory = Path.of(resolvedDataDirectory.directory());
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
    final var persisted = AssignedPartitionsReader.readPartitionCounts(dataDirectory, memberId);
    final int assigned =
        persisted.containsKey(tenantId)
            ? persisted.get(tenantId)
            : expectedPartitionCounts().getOrDefault(tenantId, 0);
    return Math.max(1, assigned);
  }

  /**
   * The partition count of each physical tenant that this broker is expected to get when the
   * cluster bootstraps from its configuration, or an empty map when it cannot be derived.
   *
   * <p>The distribution is only a prediction, so a configuration that cannot produce one must not
   * fail the startup of a broker that would otherwise start: a broker joining an existing cluster
   * is configured with the zones of that cluster, and their replicas need not add up to the
   * replication factor of this broker until the zone is added to the topology. That broker gets its
   * assignment from the cluster, not from its own configuration. A bootstrap node with a
   * configuration that cannot produce a distribution still fails, with the distributor's message,
   * when the cluster configuration manager initializes the topology.
   */
  private Map<String, Integer> expectedPartitionCounts() {
    try {
      return StaticConfigurationGenerator.expectedPartitionCounts(
          config, configuredPartitionCountsPerTenant, config.getCluster().getMemberId());
    } catch (final RuntimeException e) {
      LOGGER.debug(
          "Cannot derive the partition distribution from the configuration; sizing the actor pools"
              + " from the minimum instead",
          e);
      return Map.of();
    }
  }

  private ThreadCounts configuredOr(final int derived) {
    return new ThreadCounts(
        Objects.requireNonNullElse(config.getThreads().getCpuThreadCount(), derived),
        Objects.requireNonNullElse(config.getThreads().getIoThreadCount(), derived));
  }

  private int assignedPartitions() {
    final var memberId = config.getCluster().getMemberId();
    final var persisted = AssignedPartitionsReader.readPartitionCounts(dataDirectory, memberId);
    // an empty map means the persisted assignment is not known, e.g. on the first start
    final var partitionCounts = persisted.isEmpty() ? expectedPartitionCounts() : persisted;
    return partitionCounts.values().stream().mapToInt(Integer::intValue).sum();
  }

  record ThreadCounts(int cpu, int io) {}
}

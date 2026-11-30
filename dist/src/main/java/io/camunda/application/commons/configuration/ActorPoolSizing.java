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
 * their scheduler is built, so the shared pool is sized once at startup.
 *
 * <p>The shared pool's derived count is the partitions assigned to this broker in the persisted
 * cluster configuration, summed over the partition groups, whether or not the tenants have
 * dedicated pools. When nothing is persisted yet, it is the count the broker is expected to get
 * from the static partition distribution the cluster configuration manager derives on a fresh
 * start. A derived value is never lower than {@link ThreadsCfg#MIN_SHARED_THREAD_COUNT}.
 */
public final class ActorPoolSizing {

  private final BrokerCfg config;
  private final Map<String, Integer> configuredPartitionCountsPerTenant;

  /**
   * @param configuredPartitionCountsPerTenant the configured partition count of each physical
   *     tenant, as the cluster would bootstrap
   */
  public ActorPoolSizing(
      final BrokerCfg config,
      final Map<String, Integer> configuredPartitionCountsPerTenant) {
    this.config = config;
    this.configuredPartitionCountsPerTenant = configuredPartitionCountsPerTenant;
  }

  /** The CPU and IO thread counts of the broker-wide actor pool. */
  public ThreadCounts sharedCounts() {
    final int derived =
        Math.max(assignedPartitions(), ThreadsCfg.MIN_SHARED_THREAD_COUNT);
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

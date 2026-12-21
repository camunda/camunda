/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.topology;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.partitioning.distribution.FixedPartitionDistributor;
import io.camunda.zeebe.broker.partitioning.distribution.FixedPartitionDistributorBuilder;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ClusterCfg;
import io.camunda.zeebe.broker.system.configuration.PartitioningCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.dynamic.config.PartitionDistributor;
import io.camunda.zeebe.dynamic.config.StaticConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.ExporterState;
import io.camunda.zeebe.dynamic.config.state.ExporterState.State;
import io.camunda.zeebe.dynamic.config.state.ExportingConfig;
import io.camunda.zeebe.dynamic.config.state.ExportingState;
import io.camunda.zeebe.dynamic.config.state.PartitionDistributorConfig.ZoneSpec;
import io.camunda.zeebe.dynamic.config.util.RoundRobinPartitionDistributor;
import io.camunda.zeebe.dynamic.config.util.ZoneAwarePartitionDistributor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Utility class to determine partition distribution from the given cluster configuration. */
public final class StaticConfigurationGenerator {

  private StaticConfigurationGenerator() {}

  public static StaticConfiguration getStaticConfiguration(
      final BrokerCfg brokerCfg,
      final Map<String, BrokerCfg> physicalTenantConfigs,
      final MemberId localMemberId) {
    final var partitionCountPerTenant =
        physicalTenantConfigs.entrySet().stream()
            .collect(
                Collectors.toMap(
                    Entry::getKey, e -> e.getValue().getCluster().getPartitionsCount()));
    return getStaticConfiguration(
        brokerCfg, physicalTenantConfigs, partitionCountPerTenant, localMemberId);
  }

  /**
   * The static configuration with the given partition count per physical tenant instead of the
   * configured ones, e.g. the partition counts of the backups a fresh cluster is restored from.
   */
  public static StaticConfiguration getStaticConfiguration(
      final BrokerCfg brokerCfg,
      final Map<String, BrokerCfg> physicalTenantConfigs,
      final Map<String, Integer> partitionCountPerTenant,
      final MemberId localMemberId) {
    final var clusterCfg = brokerCfg.getCluster();
    final var partitioningCfg = brokerCfg.getExperimental().getPartitioning();
    final var replicationFactor = clusterCfg.getReplicationFactor();
    final var partitionDistributor = buildPartitionDistributor(partitioningCfg);
    final var clusterMembers = getRaftGroupMembers(clusterCfg, partitioningCfg);
    final var partitionIds = getSortedPartitionIds(partitionCountPerTenant);
    final var partitionConfig =
        physicalTenantConfigs.entrySet().stream()
            .collect(Collectors.toMap(Entry::getKey, e -> generatePartitionConfig(e.getValue())));
    final var clusterId = clusterCfg.getClusterId();

    return new StaticConfiguration(
        partitionDistributor,
        clusterMembers,
        localMemberId,
        partitionIds,
        replicationFactor,
        partitionConfig,
        clusterId);
  }

  /**
   * The number of partitions, per physical tenant, that the member with the given id is expected to
   * get: the assignment the cluster would bootstrap with, derived statically from the given
   * configuration. Meant for decisions that are needed before the cluster configuration manager can
   * run, such as sizing the actor scheduler.
   *
   * @param partitionCountPerTenant the configured partition count per physical tenant
   */
  public static Map<String, Integer> expectedPartitionCounts(
      final BrokerCfg brokerCfg,
      final Map<String, Integer> partitionCountPerTenant,
      final MemberId localMemberId) {
    // the partition configuration does not influence the distribution, so it is not derived here
    final var staticConfiguration =
        getStaticConfiguration(brokerCfg, Map.of(), partitionCountPerTenant, localMemberId);
    return partitionCountsByTenant(staticConfiguration, localMemberId);
  }

  /**
   * The number of partitions of each partition group (physical tenant) that the member gets in the
   * generated distribution, in any partition state (for example also {@code JOINING}). Groups the
   * member has no partitions in are absent.
   */
  private static Map<String, Integer> partitionCountsByTenant(
      final StaticConfiguration staticConfiguration, final MemberId memberId) {
    final Map<String, Integer> counts = new HashMap<>();
    for (final var metadata : staticConfiguration.generatePartitionDistribution()) {
      if (metadata.members().contains(memberId)) {
        counts.merge(metadata.id().group(), 1, Integer::sum);
      }
    }
    return counts;
  }

  private static PartitionDistributor buildPartitionDistributor(final PartitioningCfg config) {
    return switch (config.getScheme()) {
      case FIXED -> buildFixedPartitionDistributor(config);
      case ZONE_AWARE -> buildZoneAwarePartitionDistributor(config);
      default -> new RoundRobinPartitionDistributor();
    };
  }

  private static ZoneAwarePartitionDistributor buildZoneAwarePartitionDistributor(
      final PartitioningCfg config) {
    // the control zone holds no data, so no partition is placed on it
    final var specs =
        config.getZoneAware().zones().stream()
            .filter(zone -> !zone.isControl())
            .map(r -> new ZoneSpec(r.name(), r.numberOfReplicas(), r.priority()))
            .toList();
    return new ZoneAwarePartitionDistributor(specs);
  }

  private static FixedPartitionDistributor buildFixedPartitionDistributor(
      final PartitioningCfg config) {
    final var distributionBuilder = new FixedPartitionDistributorBuilder();

    for (final var partition : config.getFixed()) {
      for (final var node : partition.getNodes()) {
        distributionBuilder.assignMember(
            new PartitionId(partition.getPhysicalTenantId(), partition.getPartitionId()),
            node.getNodeId(),
            node.getPriority());
      }
    }

    return distributionBuilder.build();
  }

  private static Set<MemberId> getRaftGroupMembers(
      final ClusterCfg clusterCfg, final PartitioningCfg partitioningCfg) {
    if (partitioningCfg.getScheme() == Scheme.ZONE_AWARE) {
      return getZoneAwareRaftGroupMembers(partitioningCfg);
    }
    // Legacy path: node ids are always 0 to clusterSize - 1
    final int clusterSize = clusterCfg.getClusterSize();
    return IntStream.range(0, clusterSize)
        .mapToObj(nodeId -> MemberId.from(Integer.toString(nodeId)))
        .collect(Collectors.toSet());
  }

  /**
   * Generates composite {@link MemberId}s for all brokers in a zone-aware cluster. The format is
   * {@code "zone_localNodeId"} (e.g. {@code "us-east1_0"}). Local node IDs are 0-indexed within
   * each zone, derived from the {@link
   * io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg} configuration in the
   * same insertion order used by each broker to determine its own member ID.
   */
  private static Set<MemberId> getZoneAwareRaftGroupMembers(final PartitioningCfg partitioningCfg) {
    return partitioningCfg.getZoneAware().zones().stream()
        .flatMap(
            r ->
                IntStream.range(0, r.numberOfBrokers())
                    .mapToObj(localId -> MemberId.from(r.name(), localId)))
        .collect(Collectors.toSet());
  }

  private static List<PartitionId> getSortedPartitionIds(
      final Map<String, Integer> partitionCountPerTenant) {
    // partition ids start from 1
    return partitionCountPerTenant.entrySet().stream()
        .flatMap(
            ptConfig ->
                IntStream.rangeClosed(1, ptConfig.getValue())
                    .mapToObj(p -> new PartitionId(ptConfig.getKey(), p)))
        .sorted()
        .toList();
  }

  private static DynamicPartitionConfig generatePartitionConfig(final BrokerCfg brokerCfg) {
    final Map<String, ExporterState> exporters = new HashMap<>();
    brokerCfg
        .getExporters()
        .forEach(
            (exporterId, ignore) ->
                exporters.put(exporterId, new ExporterState(0, State.ENABLED, Optional.empty())));
    return new DynamicPartitionConfig(
        new ExportingConfig(ExportingState.EXPORTING, Map.copyOf(exporters)));
  }
}

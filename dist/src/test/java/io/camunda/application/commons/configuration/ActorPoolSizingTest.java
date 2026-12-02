/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.application.commons.configuration.ActorPoolSizing.ThreadCounts;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.FixedPartitionCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.impl.serializer.ProtoBufSerializer;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class ActorPoolSizingTest {
  private static final String TENANT = "tenant-a";

  @TempDir private Path dataDirectory;

  @Test
  void shouldUseTheConfiguredCountsOverTheDerivedCount() throws IOException {
    // given a broker with five persisted partitions and both counts configured
    final var config = config(8, 3, 3);
    persistPartitions(config, 5);
    config.getThreads().setCpuThreadCount(1);
    config.getThreads().setIoThreadCount(4);

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then
    assertThat(counts).isEqualTo(new ThreadCounts(1, 4));
  }

  @Test
  void shouldDeriveBothCountsFromThePersistedPartitions() throws IOException {
    // given a broker with five persisted partitions and nothing configured
    final var config = config(8, 3, 3);
    persistPartitions(config, 5);

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then
    assertThat(counts).isEqualTo(new ThreadCounts(5, 5));
  }

  @Test
  void shouldSumThePartitionsOfAllTenantsForTheSharedPool() throws IOException {
    // given a broker without dedicated tenant pools that holds three partitions of tenant-a and
    // two of tenant-b
    final var config = config(8, 3, 3);
    final var member = MemberId.from(config.getCluster().getZone(), 0);
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup("tenant-a")
            .updatePartitionGroupConfig(
                "tenant-a",
                group -> group.addMember(member, BrokerPartitionState.initialize(partitionsOf(3))))
            .initPartitionGroup("tenant-b")
            .updatePartitionGroupConfig(
                "tenant-b",
                group ->
                    group.addMember(member, BrokerPartitionState.initialize(partitionsOf(2, 4)))));

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then the shared pool runs the partition actors of every tenant of the broker
    assertThat(counts).isEqualTo(new ThreadCounts(5, 5));
  }

  @Test
  void shouldApplyTheFloorWhenTheMemberHasNoPersistedPartitions() throws IOException {
    // given a broker that is known to the cluster but holds no partition
    final var config = config(8, 3, 3);
    persistPartitions(config, 0);

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then the persisted assignment wins over the distribution, and is floored
    assertThat(counts).isEqualTo(new ThreadCounts(2, 2));
  }

  @Test
  void shouldKeepTheMinimumWhenTheTenantPoolsCarryThePartitionActors() throws IOException {
    // given a broker with five persisted partitions whose tenants have pools of their own
    final var config = config(8, 3, 3);
    config.getThreads().setPhysicalTenantActorPoolEnabled(true);
    persistPartitions(config, 5);

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then the shared pool only runs the actors that are not specific to a tenant, so the
    // partitions of the broker say nothing about its load
    assertThat(counts).isEqualTo(new ThreadCounts(2, 2));
  }

  @Test
  void shouldSizeTheTenantPoolFromThePersistedPartitionsOfItsTenant() throws IOException {
    // given a broker with five partitions of tenant-a and two of tenant-b
    final var config = config(8, 3, 3);
    final var member = MemberId.from(config.getCluster().getZone(), 0);
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup("tenant-a")
            .updatePartitionGroupConfig(
                "tenant-a",
                group -> group.addMember(member, BrokerPartitionState.initialize(partitionsOf(5))))
            .initPartitionGroup("tenant-b")
            .updatePartitionGroupConfig(
                "tenant-b",
                group ->
                    group.addMember(member, BrokerPartitionState.initialize(partitionsOf(2)))));

    // when
    final var sizing = sizing(config, Map.of("tenant-a", 8, "tenant-b", 8));

    // then each tenant pool is sized from the partitions of its own tenant
    assertThat(sizing.tenantDefaultCount("tenant-a")).isEqualTo(5);
    assertThat(sizing.tenantDefaultCount("tenant-b")).isEqualTo(2);
  }

  @Test
  void shouldSizeTheTenantPoolFromTheStaticDistributionWhenNothingIsPersisted() {
    // given a broker with no persisted configuration and eight partitions of tenant-a
    final var config = config(8, 3, 3);

    // when
    final var count = sizing(config, partitionCountPerTenant(config)).tenantDefaultCount(TENANT);

    // then the round robin assigns all eight partitions to the only broker of the cluster
    assertThat(count).isEqualTo(8);
  }

  @Test
  void shouldSizeTheTenantPoolOfATenantWithoutAssignedPartitionsAtOne() {
    // given a broker with no persisted configuration whose tenant holds no partition
    final var config = config(0, 1, 1);

    // when
    final var count = sizing(config, partitionCountPerTenant(config)).tenantDefaultCount(TENANT);

    // then a pool is only created when an actor is submitted, so it holds at least one thread
    assertThat(count).isEqualTo(1);
  }

  @ParameterizedTest(name = "partitions={0}, replication={1}, brokers={2} -> {3}")
  @MethodSource("distributionCases")
  void shouldDeriveFromTheStaticPartitionDistributionWhenNothingIsPersisted(
      final int partitions, final int replication, final int brokers, final int expected) {
    // given a broker with no persisted configuration
    final var config = config(partitions, replication, brokers);

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then
    assertThat(counts).isEqualTo(new ThreadCounts(expected, expected));
  }

  @Test
  void shouldDeriveFromTheFixedPartitionDistribution() {
    // given a broker with no persisted configuration and an explicit assignment
    final var config = config(5, 1, 3);
    config.getExperimental().getPartitioning().setScheme(Scheme.FIXED);
    config
        .getExperimental()
        .getPartitioning()
        .setFixed(
            List.of(
                fixedPartition(1, 0),
                fixedPartition(2, 0),
                fixedPartition(3, 0),
                fixedPartition(4, 0),
                fixedPartition(5, 1)));

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then broker 0 is explicitly assigned 4 partitions even though a round robin would give it 2
    assertThat(counts).isEqualTo(new ThreadCounts(4, 4));
  }

  @Test
  void shouldScopeTheDistributionToTheZoneOfTheBroker() {
    // given a broker with no persisted configuration in a zone-aware cluster
    final var config = config(6, 3, 6);
    config.getCluster().setZone("zone-a");
    config.getExperimental().getPartitioning().setScheme(Scheme.ZONE_AWARE);
    config
        .getExperimental()
        .getPartitioning()
        .setZoneAware(
            new ZoneAwareCfg(
                List.of(new ZoneCfg("zone-a", 3, 2, 1), new ZoneCfg("zone-b", 3, 1, 2))));

    // when
    final var counts = sizing(config, partitionCountPerTenant(config)).sharedCounts();

    // then
    assertThat(counts).isEqualTo(new ThreadCounts(4, 4));
  }

  @Test
  void shouldFallBackToTheMinimumWhenTheDistributionCannotBeDerived() {
    // given a broker joining an existing zone-aware cluster: its zones only add up to its
    // replication factor once the zone is added to the topology, and the assignment it joins comes
    // from the cluster, not from its own configuration
    final var config = config(2, 1, 3);
    config.getCluster().setZone("zone-a");
    config.getExperimental().getPartitioning().setScheme(Scheme.ZONE_AWARE);
    config
        .getExperimental()
        .getPartitioning()
        .setZoneAware(
            new ZoneAwareCfg(
                List.of(new ZoneCfg("zone-a", 1, 1, 100), new ZoneCfg("zone-b", 1, 1, 10))));

    // when
    final var sizing = sizing(config, partitionCountPerTenant(config));

    // then the sizing does not fail, and both pools keep their minimum
    assertThat(sizing.sharedCounts()).isEqualTo(new ThreadCounts(2, 2));
    assertThat(sizing.tenantDefaultCount(TENANT)).isEqualTo(1);
  }

  private static Stream<Arguments> distributionCases() {
    return Stream.of(
        Arguments.of(1, 1, 1, 2),
        Arguments.of(3, 3, 3, 3),
        Arguments.of(8, 3, 3, 8),
        // the round robin does not fill the first member to the ceiling; it gives it 5 of the 21
        // slots, and the pool is sized after the assignment the cluster actually applies
        Arguments.of(7, 3, 4, 5),
        Arguments.of(1, 1, 3, 2));
  }

  private static Map<String, Integer> partitionCountPerTenant(final BrokerCfg config) {
    return Map.of(TENANT, config.getCluster().getPartitionsCount());
  }

  private static FixedPartitionCfg fixedPartition(final int partitionId, final int nodeId) {
    final var partition = new FixedPartitionCfg();
    partition.setPhysicalTenantId(TENANT);
    partition.setPartitionId(partitionId);
    final var node = new FixedPartitionCfg.NodeCfg();
    node.setNodeId(nodeId);
    partition.setNodes(List.of(node));
    return partition;
  }

  private ActorPoolSizing sizing(
      final BrokerCfg config, final Map<String, Integer> partitionCountsPerTenant) {
    return new ActorPoolSizing(
        config, new ResolvedDataDirectory(dataDirectory.toString()), partitionCountsPerTenant);
  }

  private BrokerCfg config(final int partitions, final int replication, final int brokers) {
    final var config = new BrokerCfg();
    final var cluster = config.getCluster();
    cluster.setNodeId(0);
    cluster.setPartitionsCount(partitions);
    cluster.setReplicationFactor(replication);
    cluster.setClusterSize(brokers);
    return config;
  }

  private void persistPartitions(final BrokerCfg config, final int count) throws IOException {
    final var member = MemberId.from(config.getCluster().getZone(), 0);
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup(TENANT)
            .updatePartitionGroupConfig(
                TENANT,
                group ->
                    group.addMember(member, BrokerPartitionState.initialize(partitionsOf(count)))));
  }

  private static Map<Integer, PartitionState> partitionsOf(final int count) {
    return partitionsOf(count, 1);
  }

  private static Map<Integer, PartitionState> partitionsOf(final int count, final int firstId) {
    final var partitionConfig = DynamicPartitionConfig.init();
    final var partitions = new HashMap<Integer, PartitionState>();
    for (int id = firstId; id < firstId + count; id++) {
      partitions.put(id, PartitionState.active(1, partitionConfig));
    }
    return partitions;
  }

  private void persist(final CurrentClusterConfiguration configuration) throws IOException {
    PersistedCurrentClusterConfiguration.ofFile(
            dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
            new ProtoBufSerializer())
        .update(configuration);
  }
}

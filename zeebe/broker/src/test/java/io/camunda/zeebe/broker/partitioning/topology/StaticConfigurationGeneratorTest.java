/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.topology;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ClusterCfg;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.broker.system.configuration.PartitioningCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneRole;
import io.camunda.zeebe.dynamic.config.StaticConfiguration;
import io.camunda.zeebe.dynamic.config.state.ExporterState;
import io.camunda.zeebe.dynamic.config.state.ExporterState.State;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class StaticConfigurationGeneratorTest {

  @Test
  void shouldGenerateRoundRobinDistribution() {
    // given
    final var expectedDistribution =
        Map.of(
            1,
            Set.of(0, 1, 2),
            2,
            Set.of(1, 2, 3),
            3,
            Set.of(2, 3, 4),
            4,
            Set.of(3, 4, 5),
            5,
            Set.of(4, 5, 0),
            6,
            Set.of(5, 0, 1));

    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(6);
    clusterCfg.setPartitionsCount(6);
    clusterCfg.setReplicationFactor(3);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    // when
    final var partitionDistribution =
        StaticConfigurationGenerator.getStaticConfiguration(
                brokerCfg,
                Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, brokerCfg),
                MemberId.from("1"))
            .generatePartitionDistribution();

    // then
    // RoundRobinPartitionDistributorTest verifies more cases.
    final var actualDistribution = getDistribution(partitionDistribution);
    assertThat(actualDistribution).containsExactlyInAnyOrderEntriesOf(expectedDistribution);
  }

  private Map<Integer, Set<Integer>> getDistribution(
      final Set<PartitionMetadata> partitionDistribution) {
    return partitionDistribution.stream()
        .collect(
            Collectors.toMap(
                p -> p.id().number(),
                p ->
                    p.members().stream()
                        .map(m -> Integer.valueOf(m.id()))
                        .collect(Collectors.toSet())));
  }

  @Test
  void shouldGenerateFixedDistribution() throws IOException {
    final var expectedDistribution =
        Map.of(1, Set.of(0, 1, 2), 2, Set.of(1, 2, 0), 3, Set.of(0, 1, 2));
    final String config =
"""
fixed:
   - partitionId: 1
     nodes:
       - nodeId: 0
         priority: 1
       - nodeId: 1
         priority: 2
       - nodeId: 2
         priority: 3
   - partitionId: 2
     nodes:
       - nodeId: 0
         priority: 3
       - nodeId: 1
         priority: 2
       - nodeId: 2
         priority: 1
   - partitionId: 3
     nodes:
       - nodeId: 0
         priority: 2
       - nodeId: 1
         priority: 3
       - nodeId: 2
         priority: 2
""";

    final var partitioningCfg =
        new ObjectMapper(new YAMLFactory()).readValue(config, PartitioningCfg.class);
    partitioningCfg.setScheme(Scheme.FIXED);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(3);
    clusterCfg.setPartitionsCount(3);
    clusterCfg.setReplicationFactor(3);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);

    // when
    final var partitionDistribution =
        StaticConfigurationGenerator.getStaticConfiguration(
                brokerCfg,
                Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, brokerCfg),
                MemberId.from("1"))
            .generatePartitionDistribution();

    // then
    // FixedPartitionDistributorTest verifies more cases.
    final var actualDistribution = getDistribution(partitionDistribution);
    assertThat(actualDistribution).containsExactlyInAnyOrderEntriesOf(expectedDistribution);
  }

  @Test
  void shouldGeneratePartitionsAcrossMultiplePhysicalTenants() {
    // given -- two physical tenants, each with their own partition count
    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(3);
    clusterCfg.setPartitionsCount(2);
    clusterCfg.setReplicationFactor(3);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    final var tenantBClusterCfg = new ClusterCfg();
    tenantBClusterCfg.setClusterSize(3);
    tenantBClusterCfg.setPartitionsCount(3);
    tenantBClusterCfg.setReplicationFactor(3);
    final var tenantBBrokerCfg = new BrokerCfg();
    tenantBBrokerCfg.setCluster(tenantBClusterCfg);
    tenantBBrokerCfg.getExperimental().setPartitioning(partitioningCfg);
    tenantBBrokerCfg.setExporters(Map.of());

    final var physicalTenantConfigs = Map.of("tenantA", brokerCfg, "tenantB", tenantBBrokerCfg);

    // when
    final var staticConfiguration =
        StaticConfigurationGenerator.getStaticConfiguration(
            brokerCfg, physicalTenantConfigs, MemberId.from("1"));

    // then -- partition ids are generated per tenant, starting from 1 for each tenant
    assertThat(staticConfiguration.partitionIds())
        .containsExactlyInAnyOrder(
            new PartitionId("tenantA", 1),
            new PartitionId("tenantA", 2),
            new PartitionId("tenantB", 1),
            new PartitionId("tenantB", 2),
            new PartitionId("tenantB", 3));

    final var partitionDistribution = staticConfiguration.generatePartitionDistribution();
    assertThat(partitionDistribution).hasSize(5);
    assertThat(partitionDistribution.stream().map(PartitionMetadata::id))
        .containsExactlyInAnyOrder(
            new PartitionId("tenantA", 1),
            new PartitionId("tenantA", 2),
            new PartitionId("tenantB", 1),
            new PartitionId("tenantB", 2),
            new PartitionId("tenantB", 3));
  }

  @Test
  void shouldGenerateFixedDistributionUsingConfiguredPhysicalTenantId() throws IOException {
    // given -- fixed partitions explicitly assigned to different physical tenants
    final String config =
"""
fixed:
   - partitionId: 1
     physicalTenantId: tenantA
     nodes:
       - nodeId: 0
         priority: 1
   - partitionId: 1
     physicalTenantId: tenantB
     nodes:
       - nodeId: 1
         priority: 1
""";

    final var partitioningCfg =
        new ObjectMapper(new YAMLFactory()).readValue(config, PartitioningCfg.class);
    partitioningCfg.setScheme(Scheme.FIXED);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(2);
    clusterCfg.setReplicationFactor(1);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    final var physicalTenantConfigs = Map.of("tenantA", brokerCfg, "tenantB", brokerCfg);

    // when
    final var partitionDistribution =
        StaticConfigurationGenerator.getStaticConfiguration(
                brokerCfg, physicalTenantConfigs, MemberId.from("0"))
            .generatePartitionDistribution();

    // then -- each partition is assigned to the members configured for its physical tenant
    final var byId =
        partitionDistribution.stream().collect(Collectors.toMap(PartitionMetadata::id, p -> p));
    assertThat(byId.get(new PartitionId("tenantA", 1)).members()).containsExactly(member(0));
    assertThat(byId.get(new PartitionId("tenantB", 1)).members()).containsExactly(member(1));
  }

  private static MemberId member(final int id) {
    return MemberId.from(String.valueOf(id));
  }

  @Test
  void shouldReturnExpectedPartitionCountsPerPhysicalTenant() {
    // given -- RF 1, so each partition is assigned to exactly one member; member 0 gets every
    // other partition in the round robin order (tenantA-1, tenantA-3, tenantB-1)
    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(2);
    clusterCfg.setReplicationFactor(1);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    final var memberId = MemberId.from("0");

    // when
    final var partitionCounts =
        StaticConfigurationGenerator.expectedPartitionCounts(
            brokerCfg, Map.of("tenantA", 4, "tenantB", 2), memberId);

    // then -- counts are grouped per physical tenant, so a member with partitions in multiple
    // tenants gets one entry per tenant
    assertThat(partitionCounts)
        .containsExactlyInAnyOrderEntriesOf(Map.of("tenantA", 2, "tenantB", 1));
  }

  @Test
  void shouldReturnNoPartitionCountsForMemberWithoutPartitions() {
    // given -- a single partition assigned only to member 0, so member 1 holds no partitions
    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(2);
    clusterCfg.setReplicationFactor(1);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    final var memberId = MemberId.from("1");

    // when
    final var partitionCounts =
        StaticConfigurationGenerator.expectedPartitionCounts(
            brokerCfg, Map.of("tenantA", 1), memberId);

    // then -- the member is a cluster member, but holds no partition, so no tenant has a count
    assertThat(partitionCounts).isEmpty();
  }

  @Test
  void shouldReturnExportersInGeneratedPartitionConfig() {
    // given -- a broker with a configured exporter; the physical tenant configs are passed
    // separately, and exporter ids are keys in the map
    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(1);
    clusterCfg.setReplicationFactor(1);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of("exporter1", new ExporterCfg()));

    // when
    final var staticConfiguration =
        StaticConfigurationGenerator.getStaticConfiguration(
            brokerCfg, Map.of("tenantA", brokerCfg), MemberId.from("0"));

    // then -- the configured exporter is carried over to the tenant's partition config, enabled
    final var partitionConfig =
        staticConfiguration.partitionConfigPerPhysicalTenant().get("tenantA");
    assertThat(partitionConfig.exporting()).isNotNull();
    assertThat(partitionConfig.exporting().exporters())
        .containsExactlyEntriesOf(
            Map.of("exporter1", new ExporterState(0, State.ENABLED, Optional.empty())));
  }

  @Test
  void shouldGenerateZoneAwareDistribution() {
    // given — 2 zones: us-east (2 brokers, 2 replicas), us-west (1 broker, 1 replica)
    final var zoneAwareCfg =
        new ZoneAwareCfg(
            List.of(new ZoneCfg("us-east", 4, 2, 1000), new ZoneCfg("us-west", 2, 1, 500)));

    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ZONE_AWARE);
    partitioningCfg.setZoneAware(zoneAwareCfg);

    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(3);
    clusterCfg.setPartitionsCount(2);
    clusterCfg.setReplicationFactor(3);

    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    // when
    final var partitionDistribution =
        StaticConfigurationGenerator.getStaticConfiguration(
                brokerCfg,
                Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, brokerCfg),
                MemberId.from("us-east", 0))
            .generatePartitionDistribution();

    // then — every partition has 3 members (RF=3)
    assertThat(partitionDistribution).hasSize(2);
    partitionDistribution.forEach(p -> assertThat(p.members()).hasSize(3));

    // All members use zone_nodeId format
    partitionDistribution.forEach(
        p -> p.members().forEach(m -> assertThat(m.zone()).isNotNull().isIn("us-east", "us-west")));

    // Primary should be from the highest-priority zone (us-east)
    partitionDistribution.forEach(
        p -> assertThat(p.getPrimary().orElseThrow().isInZone("us-east")).isTrue());
  }

  @Test
  void shouldNotPlaceAnyPartitionOnTheControlZone() {
    // given two data zones and a control zone with one broker
    final var brokerCfg =
        controlZoneCluster(
            3,
            new ZoneCfg("zoneA", 3, 2, 1000),
            new ZoneCfg("zoneB", 3, 2, 500),
            new ZoneCfg("control", 1, 0, 1, ZoneRole.CONTROL));

    // when
    final var staticConfiguration = staticConfiguration(brokerCfg);
    final var partitionDistribution = staticConfiguration.generatePartitionDistribution();

    // then every partition has its 4 replicas in the data zones only
    assertThat(partitionDistribution).hasSize(3);
    partitionDistribution.forEach(
        p -> {
          assertThat(p.members()).hasSize(4);
          assertThat(p.members()).noneMatch(m -> m.isInZone("control"));
        });

    // and the broker of the control zone is still a member of the cluster
    assertThat(staticConfiguration.clusterMembers()).contains(MemberId.from("control", 0));
  }

  @Test
  void shouldNotPlaceAnyPartitionOnTheControlZoneWhenTheDataZonesHaveTheSamePriority() {
    // given zones of the same priority, so that the members are distributed round robin, and more
    // partitions than the control broker is far from
    final var brokerCfg =
        controlZoneCluster(
            6,
            new ZoneCfg("zoneA", 3, 2, 1000),
            new ZoneCfg("zoneB", 3, 2, 1000),
            new ZoneCfg("control", 1, 0, 1000, ZoneRole.CONTROL));

    // when
    final var partitionDistribution =
        staticConfiguration(brokerCfg).generatePartitionDistribution();

    // then
    assertThat(partitionDistribution).hasSize(6);
    partitionDistribution.forEach(
        p -> assertThat(p.members()).noneMatch(m -> m.isInZone("control")));
  }

  @Test
  void shouldRejectAControlZoneWithTheNameOfADataZone() {
    // given
    final var brokerCfg =
        controlZoneCluster(
            3,
            new ZoneCfg("zoneA", 3, 2, 1000),
            new ZoneCfg("zoneB", 3, 2, 500),
            new ZoneCfg("zoneA", 1, 0, 1, ZoneRole.CONTROL));

    // when / then
    assertThatThrownBy(() -> staticConfiguration(brokerCfg))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unique");
  }

  private static BrokerCfg controlZoneCluster(final int partitions, final ZoneCfg... zones) {
    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ZONE_AWARE);
    partitioningCfg.setZoneAware(new ZoneAwareCfg(List.of(zones)));

    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(List.of(zones).stream().mapToInt(ZoneCfg::numberOfBrokers).sum());
    clusterCfg.setPartitionsCount(partitions);
    clusterCfg.setReplicationFactor(
        List.of(zones).stream().mapToInt(ZoneCfg::numberOfReplicas).sum());

    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());
    return brokerCfg;
  }

  private static StaticConfiguration staticConfiguration(final BrokerCfg brokerCfg) {
    return StaticConfigurationGenerator.getStaticConfiguration(
        brokerCfg,
        Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, brokerCfg),
        MemberId.from("zoneA", 0));
  }

  @Test
  void shouldGenerateZoneAwareDistributionAcrossMultiplePhysicalTenants() {
    // given — 2 zones: us-east (2 brokers, 2 replicas), us-west (1 broker, 1 replica)
    // and 2 physical tenants with a different number of partitions each
    final var zoneAwareCfg =
        new ZoneAwareCfg(
            List.of(new ZoneCfg("us-east", 4, 2, 1000), new ZoneCfg("us-west", 2, 1, 500)));

    final var partitioningCfg = new PartitioningCfg();
    partitioningCfg.setScheme(Scheme.ZONE_AWARE);
    partitioningCfg.setZoneAware(zoneAwareCfg);

    final var clusterCfg = new ClusterCfg();
    clusterCfg.setClusterSize(3);
    clusterCfg.setPartitionsCount(2);
    clusterCfg.setReplicationFactor(3);

    final var brokerCfg = new BrokerCfg();
    brokerCfg.setCluster(clusterCfg);
    brokerCfg.getExperimental().setPartitioning(partitioningCfg);
    brokerCfg.setExporters(Map.of());

    final var tenantBClusterCfg = new ClusterCfg();
    tenantBClusterCfg.setClusterSize(3);
    tenantBClusterCfg.setPartitionsCount(3);
    tenantBClusterCfg.setReplicationFactor(3);
    final var tenantBBrokerCfg = new BrokerCfg();
    tenantBBrokerCfg.setCluster(tenantBClusterCfg);
    tenantBBrokerCfg.getExperimental().setPartitioning(partitioningCfg);
    tenantBBrokerCfg.setExporters(Map.of());

    final var physicalTenantConfigs = Map.of("tenantA", brokerCfg, "tenantB", tenantBBrokerCfg);

    // when
    final var staticConfiguration =
        StaticConfigurationGenerator.getStaticConfiguration(
            brokerCfg, physicalTenantConfigs, MemberId.from("us-east", 0));

    // then -- partition ids are generated per tenant, starting from 1 for each tenant
    assertThat(staticConfiguration.partitionIds())
        .containsExactlyInAnyOrder(
            new PartitionId("tenantA", 1),
            new PartitionId("tenantA", 2),
            new PartitionId("tenantB", 1),
            new PartitionId("tenantB", 2),
            new PartitionId("tenantB", 3));

    final var partitionDistribution = staticConfiguration.generatePartitionDistribution();

    // then — 5 partitions in total (2 for tenantA, 3 for tenantB), each with 3 members (RF=3)
    assertThat(partitionDistribution).hasSize(5);
    assertThat(partitionDistribution.stream().map(PartitionMetadata::id))
        .containsExactlyInAnyOrder(
            new PartitionId("tenantA", 1),
            new PartitionId("tenantA", 2),
            new PartitionId("tenantB", 1),
            new PartitionId("tenantB", 2),
            new PartitionId("tenantB", 3));
    partitionDistribution.forEach(p -> assertThat(p.members()).hasSize(3));

    // All members use zone_nodeId format
    partitionDistribution.forEach(
        p -> p.members().forEach(m -> assertThat(m.zone()).isNotNull().isIn("us-east", "us-west")));

    // Primary should be from the highest-priority zone (us-east) for every tenant's partitions
    partitionDistribution.forEach(
        p -> assertThat(p.getPrimary().orElseThrow().isInZone("us-east")).isTrue());
  }
}

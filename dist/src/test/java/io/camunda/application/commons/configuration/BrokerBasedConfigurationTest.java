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
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.system.configuration.ThreadsCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.impl.serializer.ProtoBufSerializer;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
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
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.mock.env.MockEnvironment;

final class BrokerBasedConfigurationTest {

  @TempDir private Path tempDir;

  @ParameterizedTest(name = "{0}")
  @MethodSource("brokerIdConfigurations")
  void shouldCustomizeMeterRegistryWithBrokerId(
      final String configurationName, final boolean zoned, final String expectedBrokerId) {
    // given
    final var properties = new BrokerBasedProperties();
    if (zoned) {
      properties.getCluster().setZone("zone-a");
      properties.getExperimental().getPartitioning().setScheme(Scheme.ZONE_AWARE);
      properties
          .getExperimental()
          .getPartitioning()
          .setZoneAware(new ZoneAwareCfg(List.of(new ZoneCfg("zone-a", 3, 3, 1))));
    }
    final var meterRegistry = new SimpleMeterRegistry();
    final var configuration =
        new BrokerBasedConfiguration(
            new WorkingDirectoryConfiguration.WorkingDirectory(tempDir, false),
            NodeIdProvider.staticProvider(0),
            properties,
            new LifecycleProperties(),
            PhysicalTenantResolver.of(new MockEnvironment(), new Camunda()));

    try {
      // when
      configuration.brokerIdMeterRegistryCustomizer().customize(meterRegistry);
      Counter.builder("broker.test").register(meterRegistry);

      // then
      assertThat(meterRegistry.get("broker.test").counter().getId().getTag("broker-id"))
          .isEqualTo(expectedBrokerId);
    } finally {
      meterRegistry.close();
    }
  }

  @Test
  void shouldSizeActorPoolsFromTheResolvedDataDirectory() throws IOException {
    // given an assignment persisted in a node-specific directory, not the configured base
    final var properties = brokerProperties();
    final var configuration = brokerConfiguration(properties);
    final var nodeDirectory = dataDirectoryOf(properties).resolve("node-0");
    persistAssignedPartitions(
        nodeDirectory, properties.getCluster().getMemberId(), Map.of("tenant-a", 3, "tenant-b", 2));

    // when
    final var sizing =
        configuration.actorPoolSizing(new ResolvedDataDirectory(nodeDirectory.toString()));
    final var schedulerConfiguration = configuration.schedulerConfiguration(sizing);

    // then shared sizing uses all local partitions, while tenant sizing uses only its own
    assertThat(schedulerConfiguration.cpuThreads()).isEqualTo(5);
    assertThat(schedulerConfiguration.ioThreads()).isEqualTo(5);
    assertThat(sizing.tenantDefaultCount("tenant-a")).isEqualTo(3);
    assertThat(sizing.tenantDefaultCount("tenant-b")).isEqualTo(2);
  }

  @Test
  void shouldKeepTheSharedSchedulerAtTheMinimumWhenTheTenantPoolsAreEnabled() throws IOException {
    // given the same broker assignment with dedicated tenant pools
    final var properties = brokerProperties();
    properties.getThreads().setPhysicalTenantActorPoolEnabled(true);
    final var configuration = brokerConfiguration(properties);
    persistAssignedPartitions(
        dataDirectoryOf(properties),
        properties.getCluster().getMemberId(),
        Map.of("tenant-a", 3, "tenant-b", 2));

    // when
    final var sizing =
        configuration.actorPoolSizing(
            new ResolvedDataDirectory(dataDirectoryOf(properties).toString()));
    final var schedulerConfiguration = configuration.schedulerConfiguration(sizing);

    // then the partition actors run on the pools of their tenants, so the partitions of the broker
    // say nothing about the shared pool
    assertThat(schedulerConfiguration.cpuThreads()).isEqualTo(ThreadsCfg.MIN_SHARED_THREAD_COUNT);
    assertThat(schedulerConfiguration.ioThreads()).isEqualTo(ThreadsCfg.MIN_SHARED_THREAD_COUNT);
  }

  private static Stream<Arguments> brokerIdConfigurations() {
    return Stream.of(Arguments.of("unzoned", false, "0"), Arguments.of("zoned", true, "zone-a_0"));
  }

  private BrokerBasedProperties brokerProperties() {
    final var properties = new BrokerBasedProperties();
    final var cluster = properties.getCluster();
    cluster.setNodeId(0);
    // a distribution that would give this broker a single partition, so that a shared pool sized
    // from it is distinguishable from one sized from the persisted assignment
    cluster.setPartitionsCount(1);
    cluster.setReplicationFactor(1);
    cluster.setClusterSize(1);
    return properties;
  }

  private BrokerBasedConfiguration brokerConfiguration(final BrokerBasedProperties properties) {
    return new BrokerBasedConfiguration(
        new WorkingDirectoryConfiguration.WorkingDirectory(tempDir, false),
        NodeIdProvider.staticProvider(0),
        properties,
        new LifecycleProperties(),
        PhysicalTenantResolver.of(new MockEnvironment(), new Camunda()));
  }

  private static Path dataDirectoryOf(final BrokerBasedProperties properties) {
    return Path.of(properties.getData().getDirectory());
  }

  /**
   * Persists a cluster configuration in which the member holds the given number of partition
   * replicas of each physical tenant, as a broker that was already started once would.
   */
  private static void persistAssignedPartitions(
      final Path dataDirectory,
      final MemberId memberId,
      final Map<String, Integer> replicasPerTenant)
      throws IOException {
    Files.createDirectories(dataDirectory);
    final var partitionConfig = DynamicPartitionConfig.init();
    var nextPartitionId = 1;
    var configuration = CurrentClusterConfiguration.init();
    for (final var entry : replicasPerTenant.entrySet()) {
      final var tenantId = entry.getKey();
      final var partitions = new HashMap<Integer, PartitionState>();
      for (int i = 0; i < entry.getValue(); i++) {
        partitions.put(nextPartitionId++, PartitionState.active(1, partitionConfig));
      }
      configuration =
          configuration
              .initPartitionGroup(tenantId)
              .updatePartitionGroupConfig(
                  tenantId,
                  group -> group.addMember(memberId, BrokerPartitionState.initialize(partitions)));
    }
    PersistedCurrentClusterConfiguration.ofFile(
            dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
            new ProtoBufSerializer())
        .update(configuration);
  }
}

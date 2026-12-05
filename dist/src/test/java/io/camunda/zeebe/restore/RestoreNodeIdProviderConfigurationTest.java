/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.restore.PhysicalTenantRestoreConfigurations.PhysicalTenantBrokerConfigurations;
import io.camunda.zeebe.restore.RestoreApp.PostRestoreActionContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RestoreNodeIdProviderConfigurationTest {
  private static final Map<String, Integer> RESTORED_PARTITION_COUNTS =
      Map.of("default", 1, "tenanta", 1);

  @TempDir Path dataDirectory;

  @ParameterizedTest(name = "{0}: recreatedTopology={1}, expectsTopologyFile={2}")
  @CsvSource({
    "us-east_0, true, true",
    "us-west_0, true, false",
    "us-east_1, true, false",
    "0, true, true",
    "1, true, false",
    "us-east_0, false, false"
  })
  void shouldRequireTopologyFileOnlyOnTheCoordinatorWhenRecreated(
      final String member, final boolean recreatedTopology, final boolean expectsTopologyFile)
      throws IOException {
    // given
    final var brokerCfg = brokerConfiguration(MemberId.from(member));
    final var tenants =
        new PhysicalTenantBrokerConfigurations(Map.of("default", brokerCfg, "tenanta", brokerCfg));
    final var validator =
        RestoreNodeIdProviderConfiguration.createPostRestoreValidator(
            brokerCfg,
            tenants,
            tenants.physicalTenantIds(),
            RESTORED_PARTITION_COUNTS,
            recreatedTopology);
    // Every broker replicates partition 1 of both tenants in these layouts.
    for (final var tenant : tenants.physicalTenantIds()) {
      final var partitionDirectory =
          Files.createDirectories(dataDirectory.resolve(tenant).resolve("partitions/1"));
      Files.writeString(partitionDirectory.resolve("segment-1.log"), "data");
    }

    // when / then
    assertThat(validator.verifyRestore()).isEqualTo(!expectsTopologyFile);
    if (expectsTopologyFile) {
      Files.createFile(
          dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME));
      assertThat(validator.verifyRestore()).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldReportZoneQualifiedMemberWhenValidationFails(final boolean skippedRestore) {
    // given
    final var brokerCfg = brokerConfiguration(MemberId.from("us-west", 0));
    final var tenants =
        new PhysicalTenantBrokerConfigurations(Map.of("default", brokerCfg, "tenanta", brokerCfg));
    final var context =
        new PostRestoreActionContext(
            "restore-id",
            0,
            skippedRestore,
            tenants.physicalTenantIds(),
            RESTORED_PARTITION_COUNTS,
            true);

    // when / then
    assertThatThrownBy(
            () ->
                RestoreNodeIdProviderConfiguration.validateAfterRestore(
                    brokerCfg, tenants, context))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith(
            "Expected to find restored data on node us-west_0, but validation failed.");
  }

  private BrokerCfg brokerConfiguration(final MemberId localMember) {
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getData().setDirectory(dataDirectory.toString());
    final var cluster = brokerCfg.getCluster();
    final var clusterSize = localMember.isBare() ? 2 : 3;
    cluster.setClusterSize(clusterSize);
    cluster.setReplicationFactor(clusterSize);
    cluster.setPartitionsCount(1);
    cluster.setNodeId(localMember.nodeIdx());
    cluster.setZone(localMember.zone());
    if (!localMember.isBare()) {
      final var partitioning = brokerCfg.getExperimental().getPartitioning();
      partitioning.setScheme(Scheme.ZONE_AWARE);
      partitioning.setZoneAware(
          new ZoneAwareCfg(
              List.of(new ZoneCfg("us-east", 2, 2, 1000), new ZoneCfg("us-west", 1, 1, 500))));
    }
    return brokerCfg;
  }
}

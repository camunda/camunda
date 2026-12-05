/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.impl.serializer.ProtoBufSerializer;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class AssignedPartitionsReaderTest {
  private static final MemberId MEMBER = MemberId.from("0");

  private final DynamicPartitionConfig partitionConfig = DynamicPartitionConfig.init();

  @TempDir private Path dataDirectory;

  @Test
  void shouldBeEmptyWhenThereIsNoFile() {
    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    assertThat(counts).isEmpty();
  }

  @Test
  void shouldBeEmptyWhenTheConfigurationIsUninitialized() throws IOException {
    // given
    persist(CurrentClusterConfiguration.uninitialized());

    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    assertThat(counts).isEmpty();
  }

  @Test
  void shouldCountThePartitionsOfTheMember() throws IOException {
    // given
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup("tenant-a")
            .updatePartitionGroupConfig(
                "tenant-a",
                group ->
                    group
                        .addMember(
                            MEMBER,
                            BrokerPartitionState.initialize(
                                Map.of(
                                    1,
                                    PartitionState.active(1, partitionConfig),
                                    2,
                                    PartitionState.active(1, partitionConfig),
                                    3,
                                    PartitionState.active(2, partitionConfig))))
                        .addMember(
                            MemberId.from("1"),
                            BrokerPartitionState.initialize(
                                Map.of(1, PartitionState.active(2, partitionConfig))))));

    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    assertThat(counts).containsExactlyInAnyOrderEntriesOf(Map.of("tenant-a", 3));
  }

  @Test
  void shouldCountZeroWhenTheMemberHasNoPartitions() throws IOException {
    // given
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup("tenant-a")
            .updatePartitionGroupConfig("tenant-a", group -> withMember(group, Map.of())));

    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    // a member known to the cluster with zero partitions is not the same as unknown
    assertThat(counts).containsExactlyInAnyOrderEntriesOf(Map.of("tenant-a", 0));
  }

  @Test
  void shouldBeEmptyWhenTheMemberIsNotInTheConfiguration() throws IOException {
    // given
    persist(
        CurrentClusterConfiguration.init()
            .initPartitionGroup("tenant-a")
            .updatePartitionGroupConfig(
                "tenant-a",
                group ->
                    group.addMember(
                        MemberId.from("1"),
                        BrokerPartitionState.initialize(
                            Map.of(1, PartitionState.active(1, partitionConfig))))));

    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    assertThat(counts).isEmpty();
  }

  @Test
  void shouldBeEmptyWhenTheFileIsCorrupt() throws IOException {
    // given
    Files.write(
        dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
        new byte[] {2, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10});

    // when
    final var counts = AssignedPartitionsReader.readPartitionCounts(dataDirectory, MEMBER);

    // then
    assertThat(counts).isEmpty();
  }

  private static PartitionGroupConfiguration withMember(
      final PartitionGroupConfiguration group, final Map<Integer, PartitionState> partitions) {
    return group.addMember(MEMBER, BrokerPartitionState.initialize(partitions));
  }

  private void persist(final CurrentClusterConfiguration configuration) throws IOException {
    PersistedCurrentClusterConfiguration.ofFile(
            dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
            new ProtoBufSerializer())
        .update(configuration);
  }
}

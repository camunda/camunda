/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.partition;

import static io.atomix.raft.partition.RaftPartition.PARTITION_NAME_FORMAT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.protocol.LeadershipTransferResultResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class RaftServerReceiverSubjectsTest {

  private static final String PARTITION_GROUP = "group";
  private static final String DEFAULT_GROUP = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
  private static final String LEGACY_GROUP = "raft-partition";
  private static final MemberId MEMBER_ID = new MemberId("0");
  private static final PartitionId PARTITION_ID = new PartitionId(PARTITION_GROUP, 1);

  @Mock private ClusterMembershipService clusterMembershipService;
  @AutoClose private MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @Mock private ClusterCommunicationService clusterCommunicationService;
  @Mock private ReceivableSnapshotStore receivableSnapshotStore;

  private RaftPartitionServer createRaftPartitionServer(
      final String group, final RaftPartitionConfig raftPartitionConfig, final Path tempDir) {
    final var metadata =
        new PartitionMetadata(
            new PartitionId(group, PARTITION_ID.number()), Set.of(), Map.of(), 1, MEMBER_ID);
    final var raftPartition =
        new RaftPartition(metadata, raftPartitionConfig, tempDir.toFile(), meterRegistry);
    final var server =
        new RaftPartitionServer(
            raftPartition,
            raftPartitionConfig,
            MEMBER_ID,
            clusterMembershipService,
            clusterCommunicationService,
            receivableSnapshotStore,
            metadata,
            meterRegistry);
    // the handlers are registered by the start, once the server owns its directory
    server.startWithoutConfiguration().orTimeout(30, TimeUnit.SECONDS).join();
    return server;
  }

  @ParameterizedTest
  @MethodSource("provideScenarios")
  void shouldRegisterSubjects(
      final String group,
      final boolean receiveOnLegacySubject,
      final Map<String, Integer> expectedHandlersByGroup,
      @TempDir final Path tempDir) {
    // given
    final var config = createConfig(receiveOnLegacySubject);

    // when
    final var server = createRaftPartitionServer(group, config, tempDir);

    // then
    try {
      expectedHandlersByGroup.forEach(this::assertSubjectsRegistered);
    } finally {
      server.stop().join();
    }
  }

  @ParameterizedTest
  @MethodSource("provideScenarios")
  void shouldUnregisterEverySubjectRegisteredAtStart(
      final String group,
      final boolean receiveOnLegacySubject,
      final Map<String, Integer> ignored,
      @TempDir final Path tempDir) {
    // given
    final var config = createConfig(receiveOnLegacySubject);
    final var server = createRaftPartitionServer(group, config, tempDir);

    // when
    server.stop().join();

    // then
    final var registered = ArgumentCaptor.forClass(String.class);
    final var unregistered = ArgumentCaptor.forClass(String.class);
    verify(clusterCommunicationService, atLeastOnce())
        .replyTo(registered.capture(), any(), any(), any());
    verify(clusterCommunicationService, atLeastOnce()).unsubscribe(unregistered.capture());
    assertThat(unregistered.getAllValues())
        .containsExactlyInAnyOrderElementsOf(registered.getAllValues());
  }

  @Test
  void shouldLetTheCoordinatorSubscribeAndUnsubscribeToTransferResults(
      @TempDir final Path tempDir) {
    // given the coordinator owns the result subscription separately from the server handlers
    final var server = createRaftPartitionServer(PARTITION_GROUP, createConfig(false), tempDir);
    try {
      final var protocol = server.getServer().getContext().getProtocol();
      final var subject =
          PARTITION_NAME_FORMAT.formatted(PARTITION_GROUP, 1) + "-leadership-transfer-result";

      // when
      protocol.registerLeadershipTransferResultHandler(
          request ->
              CompletableFuture.completedFuture(
                  LeadershipTransferResultResponse.builder().withStatus(Status.OK).build()));
      protocol.unregisterLeadershipTransferResultHandler();

      // then
      verify(clusterCommunicationService).replyTo(eq(subject), any(), any(), any());
      verify(clusterCommunicationService).unsubscribe(subject);
    } finally {
      server.stop().join();
    }
  }

  void assertSubjectsRegistered(final String prefix, final int expected) {
    final var subjectPrefix =
        PARTITION_NAME_FORMAT.formatted(prefix, PARTITION_ID.number()) + "-%s";
    final var expectedNumberOfInvocations = expected > 0 ? times(expected) : never();

    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("append")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("append-versioned")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("configure")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("force-configure")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("install")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("join")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("leave")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("poll")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("reconfigure")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("vote")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("transfer")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("timeout-now")), any(), any(), any());
    verify(clusterCommunicationService, expectedNumberOfInvocations)
        .replyTo(eq(subjectPrefix.formatted("leadership-transfer-initiate")), any(), any(), any());
  }

  static Stream<Arguments> provideScenarios() {
    return Stream.of(
        // the default group receives on both the legacy and the default subject
        Arguments.of(DEFAULT_GROUP, true, Map.of(LEGACY_GROUP, 1, DEFAULT_GROUP, 1)),
        // with legacy receive disabled, the default group receives only on its own subject
        Arguments.of(DEFAULT_GROUP, false, Map.of(LEGACY_GROUP, 0, DEFAULT_GROUP, 1)),
        // a non-default group never receives on the legacy subject, regardless of the flag
        Arguments.of(PARTITION_GROUP, true, Map.of(LEGACY_GROUP, 0, PARTITION_GROUP, 1)));
  }

  static RaftPartitionConfig createConfig(final boolean receiveOnLegacySubject) {
    final var raftPartitionConfig = new RaftPartitionConfig();
    raftPartitionConfig.setStorageConfig(new RaftStorageConfig());
    raftPartitionConfig.setReceiveOnLegacySubject(receiveOnLegacySubject);
    return raftPartitionConfig;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldCloseService;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldDoNothing;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldInstallService;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.stream.impl.StreamProcessorBuilder;
import io.camunda.zeebe.util.health.HealthIssue;
import io.camunda.zeebe.util.health.HealthMonitor;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

class StreamProcessorTransitionStepTest {

  private static final TestConcurrencyControl TEST_CONCURRENCY_CONTROL =
      new TestConcurrencyControl();
  private static final VersionInfo RECORD_VERSION = new VersionInfo(8, 11, 0);

  TestPartitionTransitionContext transitionContext = new TestPartitionTransitionContext();
  final StreamProcessorBuilder streamProcessorBuilder = spy(StreamProcessorBuilder.class);
  final StreamProcessor streamProcessor = mock(StreamProcessor.class);
  final StreamProcessor streamProcessorFromPrevRole = mock(StreamProcessor.class);

  private final ClusterMembershipService membershipService = mock(ClusterMembershipService.class);
  private StreamProcessorTransitionStep step;

  @BeforeEach
  void setup() {
    transitionContext.setLogStream(mock(LogStream.class));
    transitionContext.setComponentHealthMonitor(mock(HealthMonitor.class));
    transitionContext.setConcurrencyControl(TEST_CONCURRENCY_CONTROL);
    final var localMember = mock(Member.class);
    when(localMember.id()).thenReturn(MemberId.from("0"));
    when(membershipService.getLocalMember()).thenReturn(localMember);
    transitionContext.setMembershipService(membershipService);

    doReturn(streamProcessor).when(streamProcessorBuilder).build();

    when(streamProcessor.openAsync(anyBoolean())).thenReturn(TestActorFuture.completedFuture(null));
    when(streamProcessor.closeAsync()).thenReturn(TestActorFuture.completedFuture(null));
    when(streamProcessorFromPrevRole.closeAsync())
        .thenReturn(TestActorFuture.completedFuture(null));

    step = new StreamProcessorTransitionStep((ctx, role) -> streamProcessor);
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldCloseService.class)
  void shouldCloseExistingStreamProcessor(final Role currentRole, final Role targetRole) {
    // given
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setStreamProcessor(streamProcessorFromPrevRole);
    }

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();

    // then
    assertThat(transitionContext.getStreamProcessor()).isNull();
    verify(streamProcessorFromPrevRole).closeAsync();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldInstallService.class)
  void shouldReInstallStreamProcessor(final Role currentRole, final Role targetRole) {
    // given
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setStreamProcessor(streamProcessorFromPrevRole);
    }

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getStreamProcessor())
        .isNotNull()
        .isNotEqualTo(streamProcessorFromPrevRole);
    verify(streamProcessor).openAsync(anyBoolean());
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldDoNothing.class)
  void shouldNotCloseExistingStreamProcessor(final Role currentRole, final Role targetRole) {
    // given
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setStreamProcessor(streamProcessorFromPrevRole);
    }
    final var existingStreamProcessor = transitionContext.getStreamProcessor();

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();

    // then
    assertThat(transitionContext.getStreamProcessor()).isEqualTo(existingStreamProcessor);
    verify(streamProcessorFromPrevRole, never()).closeAsync();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldDoNothing.class)
  void shouldNotReInstallStreamProcessor(final Role currentRole, final Role targetRole) {
    // given
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setStreamProcessor(streamProcessorFromPrevRole);
    }
    final var existingStreamProcessor = transitionContext.getStreamProcessor();
    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getStreamProcessor()).isEqualTo(existingStreamProcessor);
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"FOLLOWER", "LEADER", "CANDIDATE"})
  void shouldCloseStreamProcessorWhenTransitioningToInactive(final Role currentRole) {
    // given
    transitionContext.setCurrentRole(currentRole);
    transitionContext.setStreamProcessor(streamProcessorFromPrevRole);

    // when
    transitionTo(Role.INACTIVE);

    // then
    assertThat(transitionContext.getStreamProcessor()).isNull();
    verify(streamProcessorFromPrevRole).closeAsync();
  }

  @Test
  void shouldPassMaxMessageSizeToEngineAsMaxResponseMessageSize() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getNetwork().setMaxMessageSize(DataSize.ofMegabytes(7));

    // when
    final var engineCfg = StreamProcessorTransitionStep.createEngineConfiguration(brokerCfg);

    // then
    assertThat(engineCfg.getMaxResponseMessageSize()).isEqualTo(7 * 1024 * 1024);
  }

  @ParameterizedTest(name = "versionCheckRestrictionEnabled={0}")
  @ValueSource(booleans = {true, false})
  void shouldPassTheVersionCheckFlagToTheEngine(final boolean versionCheckRestrictionEnabled) {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().setVersionCheckRestrictionEnabled(versionCheckRestrictionEnabled);

    // when
    final var engineCfg = StreamProcessorTransitionStep.createEngineConfiguration(brokerCfg);

    // then
    assertThat(engineCfg.isVersionCheckRestrictionEnabled())
        .isEqualTo(versionCheckRestrictionEnabled);
  }

  @Test
  void shouldDisallowCampaigningThenStepDownWhenStillLeaderInTheStreamProcessorsTerm() {
    // given
    final var raftPartition = raftPartitionWithReplicas();
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnRecordFromNewerVersion()
        .accept(RECORD_VERSION);

    // then
    final var inOrder = inOrder(raftPartition);
    inOrder.verify(raftPartition).disallowCampaigning();
    inOrder.verify(raftPartition).stepDown();
  }

  @Test
  void shouldOnlyDisallowCampaigningWhenTermHasMovedOn() {
    // given
    final var raftPartition = raftPartitionWithReplicas();
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(6L);
    transitionContext.setRaftPartition(raftPartition);

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnRecordFromNewerVersion()
        .accept(RECORD_VERSION);

    // then
    verify(raftPartition).disallowCampaigning();
    verify(raftPartition, never()).stepDown();
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"LEADER"},
      mode = EnumSource.Mode.EXCLUDE)
  void shouldOnlyDisallowCampaigningWhenNoLongerLeader(final Role role) {
    // given
    final var raftPartition = raftPartitionWithReplicas();
    when(raftPartition.getRole()).thenReturn(role);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnRecordFromNewerVersion()
        .accept(RECORD_VERSION);

    // then
    verify(raftPartition).disallowCampaigning();
    verify(raftPartition, never()).stepDown();
  }

  @Test
  void shouldHandLeadershipOverToReplicaRunningTheRecordsVersion() {
    // given
    final var raftPartition = raftPartitionWithReplicas(MemberId.from("0"), MemberId.from("1"));
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);
    registerReplica(MemberId.from("1"), "8.11.0");

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnRecordFromNewerVersion()
        .accept(RECORD_VERSION);

    // then
    final var inOrder = inOrder(raftPartition);
    inOrder.verify(raftPartition).disallowCampaigning();
    inOrder.verify(raftPartition).handOffLeadershipTo(MemberId.from("1"));
    verify(raftPartition, never()).stepDown();
  }

  @Test
  void shouldStepDownWhenNoReplicaRunsTheRecordsVersion() {
    // given
    final var raftPartition = raftPartitionWithReplicas(MemberId.from("0"), MemberId.from("1"));
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);
    registerReplica(MemberId.from("1"), "8.10.13");

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnRecordFromNewerVersion()
        .accept(RECORD_VERSION);

    // then
    verify(raftPartition).stepDown();
    verify(raftPartition, never()).handOffLeadershipTo(any());
  }

  @Test
  void shouldHandLeadershipOverToAReplicaNewerThanThisBinaryAndAtLeastTheCommittedVersion() {
    // given
    final var raftPartition =
        raftPartitionWithReplicas(MemberId.from("0"), MemberId.from("1"), MemberId.from("2"));
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);
    registerReplica(MemberId.from("1"), "8.11.1");
    registerReplica(MemberId.from("2"), "8.12.0");

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnIncompatibleState()
        .accept(new IncompatibleStateException("incompatible state", new VersionInfo(8, 12, 0)));

    // then
    final var inOrder = inOrder(raftPartition);
    inOrder.verify(raftPartition).disallowCampaigning();
    inOrder.verify(raftPartition).handOffLeadershipTo(MemberId.from("2"));
    verify(raftPartition, times(1)).handOffLeadershipTo(any());
    verify(raftPartition, never()).stepDown();
  }

  @ParameterizedTest(name = "minimum version {1}, replica runs {0}")
  @CsvSource({
    // the binary version is unknown, so there is no minimum even for a known committed version
    "9.0.0, ",
    // only a capability is unknown, so the minimum is this binary's next patch
    "8.11.0, 8.11.1"
  })
  void shouldStepDownWithoutHandOffWhenNoSafeTargetExists(
      final String replicaVersion, final String minimumVersion) {
    // given
    final var raftPartition = raftPartitionWithReplicas(MemberId.from("0"), MemberId.from("1"));
    when(raftPartition.getRole()).thenReturn(Role.LEADER);
    when(raftPartition.term()).thenReturn(5L);
    transitionContext.setRaftPartition(raftPartition);
    registerReplica(MemberId.from("1"), replicaVersion);

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnIncompatibleState()
        .accept(
            new IncompatibleStateException(
                "incompatible state",
                minimumVersion == null ? null : VersionInfo.parse(minimumVersion)));

    // then
    final var inOrder = inOrder(raftPartition);
    inOrder.verify(raftPartition).disallowCampaigning();
    inOrder.verify(raftPartition).stepDown();
    verify(raftPartition, never()).handOffLeadershipTo(any());
  }

  @ParameterizedTest(name = "{0} in term {1}")
  @CsvSource({"FOLLOWER, 5", "LEADER, 6"})
  void shouldOnlyDisallowCampaigningOutsideTheFailingLeadershipTerm(
      final Role role, final long term) {
    // given
    final var raftPartition = raftPartitionWithReplicas(MemberId.from("0"), MemberId.from("1"));
    when(raftPartition.getRole()).thenReturn(role);
    when(raftPartition.term()).thenReturn(term);
    transitionContext.setRaftPartition(raftPartition);
    registerReplica(MemberId.from("1"), "8.12.0");

    // when
    StreamProcessorTransitionStep.newProcessorBuilder(transitionContext, 5L)
        .getProcessingContext()
        .getOnIncompatibleState()
        .accept(new IncompatibleStateException("incompatible state", new VersionInfo(8, 12, 0)));

    // then
    verify(raftPartition).disallowCampaigning();
    verify(raftPartition, never()).handOffLeadershipTo(any());
    verify(raftPartition, never()).stepDown();
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"LEADER", "FOLLOWER"})
  void shouldInstallAStreamProcessorThatOpenedButAlreadyFailed(final Role role) {
    // given
    final var failedStreamProcessor = mock(StreamProcessor.class);
    final var unhealthyReport =
        new HealthReport(
            "StreamProcessor-1",
            HealthStatus.UNHEALTHY,
            HealthIssue.of("incompatible state", Instant.now()),
            Map.of());
    when(failedStreamProcessor.openAsync(anyBoolean()))
        .thenReturn(TestActorFuture.completedFuture(null));
    when(failedStreamProcessor.isFailed()).thenReturn(true);
    when(failedStreamProcessor.getHealthReport()).thenReturn(unhealthyReport);
    final var healthMonitor = mock(HealthMonitor.class);
    transitionContext.setComponentHealthMonitor(healthMonitor);
    final var stepWithFailedProcessor =
        new StreamProcessorTransitionStep((ctx, targetRole) -> failedStreamProcessor);

    // when
    stepWithFailedProcessor.prepareTransition(transitionContext, 1, role).join();
    stepWithFailedProcessor.transitionTo(transitionContext, 1, role).join();

    // then
    assertThat(transitionContext.getStreamProcessor()).isSameAs(failedStreamProcessor);
    verify(healthMonitor).registerComponent(failedStreamProcessor);
  }

  private RaftPartition raftPartitionWithReplicas(final MemberId... replicas) {
    final var raftPartition = mock(RaftPartition.class);
    when(raftPartition.id())
        .thenReturn(new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1));
    when(raftPartition.members()).thenReturn(List.of(replicas));
    return raftPartition;
  }

  private void registerReplica(final MemberId id, final String version) {
    final var brokerInfo = new BrokerInfo(Integer.parseInt(id.id()), null, "localhost:26501");
    brokerInfo.setVersion(version);
    brokerInfo.setPartitionGroup(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    final var properties = new Properties();
    brokerInfo.writeIntoProperties(properties);
    final var member = mock(Member.class);
    when(member.isReachable()).thenReturn(true);
    when(member.properties()).thenReturn(properties);
    when(membershipService.getMember(id)).thenReturn(member);
  }

  private void transitionTo(final Role role) {
    step.prepareTransition(transitionContext, 1, role).join();
    step.transitionTo(transitionContext, 1, role).join();
    transitionContext.setCurrentRole(role);
  }
}

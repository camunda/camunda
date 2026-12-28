/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.management.BackupService;
import io.camunda.zeebe.backup.management.NoopBackupManager;
import io.camunda.zeebe.backup.processing.CheckpointRecordsProcessor;
import io.camunda.zeebe.broker.backup.upload.LogUploadService;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ClusterCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldCloseService;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldDoNothing;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldInstallService;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.dynamic.config.state.BrokerState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.util.Either;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BackupServiceTransitionStepTest {

  private static final TestConcurrencyControl TEST_CONCURRENCY_CONTROL =
      new TestConcurrencyControl();
  TestPartitionTransitionContext transitionContext = new TestPartitionTransitionContext();

  @Mock BackupManager backupManagerPreviousRole;
  @Mock CheckpointRecordsProcessor recordsProcessorPreviousRole;
  @Mock ActorSchedulingService actorSchedulingService;
  @Mock LogStream logStream;
  @Mock BackupStore backupStore;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  BrokerCfg brokerCfg;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  ZeebeDb zeebeDb;

  @Mock ClusterCfg clusterCfg;

  @Mock RaftPartition raftPartition;
  BackupServiceTransitionStep step;
  final Map<MemberId, String> observedVersions = new ConcurrentHashMap<>();

  @BeforeEach
  void setup() {
    transitionContext.setConcurrencyControl(TEST_CONCURRENCY_CONTROL);
    transitionContext.setActorSchedulingService(actorSchedulingService);
    transitionContext.setBackupStore(backupStore);
    transitionContext.setBrokerCfg(brokerCfg);
    transitionContext.setRaftPartition(raftPartition);
    transitionContext.setLogStream(logStream);
    transitionContext.setZeebeDb(zeebeDb);

    lenient().when(brokerCfg.getCluster().getPartitionsCount()).thenReturn(3);
    // continuous log uploads are off unless a test enables them
    lenient().when(brokerCfg.getData().getBackup().getLogUploadInterval()).thenReturn(null);
    lenient()
        .when(raftPartition.members())
        .thenReturn(Set.of(MemberId.from("1"), MemberId.from("2")));
    lenient().when(raftPartition.dataDirectory()).thenReturn(Path.of("/tmp/zeebe").toFile());

    lenient()
        .when(actorSchedulingService.submitActor(any(), any()))
        .thenReturn(TEST_CONCURRENCY_CONTROL.completedFuture(null));

    lenient()
        .when(backupManagerPreviousRole.closeAsync())
        .thenReturn(TEST_CONCURRENCY_CONTROL.completedFuture(null));

    lenient()
        .when(logStream.newLogStreamWriter())
        .thenReturn(((context, appendEntries, sourcePosition) -> Either.left(WriteFailure.CLOSED)));

    step = new BackupServiceTransitionStep();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldCloseService.class)
  void shouldCloseExistingService(final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();

    // then
    assertThat(transitionContext.getBackupManager()).isNull();
    verify(backupManagerPreviousRole).closeAsync();
    assertThat(transitionContext.getCheckpointProcessor()).isNull();
  }

  @Test
  void shouldPropagateFailureWhenClosingExistingServiceFails() {
    // given
    setUpCurrentRole(Role.LEADER);
    final var failure = new RuntimeException("close failed");
    when(backupManagerPreviousRole.closeAsync())
        .thenReturn(CompletableActorFuture.completedExceptionally(failure));

    // when / then
    final var prepareFuture = step.prepareTransition(transitionContext, 1, Role.FOLLOWER);
    assertThatThrownBy(prepareFuture::join).hasCause(failure);
    assertThat(transitionContext.getBackupManager()).isSameAs(backupManagerPreviousRole);
    assertThat(transitionContext.getCheckpointProcessor()).isSameAs(recordsProcessorPreviousRole);
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldInstallService.class)
  void shouldReInstallService(final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getBackupManager())
        .isNotNull()
        .isNotEqualTo(backupManagerPreviousRole);
    assertThat(transitionContext.getCheckpointProcessor())
        .isNotNull()
        .isNotEqualTo(recordsProcessorPreviousRole);
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldDoNothing.class)
  void shouldNotReInstallService(final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);
    final var existingBackupManager = transitionContext.getBackupManager();
    final var existingRecordsProcessor = transitionContext.getCheckpointProcessor();

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getBackupManager()).isEqualTo(existingBackupManager);
    assertThat(transitionContext.getCheckpointProcessor()).isEqualTo(existingRecordsProcessor);
  }

  @Test
  void shouldInstallNoopBackupManagerWhenFollower() {
    // given
    setUpCurrentRole(Role.LEADER);

    // when
    transitionTo(Role.FOLLOWER);

    // then
    assertThat(transitionContext.getBackupManager()).isInstanceOf(NoopBackupManager.class);
    assertThat(transitionContext.getCheckpointProcessor())
        .isNotNull()
        .isNotEqualTo(recordsProcessorPreviousRole);
  }

  @Test
  void shouldInstallNoopBackupManagerWhenNoBackupStore() {
    // given
    setUpCurrentRole(Role.FOLLOWER);
    transitionContext.setBackupStore(null);

    // when
    transitionTo(Role.LEADER);

    // then
    assertThat(transitionContext.getBackupManager()).isInstanceOf(NoopBackupManager.class);
    assertThat(transitionContext.getCheckpointProcessor())
        .isNotNull()
        .isNotEqualTo(recordsProcessorPreviousRole);
  }

  @Test
  void shouldKeepStreamingGateClosedWhileTopologyIsUnknown() {
    // given - no broker client topology is available yet
    transitionContext.setBrokerClient(null);

    // when / then
    assertThat(clusterSupportsStreamingBackups()).isFalse();
  }

  @Test
  void shouldKeepStreamingGateClosedUntilEveryConfiguredReplicaReportsSupportedVersion() {
    // given - replicas 1 and 2 are configured; replica 2 was never seen live in the topology
    final var topology = givenTopology();
    final var replica1 = BrokerMemberId.from(MemberId.from("1"));
    final var replica2 = BrokerMemberId.from(MemberId.from("2"));
    when(topology.getBrokerVersion(replica1)).thenReturn("8.11.0-alpha3");
    when(topology.getBrokerVersion(replica2)).thenReturn(null);

    // when / then
    assertThat(clusterSupportsStreamingBackups()).isFalse();

    // when - replica 2 comes back on a version without the new confirmation semantics
    when(topology.getBrokerVersion(replica2)).thenReturn("8.11.0-alpha2");
    assertThat(clusterSupportsStreamingBackups()).isFalse();

    // when - every configured replica supports streaming backups
    when(topology.getBrokerVersion(replica2)).thenReturn("8.11.0");
    assertThat(clusterSupportsStreamingBackups()).isTrue();
  }

  @Test
  void shouldKeepStreamingGateClosedUntilEveryConfiguredBrokerReportsSupportedVersion() {
    // given - the partition's only replica is upgraded, but broker 2 of the cluster is not
    when(raftPartition.members()).thenReturn(Set.of(MemberId.from("1")));
    final var topology = givenTopology();
    final var broker1 = BrokerMemberId.from(MemberId.from("1"));
    final var broker2 = BrokerMemberId.from(MemberId.from("2"));
    when(topology.getBrokerVersion(broker1)).thenReturn("8.11.0-alpha3");
    when(topology.getBrokerVersion(broker2)).thenReturn("8.10.0");

    // when / then
    assertThat(clusterSupportsStreamingBackups()).isFalse();

    // when - broker 2 goes offline, last seen on an unsupported version
    when(topology.getBrokerVersion(broker2)).thenReturn(null);
    assertThat(clusterSupportsStreamingBackups()).isFalse();

    // when - broker 2 is upgraded as well
    when(topology.getBrokerVersion(broker2)).thenReturn("8.11.0-alpha3");
    assertThat(clusterSupportsStreamingBackups()).isTrue();
  }

  @Test
  void shouldKeepStreamingGateOpenWhileAnUpgradedBrokerIsOffline() {
    // given - every configured broker was seen live on a supported version
    final var topology = givenTopology();
    final var broker2 = BrokerMemberId.from(MemberId.from("2"));
    when(topology.getBrokerVersion(BrokerMemberId.from(MemberId.from("1")))).thenReturn("8.11.0");
    when(topology.getBrokerVersion(broker2)).thenReturn("8.11.0");
    assertThat(clusterSupportsStreamingBackups()).isTrue();

    // when - broker 2 goes offline
    when(topology.getBrokerVersion(broker2)).thenReturn(null);

    // then - its verified upgrade still holds
    assertThat(clusterSupportsStreamingBackups()).isTrue();

    // when - broker 2 comes back on an unsupported version
    when(topology.getBrokerVersion(broker2)).thenReturn("8.10.0");

    // then
    assertThat(clusterSupportsStreamingBackups()).isFalse();
  }

  @Test
  void shouldForgetVersionOfBrokerThatLeftTheCluster() {
    // given - broker 2, which replicates no partition of this leader, was seen live on a supported
    // version
    when(raftPartition.members()).thenReturn(Set.of(MemberId.from("1")));
    final var topology = givenTopology();
    final var broker2 = BrokerMemberId.from(MemberId.from("2"));
    when(topology.getBrokerVersion(BrokerMemberId.from(MemberId.from("1")))).thenReturn("8.11.0");
    when(topology.getBrokerVersion(broker2)).thenReturn("8.11.0");
    assertThat(clusterSupportsStreamingBackups()).isTrue();

    // when - broker 2 leaves the cluster
    when(topology.getBrokerVersion(broker2)).thenReturn(null);
    givenBroker2State(BrokerState.initializeAsActive().setState(BrokerState.State.LEFT));
    assertThat(clusterSupportsStreamingBackups()).isTrue();

    // when - a broker is added again under the same ID, but has not reported its version yet
    givenBroker2State(BrokerState.uninitialized());

    // then
    assertThat(clusterSupportsStreamingBackups()).isFalse();

    // when - it reports a supported version
    when(topology.getBrokerVersion(broker2)).thenReturn("8.11.0");

    // then
    assertThat(clusterSupportsStreamingBackups()).isTrue();
  }

  @Test
  void shouldAllow811RecordsAfterUpgradeEvenWithoutContinuousLogUploads() {
    final var topology = givenTopology();
    when(topology.getBrokerVersion(BrokerMemberId.from(MemberId.from("1")))).thenReturn("8.11.0");
    final var upgrading = BrokerMemberId.from(MemberId.from("2"));
    when(topology.getBrokerVersion(upgrading)).thenReturn("8.10.0");
    final var gate = BackupServiceTransitionStep.streamingBackupFormatGate(transitionContext);
    assertThat(gate.allReplicasSupport811Records()).isFalse();

    when(topology.getBrokerVersion(upgrading)).thenReturn("8.11.0");
    assertThat(gate.allReplicasSupport811Records()).isTrue();
    assertThat(gate.useNewLayout()).isFalse();
  }

  @Test
  void shouldOpenSharedFormatGateOnlyWhileContinuousLogUploadsRun() {
    // given - every configured replica supports streaming backups
    final var topology = givenTopology();
    when(topology.getBrokerVersion(BrokerMemberId.from(MemberId.from("1")))).thenReturn("8.11.0");
    when(topology.getBrokerVersion(BrokerMemberId.from(MemberId.from("2")))).thenReturn("8.11.0");
    final var gate = BackupServiceTransitionStep.streamingBackupFormatGate(transitionContext);

    // when / then - without a log upload service the checkpoint must not skip its reservation
    assertThat(gate.useNewLayout()).isFalse();

    // A timer-free service alone must not enable the new layout.
    transitionContext.setLogUploadService(mock(LogUploadService.class));
    assertThat(gate.useNewLayout()).isFalse();

    // when
    when(brokerCfg.getData().getBackup().getLogUploadInterval()).thenReturn(Duration.ofSeconds(1));

    // then
    assertThat(gate.useNewLayout()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    "8.10.2, false",
    "8.10.9, false",
    "8.11.0-alpha2, false",
    "8.11.0-alpha2-rc3, false",
    "8.11.0-alpha3-rc1, true",
    "8.11.0-alpha3, true",
    "8.11.0-alpha10, true",
    "8.11.0-alpha10-rc1, true",
    "8.11.0-SNAPSHOT, true",
    "8.11.0, true",
    "8.11.1, true",
    "8.12.0-alpha1, true",
    "not-a-version, false",
  })
  void shouldOnlySupportStreamingBackupsFromAlpha3PrereleaseBoundary(
      final String version, final boolean supported) {
    assertThat(BackupServiceTransitionStep.supportsStreamingBackups(version)).isEqualTo(supported);
  }

  @ParameterizedTest
  @CsvSource({"true, PT5S, true", "true, , false", "false, PT5S, false"})
  void shouldSyncMetadataOnMarkerOnlyWhenLogsAreUploadedContinuously(
      final boolean continuous, final Duration logUploadInterval, final boolean expected) {
    // given
    final var backupCfg = new BackupCfg();
    backupCfg.setContinuous(continuous);
    backupCfg.setLogUploadInterval(logUploadInterval);

    // when
    final var syncMetadataOnMarker = BackupServiceTransitionStep.syncMetadataOnMarker(backupCfg);

    // then
    assertThat(syncMetadataOnMarker).isEqualTo(expected);
  }

  @Test
  void shouldReuseStreamingCoordinatorWithinLeadershipTerm() {
    // given
    final var backupCfg = new BackupCfg();
    backupCfg.setLogUploadInterval(Duration.ofSeconds(5));
    when(brokerCfg.getData().getBackup()).thenReturn(backupCfg);
    when(raftPartition.getServer()).thenReturn(mock(RaftPartitionServer.class));
    transitionContext.setPersistedSnapshotStore(mock(PersistedSnapshotStore.class));
    transitionContext.setLogUploadService(mock(LogUploadService.class));

    final var support = BackupServiceTransitionStep.createStreamingBackupSupport(transitionContext);
    try {
      // when
      final var first = support.coordinator();
      final var second = support.coordinator();

      // then - consecutive backups share the coordinator and its replicated log interval
      assertThat(first).isNotNull().isSameAs(second);
      assertThat(support.formatGate()).isSameAs(transitionContext.getBackupFormatGate());

      // when - the log upload service is reinstalled
      transitionContext.setLogUploadService(mock(LogUploadService.class));

      // then
      assertThat(support.coordinator()).isNotNull().isNotSameAs(first);
    } finally {
      assertThat(support.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldOmitHistoryWithoutLogUploadsEvenWhenClusterIdIsKnown() {
    // given
    final var configurationService = mock(ClusterConfigurationService.class);
    lenient()
        .when(configurationService.getCurrentClusterConfiguration())
        .thenReturn(
            CurrentClusterConfiguration.init()
                .updateGlobalConfiguration(g -> g.setClusterId("cluster")));
    transitionContext.setClusterConfigurationService(configurationService);

    // when
    final var support = BackupServiceTransitionStep.createStreamingBackupSupport(transitionContext);

    // then
    assertThat(support.historySupplier().current()).isEmpty();
  }

  @Test
  void shouldReportHistoryOnceClusterConfigurationIsKnownWithLogUploads() {
    // given - the configuration service has not received a cluster configuration yet
    when(brokerCfg.getData().getBackup().getLogUploadInterval()).thenReturn(Duration.ofSeconds(5));
    when(raftPartition.getServer()).thenReturn(mock(RaftPartitionServer.class));
    final var configurationService = mock(ClusterConfigurationService.class);
    when(configurationService.getCurrentClusterConfiguration()).thenReturn(null);
    transitionContext.setClusterConfigurationService(configurationService);

    final var support = BackupServiceTransitionStep.createStreamingBackupSupport(transitionContext);
    try {
      assertThat(support.historySupplier().current()).isEmpty();

      // when
      when(configurationService.getCurrentClusterConfiguration())
          .thenReturn(
              CurrentClusterConfiguration.init()
                  .updateGlobalConfiguration(g -> g.setClusterId("cluster")));

      // then
      assertThat(support.historySupplier().current()).isPresent();
    } finally {
      assertThat(support.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldNotStallPreparationsOfOnePartitionBehindBlockedPreparationsOfAnother()
      throws Exception {
    // given - this broker leads two partitions with continuous log uploads
    final var backupCfg = new BackupCfg();
    backupCfg.setLogUploadInterval(Duration.ofSeconds(5));
    when(brokerCfg.getData().getBackup()).thenReturn(backupCfg);
    final var probesBlocked =
        new CountDownLatch(BackupServiceTransitionStep.MAX_CONCURRENT_PREPARATIONS);
    final var releaseProbes = new CountDownLatch(1);
    final var blockingReader = mock(RaftLogReader.class);
    when(blockingReader.hasNext())
        .thenAnswer(
            invocation -> {
              probesBlocked.countDown();
              releaseProbes.await();
              return false;
            });
    setUpStreamingLeader(transitionContext, raftPartition, blockingReader);
    final var otherContext =
        new TestPartitionTransitionContext() {
          @Override
          public int getPartitionId() {
            return 2;
          }
        };
    otherContext.setBackupStore(backupStore);
    otherContext.setBrokerCfg(brokerCfg);
    setUpStreamingLeader(otherContext, mock(RaftPartition.class), readerCovering(100L, 25L));

    final var blockedSupport =
        BackupServiceTransitionStep.createStreamingBackupSupport(transitionContext);
    final var otherSupport = BackupServiceTransitionStep.createStreamingBackupSupport(otherContext);
    try {
      // given - every preparation of the first partition blocks reading its committed log
      for (int i = 1; i <= BackupServiceTransitionStep.MAX_CONCURRENT_PREPARATIONS; i++) {
        Objects.requireNonNull(blockedSupport.coordinator())
            .startPrepare(new BackupIdentifierImpl(0, 1, i), checkpointAt(100L));
      }
      assertThat(probesBlocked.await(5, TimeUnit.SECONDS)).isTrue();

      // when
      final var handle =
          Objects.requireNonNull(otherSupport.coordinator())
              .startPrepare(new BackupIdentifierImpl(0, 2, 1), checkpointAt(100L));

      // then - the other partition proves its checkpoint commit without waiting for a free slot
      assertThat(handle.checkpointCommitted()).succeedsWithin(Duration.ofSeconds(5));
    } finally {
      releaseProbes.countDown();
      assertThat(blockedSupport.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
      assertThat(otherSupport.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldNotFailLeaderTransitionWhenObjectStoreIsUnavailable() {
    // given - continuous log uploads are on, but the backup volume is unavailable
    setUpCurrentRole(Role.FOLLOWER);
    final var backupCfg = new BackupCfg();
    backupCfg.setLogUploadInterval(Duration.ofSeconds(5));
    when(brokerCfg.getData().getBackup()).thenReturn(backupCfg);
    lenient()
        .when(backupStore.objectStore(any()))
        .thenThrow(new UncheckedIOException(new IOException("backup volume is read-only")));
    when(raftPartition.getServer()).thenReturn(mock(RaftPartitionServer.class));

    // when
    transitionTo(Role.LEADER);

    // then - the backup service is installed; only a streaming backup opens the object store
    assertThat(transitionContext.getBackupManager()).isInstanceOf(BackupService.class);
    verify(backupStore, never()).objectStore(any());
  }

  private boolean clusterSupportsStreamingBackups() {
    return BackupServiceTransitionStep.clusterSupportsStreamingBackups(
        transitionContext, observedVersions);
  }

  /** Returns the live topology of a cluster configured with brokers 1 and 2. */
  private BrokerClusterState givenTopology() {
    final var brokerClient = mock(BrokerClient.class);
    final var topologyManager = mock(BrokerTopologyManager.class);
    final var topology = mock(BrokerClusterState.class);
    when(brokerClient.getTopologyManager()).thenReturn(topologyManager);
    when(topologyManager.getClusterConfiguration())
        .thenReturn(
            CurrentClusterConfiguration.init()
                .updateGlobalConfiguration(
                    global ->
                        global
                            .addMember(MemberId.from("1"), BrokerState.initializeAsActive())
                            .addMember(MemberId.from("2"), BrokerState.initializeAsActive())));
    when(topologyManager.getTopology(transitionContext.partitionId().group())).thenReturn(topology);
    transitionContext.setBrokerClient(brokerClient);
    return topology;
  }

  private void givenBroker2State(final BrokerState broker2State) {
    final var topologyManager =
        Objects.requireNonNull(transitionContext.getBrokerClient()).getTopologyManager();
    when(topologyManager.getClusterConfiguration())
        .thenReturn(
            CurrentClusterConfiguration.init()
                .updateGlobalConfiguration(
                    global ->
                        global
                            .addMember(MemberId.from("1"), BrokerState.initializeAsActive())
                            .addMember(MemberId.from("2"), broker2State)));
  }

  private static void setUpStreamingLeader(
      final TestPartitionTransitionContext context,
      final RaftPartition partition,
      final RaftLogReader committedReader) {
    final var server = mock(RaftPartitionServer.class);
    lenient().when(server.getCommitIndex()).thenReturn(25L);
    lenient().when(server.openReader()).thenReturn(committedReader);
    when(partition.getServer()).thenReturn(server);
    context.setRaftPartition(partition);
    context.setPersistedSnapshotStore(mock(PersistedSnapshotStore.class));
    context.setLogUploadService(mock(LogUploadService.class));
  }

  private static RaftLogReader readerCovering(final long position, final long index) {
    final var reader = mock(RaftLogReader.class);
    final var entry = mock(IndexedRaftLogEntry.class);
    final var applicationEntry = mock(ApplicationEntry.class);
    when(reader.hasNext()).thenReturn(true, false);
    when(reader.next()).thenReturn(entry);
    when(entry.isApplicationEntry()).thenReturn(true);
    when(entry.getApplicationEntry()).thenReturn(applicationEntry);
    when(entry.index()).thenReturn(index);
    when(applicationEntry.highestPosition()).thenReturn(position);
    return reader;
  }

  private static BackupDescriptorImpl checkpointAt(final long checkpointPosition) {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.empty(),
        checkpointPosition,
        3,
        "8.11.0",
        Instant.EPOCH,
        CheckpointType.SCHEDULED_BACKUP);
  }

  private void transitionTo(final Role role) {
    step.prepareTransition(transitionContext, 1, role).join();
    step.transitionTo(transitionContext, 1, role).join();
    transitionContext.setCurrentRole(role);
  }

  private void setUpCurrentRole(final Role currentRole) {
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setBackupManager(backupManagerPreviousRole);
      transitionContext.setCheckpointProcessor(recordsProcessorPreviousRole);
    }
  }
}

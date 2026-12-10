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
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.LogUploader.InitialUploadStart;
import io.camunda.zeebe.backup.upload.UploadGapException;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.backup.upload.ObjectStoreUnsupportedException;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.broker.test.TestZeebeDbFactory;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.LongStream;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LogUploadPartitionTransitionStepTest {

  /** Keeps the first periodic upload from running during a test, so only explicit uploads run. */
  private static final UnaryOperator<Duration> NO_PERIODIC_UPLOAD_DURING_TEST =
      interval -> Duration.ofHours(1);

  private ActorScheduler scheduler;
  private BackupCompressor compressor;
  private TestPartitionTransitionContext context;
  private LogUploadPartitionTransitionStep step;
  private RaftLogReader raftReader;

  @BeforeEach
  void setUp(@TempDir final Path partitionDir) {
    scheduler = ActorScheduler.newActorScheduler().build();
    scheduler.start();
    compressor =
        BackupCompressor.create(
            BackupCompressionBudget.withConcurrency(1), () -> null, 1, "test-step-compress-");

    final var raftPartition = mock(RaftPartition.class);
    final var raftServer = mock(RaftPartitionServer.class);
    raftReader = mock(RaftLogReader.class);
    when(raftPartition.dataDirectory()).thenReturn(partitionDir.toFile());
    when(raftPartition.getServer()).thenReturn(raftServer);
    when(raftServer.openReader()).thenReturn(raftReader);
    when(raftReader.reset()).thenReturn(1L);
    when(raftReader.hasNext()).thenReturn(false);

    context = new TestPartitionTransitionContext();
    context.setBrokerCfg(new BrokerCfg());
    context.setActorSchedulingService(scheduler);
    context.setConcurrencyControl(new TestConcurrencyControl());
    context.setRaftPartition(raftPartition);
    context.setUploadProgress(UploadProgress.empty());
    context.setBackupCompressor(compressor);
    context.setPartitionTransitionMeterRegistry(new SimpleMeterRegistry());

    step =
        new LogUploadPartitionTransitionStep(
            BackupReadRateLimiter.unlimited(), NO_PERIODIC_UPLOAD_DURING_TEST);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (context.getLogUploadService() != null) {
      context.getLogUploadService().closeAsync().join(5, TimeUnit.SECONDS);
    }
    if (context.getSnapshotUploader() != null) {
      context.getSnapshotUploader().closeAsync().get(5, TimeUnit.SECONDS);
    }
    compressor.close();
    scheduler.stop().get(10, TimeUnit.SECONDS);
  }

  @Test
  void shouldNeverTouchObjectStoreWhenLogUploadIntervalIsDisabled() {
    // given - logUploadInterval is null by default
    final var backupStore = mock(BackupStore.class);
    final var objectStore = mock(ObjectStore.class);
    when(backupStore.objectStore()).thenReturn(objectStore);
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(objectStore));
    context.setBackupStore(backupStore);

    // when
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - no uploader exists that could ever write .seg or history manifest objects
    assertThat(context.getLogUploadService()).isNull();
    verify(backupStore, never()).objectStore();
    verify(backupStore, never()).objectStore(any());
    verifyNoInteractions(objectStore);
  }

  @Test
  void shouldReadUpdatedLatestBackupPositionsThroughOneTransactionContext(
      @TempDir final Path dbDirectory) throws Exception {
    // given
    try (final ZeebeDb<ZbColumnFamilies> zeebeDb =
        TestZeebeDbFactory.defaultFactory().createDb(dbDirectory.toFile())) {
      @SuppressWarnings("unchecked")
      final ZeebeDb<ZbColumnFamilies> countingDb = mock(ZeebeDb.class, delegatesTo(zeebeDb));
      final var checkpointState = new DbCheckpointState(zeebeDb, zeebeDb.createContext());
      final var latestBackupPosition =
          new LogUploadPartitionTransitionStep.LatestBackupPosition(countingDb);

      // when / then - every read sees the latest backup
      assertThat(latestBackupPosition.getAsLong()).isEqualTo(CheckpointState.NO_CHECKPOINT);
      checkpointState.setLatestBackupInfo(1L, 120L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 1L);
      assertThat(latestBackupPosition.getAsLong()).isEqualTo(120L);
      checkpointState.setLatestBackupInfo(2L, 240L, 2_000L, CheckpointType.SCHEDULED_BACKUP, 2L);
      assertThat(latestBackupPosition.getAsLong()).isEqualTo(240L);

      // then - without creating a transaction context, with its native resources, per read
      verify(countingDb, times(1)).createContext();
    }
  }

  @Test
  void shouldSkipWhenRoleIsNotLeader() {
    // given
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore()).thenReturn(mock(ObjectStore.class));
    context.setBackupStore(backupStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));

    // when
    step.transitionTo(context, 1L, Role.FOLLOWER).join();

    // then
    assertThat(context.getLogUploadService()).isNull();
  }

  @Test
  void shouldInstallOnLeaderCleanStaleScratchAndCloseOnStepDown() throws Exception {
    // given
    final var backupStore = mock(BackupStore.class);
    final var rawObjectStore = mock(ObjectStore.class);
    when(backupStore.objectStore()).thenReturn(rawObjectStore);
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));
    final var scopedStore =
        new PartitionScopedBackupStore(backupStore, new PartitionBackupCoordinator());
    context.setBackupStore(scopedStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    final Path scratchDir =
        context
            .getRaftPartition()
            .dataDirectory()
            .toPath()
            .resolve(LogUploadPartitionTransitionStep.SCRATCH_DIR_NAME);
    Files.createDirectories(scratchDir);
    final Path stale =
        Files.createFile(
            scratchDir.resolve(
                LogUploader.STAGING_FILE_PREFIX + "stale" + LogUploader.STAGING_FILE_SUFFIX));
    final Path unrelated = Files.createFile(scratchDir.resolve("keep-me.txt"));

    givenUploadsListTheObjectStore();

    // when - transition to LEADER
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - installs service, removes stale spill only, and opens the store on first upload only
    assertThat(context.getLogUploadService()).isNotNull();
    assertThat(stale).doesNotExist();
    assertThat(unrelated).exists();
    assertThat(logUploaderMeters()).isEmpty();
    assertThat(context.getLogUploadService().uploadUpTo(1L)).succeedsWithin(Duration.ofSeconds(10));
    assertThat(logUploaderMeters()).isNotEmpty();
    assertThat(scopedStore.objectStore()).isSameAs(rawObjectStore);

    // when - step down to FOLLOWER
    step.onNewRaftRole(context, Role.FOLLOWER);
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();

    // then - service closed and cleared, its meters removed, and the shared store left open
    assertThat(context.getLogUploadService()).isNull();
    assertThat(logUploaderMeters()).isEmpty();
    verify(backupStore, never()).closeAsync();
    assertThat(scopedStore.objectStore()).isSameAs(rawObjectStore);

    // when / then - closed PartitionScopedBackupStore rejects objectStore() access
    scopedStore.closeAsync().join();
    assertThatThrownBy(scopedStore::objectStore).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldNotFailLeaderTransitionWhenObjectStoreIsUnavailable() {
    // given - opening the object store fails once, e.g. while the backup volume is unavailable
    final var backupStore = mock(BackupStore.class);
    final var rawObjectStore = mock(ObjectStore.class);
    when(backupStore.objectStore(any()))
        .thenThrow(new UncheckedIOException(new IOException("backup volume is read-only")))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));
    context.setBackupStore(backupStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    givenUploadsListTheObjectStore();

    // when
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - the transition neither opens the store nor fails; the first upload fails, the retry
    // opens the store and succeeds
    final var service = context.getLogUploadService();
    assertThat(service).isNotNull();
    verify(backupStore, never()).objectStore(any());
    assertThat(service.uploadUpTo(1L))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .havingRootCause()
        .withMessage("backup volume is read-only");
    assertThat(service.uploadUpTo(1L)).succeedsWithin(Duration.ofSeconds(10));
    verify(backupStore, times(2)).objectStore(any());
  }

  @Test
  void shouldStopPeriodicUploadsWhenBackupStoreExposesNoObjectStore() {
    // given
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore(any()))
        .thenThrow(new UnsupportedOperationException("no object store"));
    context.setBackupStore(backupStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofMillis(20));
    givenUploadsListTheObjectStore();
    final var periodicStep =
        new LogUploadPartitionTransitionStep(
            BackupReadRateLimiter.unlimited(), interval -> Duration.ZERO);

    // when
    periodicStep.transitionTo(context, 1L, Role.LEADER).join();

    // then - the first periodic upload finds no object store, and uploads stop without counting
    // errors or entering an outage
    final var registry = context.getPartitionTransitionMeterRegistry();
    await("first periodic upload asks for the object store")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> verify(backupStore).objectStore(any()));
    await("no outage or upload errors follow")
        .during(Duration.ofMillis(300))
        .atMost(Duration.ofSeconds(5))
        .until(
            () ->
                registry.get("zeebe.backup.log.upload.errors").counter().count() == 0
                    && registry.get("zeebe.backup.log.upload.outage").gauge().value() == 0);
    assertThat(context.getLogUploadService().uploadUpTo(1L))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(ObjectStoreUnsupportedException.class);
  }

  @Test
  void shouldMeterObjectStoreInsideConcurrencyLimitExcludingPermitWait() throws Exception {
    // given - a store owning a single-permit concurrency limit whose backend PUT takes 5 ms
    final var clock = new MockClock();
    final var registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    final var rawObjectStore = mock(ObjectStore.class);
    doAnswer(
            call -> {
              clock.add(Duration.ofMillis(5));
              return null;
            })
        .when(rawObjectStore)
        .put(any(), any());
    final var permits = new Semaphore(1, true);
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore(any()))
        .thenAnswer(
            call ->
                ConcurrencyLimitingObjectStore.layer(permits)
                    .wrap(call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore)));
    final var layered =
        LayeredObjectStore.open(
            backupStore,
            registry,
            OpenTelemetry.noop(),
            LogUploadPartitionTransitionStep.METRIC_TAGS);

    // when - a PUT waits 10 s for the permit before reaching the backend
    permits.acquire();
    final var put =
        CompletableFuture.runAsync(
            () -> layered.store().put("key", new byte[] {1}),
            runnable -> Thread.ofPlatform().start(runnable));
    await("PUT waits for the permit").until(permits::hasQueuedThreads);
    final double inflightWhileWaiting =
        registry
            .get("zeebe.backup.object.store.inflight")
            .tags(LogUploadPartitionTransitionStep.METRIC_TAGS)
            .tag("operation", "put")
            .gauge()
            .value();
    clock.add(Duration.ofSeconds(10));
    permits.release();
    put.get(5, TimeUnit.SECONDS);

    // then - neither the in-flight gauge nor the duration include the permit wait
    final Timer duration =
        registry
            .get("zeebe.backup.object.store.request.duration")
            .tags(LogUploadPartitionTransitionStep.METRIC_TAGS)
            .tag("operation", "put")
            .timer();
    assertThat(inflightWhileWaiting).isZero();
    assertThat(duration.count()).isOne();
    assertThat(duration.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(5.0);
    layered.metrics().close();
  }

  @Test
  void shouldWaitForSnapshotListenerRegistrationBeforeQueryingLatestSnapshot() {
    // given
    context.setBackupStore(layeringBackupStore(mock(ObjectStore.class)));
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    final var listenerRegistered = new CompletableActorFuture<Boolean>();
    when(snapshotStore.addSnapshotListener(any())).thenReturn(listenerRegistered);
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    context.setPersistedSnapshotStore(snapshotStore);

    // when
    final var installed = step.transitionTo(context, 1L, Role.LEADER);

    // then - transitionTo waits until listener registration completes before reading latest
    // snapshot
    verify(snapshotStore, timeout(5_000)).addSnapshotListener(any());
    assertThat(installed.isDone()).isFalse();
    verify(snapshotStore, never()).getLatestSnapshot();

    // when - registration completes
    listenerRegistered.complete(true);
    installed.join();

    // then
    verify(snapshotStore).getLatestSnapshot();
    assertThat(context.getSnapshotUploader()).isNotNull();
  }

  @Test
  void shouldFailTransitionAndRollbackWhenSnapshotListenerRegistrationFails() {
    // given
    context.setBackupStore(layeringBackupStore(mock(ObjectStore.class)));
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(
            CompletableActorFuture.completedExceptionally(
                new IllegalStateException("snapshot store closed")));
    context.setPersistedSnapshotStore(snapshotStore);

    // when / then
    assertThatThrownBy(() -> step.transitionTo(context, 1L, Role.LEADER).join())
        .hasMessageContaining("snapshot store closed");
    assertThat(context.getSnapshotUploader()).isNull();
    assertThat(context.getLogUploadService()).isNull();
    verify(snapshotStore, never()).getLatestSnapshot();
  }

  @Test
  void shouldCloseStartedUploadersBeforeFailingWhenSnapshotListenerRegistrationFails() {
    // given - the snapshot uploader still awaits a reservation when registration fails
    final var pendingReservation = new CompletableActorFuture<SnapshotReservation>();
    final var snapshotStore =
        snapshotStoreFailingRegistration(
            pendingReservation,
            () ->
                CompletableActorFuture.completedExceptionally(
                    new IllegalStateException("snapshot store closed")));
    context.setBackupStore(layeringBackupStore(mock(ObjectStore.class)));
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    context.setPersistedSnapshotStore(snapshotStore);

    // when
    final var installed = step.transitionTo(context, 1L, Role.LEADER);

    // then - the installation only fails once the snapshot uploader closed
    verify(snapshotStore, timeout(5_000)).addSnapshotListener(any());
    assertThat(context.getSnapshotUploader()).isNull();
    assertThat(installed.isDone()).isFalse();

    // when
    pendingReservation.completeExceptionally(new IllegalStateException("snapshot deleted"));

    // then
    assertThatThrownBy(installed::join).hasMessageContaining("snapshot store closed");
    assertThat(logUploaderMeters()).isEmpty();
    assertThat(snapshotUploaderMeters()).isEmpty();
  }

  @Test
  void shouldCloseStartedUploadersBeforeFailingWhenSnapshotListenerRegistrationThrows() {
    // given - the snapshot uploader still awaits a reservation when registration throws
    final var pendingReservation = new CompletableActorFuture<SnapshotReservation>();
    final var snapshotStore =
        snapshotStoreFailingRegistration(
            pendingReservation,
            () -> {
              throw new IllegalStateException("snapshot store rejected listener");
            });
    context.setBackupStore(layeringBackupStore(mock(ObjectStore.class)));
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    context.setPersistedSnapshotStore(snapshotStore);

    // when
    final var installed = step.transitionTo(context, 1L, Role.LEADER);

    // then
    verify(snapshotStore, timeout(5_000)).addSnapshotListener(any());
    assertThat(context.getLogUploadService()).isNull();
    assertThat(installed.isDone()).isFalse();

    // when
    pendingReservation.completeExceptionally(new IllegalStateException("snapshot deleted"));

    // then
    assertThatThrownBy(installed::join).hasMessageContaining("snapshot store rejected listener");
    assertThat(logUploaderMeters()).isEmpty();
    assertThat(snapshotUploaderMeters()).isEmpty();
  }

  @Test
  void shouldInstallAndRemoveSnapshotUploaderListenerAcrossLeaderLifecycle() {
    // given
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(CompletableActorFuture.completed(true));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    context.setBackupStore(layeringBackupStore(mock(ObjectStore.class)));
    context.setPersistedSnapshotStore(snapshotStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(1));

    // when - transition to LEADER
    step.transitionTo(context, 1L, Role.LEADER).join();
    final var installedUploader = context.getSnapshotUploader();

    // then
    assertThat(installedUploader).isNotNull();
    verify(snapshotStore).addSnapshotListener(installedUploader);
    verify(snapshotStore).getLatestSnapshot();

    // when - step down to FOLLOWER
    step.onNewRaftRole(context, Role.FOLLOWER);
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();

    // then
    assertThat(context.getSnapshotUploader()).isNull();
    verify(snapshotStore).removeSnapshotListener(installedUploader);
  }

  @Test
  void shouldMeterSnapshotUploadsInsideStoreLayerAndKeepSharedStoreOpenOnStepDown() {
    // given
    final var backupStore = layeringBackupStore(mock(ObjectStore.class));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(CompletableActorFuture.completed(true));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    context.setBackupStore(
        new PartitionScopedBackupStore(backupStore, new PartitionBackupCoordinator()));
    context.setPersistedSnapshotStore(snapshotStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(1));
    givenUploadsListTheObjectStore();

    // when - transition to LEADER
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - the snapshot upload store is only opened by the first snapshot upload
    assertThat(snapshotUploaderMeters()).isEmpty();
    verify(backupStore, never()).objectStore(any());

    // when - a snapshot is persisted
    final var reservation = mock(SnapshotReservation.class);
    when(reservation.release()).thenReturn(CompletableActorFuture.completed(null));
    context.getSnapshotUploader().onNewSnapshot(archivableSnapshot("100-1-50-200-0", reservation));

    // then - the snapshot uploader gets its own meters placed inside the store's layer hook, so
    // snapshot I/O is metered inside the store's concurrency limit, never around it
    verify(reservation, timeout(5_000)).release();
    assertThat(snapshotUploaderMeters()).isNotEmpty();
    verify(backupStore, never()).objectStore();

    // when - step down to FOLLOWER
    step.onNewRaftRole(context, Role.FOLLOWER);
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();

    // then - only the uploader's meters are removed; the shared store stays open
    assertThat(snapshotUploaderMeters()).isEmpty();
    verify(backupStore, never()).closeAsync();
  }

  @Test
  void shouldNotFailLeaderTransitionWhenSnapshotObjectStoreIsUnavailable() {
    // given - opening the object store fails, e.g. while the backup volume is unavailable
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore(any()))
        .thenThrow(new UncheckedIOException(new IOException("backup volume is read-only")));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(CompletableActorFuture.completed(true));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    context.setBackupStore(backupStore);
    context.setPersistedSnapshotStore(snapshotStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));

    // when
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - both uploaders are installed without opening the store
    assertThat(context.getLogUploadService()).isNotNull();
    assertThat(context.getSnapshotUploader()).isNotNull();
    verify(snapshotStore).addSnapshotListener(context.getSnapshotUploader());
    verify(backupStore, never()).objectStore(any());
  }

  @Test
  void shouldStopSnapshotUploadsWhenBackupStoreExposesNoObjectStore() {
    // given
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore(any()))
        .thenThrow(new UnsupportedOperationException("no object store"));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(CompletableActorFuture.completed(true));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    context.setBackupStore(backupStore);
    context.setPersistedSnapshotStore(snapshotStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    givenUploadsListTheObjectStore();

    // when
    step.transitionTo(context, 1L, Role.LEADER).join();
    final var reservation = mock(SnapshotReservation.class);
    when(reservation.release()).thenReturn(CompletableActorFuture.completed(null));
    context.getSnapshotUploader().onNewSnapshot(archivableSnapshot("100-1-50-200-0", reservation));

    // then - the first snapshot upload asks for the object store once, releases the snapshot
    // instead of retrying it, and later snapshots are no longer reserved
    verify(reservation, timeout(5_000)).release();
    verify(backupStore).objectStore(any());
    final var laterSnapshot = archivableSnapshot("200-1-60-200-0", reservation);
    context.getSnapshotUploader().onNewSnapshot(laterSnapshot);
    verify(laterSnapshot, never()).reserve();
  }

  @Test
  void shouldFailWithUploadGapWhenInitialBackupCheckpointWasCompacted(@TempDir final Path dir) {
    // given - journal compacted to index 50; position 100 is before retained entries (500+)
    final var records = List.of(stubRecord(50L, -1L), stubRecord(51L, 500L), stubRecord(52L, 510L));
    final var initialStart =
        InitialUploadStartIndex.resolve(100L, 0L, () -> new StubJournalReader(records));
    final var emptyStore = mock(ObjectStore.class);
    when(emptyStore.list(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(List.of());
    final var uploader =
        new LogUploader(
            1,
            emptyStore,
            () -> new StubJournalReader(records),
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier("cluster-1", "default"),
            () -> initialStart,
            compressor,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            LogUploader.Options.DEFAULT);

    // when / then
    assertThat(initialStart).isEqualTo(InitialUploadStart.of(49L));
    assertThatThrownBy(() -> uploader.uploadUpTo(52L)).isInstanceOf(UploadGapException.class);
  }

  @Test
  void shouldIgnoreCompactedInitialCheckpointWhenUploadProgressAlreadyAdvanced(
      @TempDir final Path dir) {
    // given - normal leader failover after UploadProgress already advanced to index 52
    final var records = List.of(stubRecord(50L, -1L), stubRecord(51L, 500L), stubRecord(52L, 510L));
    final var initialStart =
        InitialUploadStartIndex.resolve(100L, 0L, () -> new StubJournalReader(records));
    final var emptyStore = mock(ObjectStore.class);
    when(emptyStore.list(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(List.of());
    final var historyId =
        new DeterministicHistorySupplier("cluster-1", "default")
            .current()
            .orElseThrow()
            .historyId()
            .toString();
    final var alreadyAdvanced = FileUploadProgress.open(dir.resolve("progress-advanced"));
    alreadyAdvanced.advance(new UploadedPosition(historyId, 52L, OptionalLong.of(510L), true));
    final var failoverUploader =
        new LogUploader(
            1,
            emptyStore,
            () -> new StubJournalReader(records),
            alreadyAdvanced,
            ignored -> {},
            new DeterministicHistorySupplier("cluster-1", "default"),
            () -> initialStart,
            compressor,
            dir.resolve("scratch-failover"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            LogUploader.Options.DEFAULT);

    // when
    final var result = failoverUploader.uploadUpTo(52L);

    // then
    assertThat(result).isEqualTo(new LogUploader.UploadResult.UpToDate(52L));
  }

  @Test
  void shouldReturnRetainedCheckpointIndexWhenApplicationEntryCoversInitialBackupPosition() {
    // given - the latest snapshot lies past the checkpoint
    final var records = List.of(stubRecord(10L, -1L), stubRecord(11L, 95L), stubRecord(12L, 120L));

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(100L, 12L, () -> new StubJournalReader(records));

    // then
    assertThat(initialStart).isEqualTo(InitialUploadStart.of(11L));
  }

  @Test
  void shouldStartRightAfterLatestSnapshotWhenItPrecedesTheCheckpoint() {
    // given - a backup taken without log uploads at index 120, the latest snapshot at 50
    final var records = applicationEntries(51L, 140L);

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(1_200L, 50L, () -> new StubJournalReader(records));

    // then
    assertThat(initialStart).isEqualTo(new InitialUploadStart(51L, 120L));
  }

  @Test
  void shouldStartAtJournalHeadWithoutLocalSnapshot() {
    // given
    final var records = applicationEntries(1L, 140L);

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(1_200L, 0L, () -> new StubJournalReader(records));

    // then
    assertThat(initialStart).isEqualTo(new InitialUploadStart(1L, 120L));
  }

  @Test
  void shouldStartAtPreHeadIndexWhenCheckpointBeforeSnapshotWasCompacted() {
    // given - the checkpoint at index 30 was compacted together with the snapshot's log
    final var records = applicationEntries(51L, 140L);

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(300L, 50L, () -> new StubJournalReader(records));

    // then - starting before the journal head makes the uploader report the gap
    assertThat(initialStart).isEqualTo(InitialUploadStart.of(50L));
  }

  @Test
  void shouldStartAtRetainedCheckpointWhenItPrecedesTheSnapshot() {
    // given
    final var records = applicationEntries(1L, 140L);

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(300L, 50L, () -> new StubJournalReader(records));

    // then
    assertThat(initialStart).isEqualTo(InitialUploadStart.of(30L));
  }

  @Test
  void shouldNotStartBeforeJournalHeadWhenSnapshotIndexIsStale() {
    // given - compaction after a newer snapshot already moved the journal head past 50 + 1
    final var records = applicationEntries(131L, 140L);

    // when
    final var initialStart =
        InitialUploadStartIndex.resolve(1_400L, 50L, () -> new StubJournalReader(records));

    // then - no false gap before the head
    assertThat(initialStart).isEqualTo(new InitialUploadStart(131L, 140L));
  }

  /**
   * Application entries from {@code first} to {@code last}, each at position {@code 10 * index}.
   */
  private static List<JournalRecord> applicationEntries(final long first, final long last) {
    return LongStream.rangeClosed(first, last).mapToObj(i -> stubRecord(i, i * 10L)).toList();
  }

  /**
   * Makes an upload consult the object store: with a known cluster ID, no upload progress, and a
   * journal compacted past its first index, the uploader lists the store to look for uploaded
   * segments of its history.
   */
  private void givenUploadsListTheObjectStore() {
    final var configurationService = mock(ClusterConfigurationService.class);
    final var configuration = mock(CurrentClusterConfiguration.class);
    when(configurationService.getCurrentClusterConfiguration()).thenReturn(configuration);
    when(configuration.clusterId()).thenReturn(Optional.of("cluster-1"));
    context.setClusterConfigurationService(configurationService);
    when(raftReader.reset()).thenReturn(5L);
  }

  @Test
  void shouldNotTakeBackupPositionReadFailureForMissingBackup() {
    // given - reading the checkpoint state fails once
    final var records = List.of(stubRecord(10L, -1L), stubRecord(11L, 95L), stubRecord(12L, 120L));
    final var backupPositionReads = new AtomicInteger();
    final var initialStart =
        new InitialUploadStartIndex(
            () -> {
              if (backupPositionReads.incrementAndGet() == 1) {
                throw new IllegalStateException("checkpoint state unavailable");
              }
              return 100L;
            },
            () -> 12L,
            () -> new StubJournalReader(records));

    // when / then - the failure propagates instead of resolving to "no backup", and is retried
    assertThatThrownBy(initialStart::get)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("checkpoint state unavailable");
    assertThat(initialStart.get()).isEqualTo(InitialUploadStart.of(11L));
  }

  @Test
  void shouldRetryLatestSnapshotReadFailure() {
    // given - reading the latest snapshot fails once
    final var records = applicationEntries(1L, 140L);
    final var snapshotReads = new AtomicInteger();
    final var initialStart =
        new InitialUploadStartIndex(
            () -> 1_200L,
            () -> {
              if (snapshotReads.incrementAndGet() == 1) {
                throw new IllegalStateException("snapshot store unavailable");
              }
              return 50L;
            },
            () -> new StubJournalReader(records));

    // when / then - the failure is not kept, so the next upload resolves the snapshot tail
    assertThatThrownBy(initialStart::get)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("snapshot store unavailable");
    assertThat(initialStart.get()).isEqualTo(new InitialUploadStart(51L, 120L));
  }

  @Test
  void shouldResolveInitialStartIndexOncePerBackupPosition() {
    // given
    final var records = List.of(stubRecord(10L, -1L), stubRecord(11L, 95L), stubRecord(12L, 120L));
    final var backupPositionReads = new AtomicInteger();
    final var snapshotReads = new AtomicInteger();
    final var openedReaders = new AtomicInteger();
    final var initialStart =
        new InitialUploadStartIndex(
            () -> {
              backupPositionReads.incrementAndGet();
              return 100L;
            },
            () -> {
              snapshotReads.incrementAndGet();
              return 12L;
            },
            () -> {
              openedReaders.incrementAndGet();
              return new StubJournalReader(records);
            });

    // when
    final var first = initialStart.get();
    final var second = initialStart.get();

    // then - the second upload tick reuses the first resolution of the same backup position
    assertThat(first).isEqualTo(InitialUploadStart.of(11L));
    assertThat(second).isEqualTo(InitialUploadStart.of(11L));
    assertThat(backupPositionReads).hasValue(2);
    assertThat(snapshotReads).hasValue(1);
    assertThat(openedReaders).hasValue(1);
  }

  @Test
  void shouldResolveInitialStartIndexAgainOnceNewerBackupIsConfirmed() {
    // given - the latest backup's checkpoint at position 100 was compacted; the journal holds
    // 50..52
    final var records = List.of(stubRecord(50L, -1L), stubRecord(51L, 500L), stubRecord(52L, 510L));
    final var backupPosition = new AtomicLong(100L);
    final var initialStart =
        new InitialUploadStartIndex(
            backupPosition::get, () -> 0L, () -> new StubJournalReader(records));
    assertThat(initialStart.get()).isEqualTo(InitialUploadStart.of(49L));

    // when - a newer backup is confirmed at position 510, retained at index 52
    backupPosition.set(510L);

    // then - its retained checkpoint can supersede the gap
    assertThat(initialStart.get()).isEqualTo(new InitialUploadStart(50L, 52L));
  }

  /**
   * A snapshot store whose listener registration first hands the uploader a snapshot whose
   * reservation is still pending, and then returns or throws whatever {@code registration} does.
   */
  private static PersistedSnapshotStore snapshotStoreFailingRegistration(
      final CompletableActorFuture<SnapshotReservation> pendingReservation,
      final Supplier<ActorFuture<Boolean>> registration) {
    final var snapshot = mock(PersistedSnapshot.class);
    when(snapshot.reserve()).thenReturn(pendingReservation);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenAnswer(
            call -> {
              call.<PersistedSnapshotListener>getArgument(0).onNewSnapshot(snapshot);
              return registration.get();
            });
    return snapshotStore;
  }

  /** A snapshot without files whose reservation is granted immediately. */
  private static PersistedSnapshot archivableSnapshot(
      final String snapshotId, final SnapshotReservation reservation) {
    final var snapshot = mock(PersistedSnapshot.class);
    when(snapshot.snapshotId()).thenReturn(FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow());
    when(snapshot.getId()).thenReturn(snapshotId);
    when(snapshot.getMetadata()).thenReturn(mock(SnapshotMetadata.class));
    when(snapshot.files()).thenReturn(Map.of());
    when(snapshot.reserve()).thenReturn(CompletableActorFuture.completed(reservation));
    return snapshot;
  }

  private static BackupStore layeringBackupStore(final ObjectStore rawObjectStore) {
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore()).thenReturn(rawObjectStore);
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));
    return backupStore;
  }

  private List<Meter> snapshotUploaderMeters() {
    return context
        .getPartitionTransitionMeterRegistry()
        .find("zeebe.backup.object.store.inflight")
        .tags(LogUploadPartitionTransitionStep.SNAPSHOT_METRIC_TAGS)
        .meters()
        .stream()
        .toList();
  }

  private List<Meter> logUploaderMeters() {
    return context
        .getPartitionTransitionMeterRegistry()
        .find("zeebe.backup.object.store.inflight")
        .tags(LogUploadPartitionTransitionStep.METRIC_TAGS)
        .meters()
        .stream()
        .toList();
  }

  private static JournalRecord stubRecord(final long index, final long asqn) {
    final var buf = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder
        .wrapAndApplyHeader(buf, 0, header)
        .term(1L)
        .type(asqn >= 0L ? EntryType.ApplicationEntry : EntryType.InitialEntry);
    int len = header.encodedLength() + raftEncoder.encodedLength();
    if (asqn >= 0L) {
      final var appEncoder = new ApplicationEntryEncoder();
      appEncoder.wrapAndApplyHeader(buf, len, header).lowestAsqn(asqn).highestAsqn(asqn);
      appEncoder.putApplicationData(new byte[0], 0, 0);
      len += header.encodedLength() + appEncoder.encodedLength();
    }
    final byte[] payload = new byte[len];
    buf.getBytes(0, payload);
    final DirectBuffer data = new UnsafeBuffer(payload);
    return new JournalRecord() {
      @Override
      public long index() {
        return index;
      }

      @Override
      public long asqn() {
        return asqn;
      }

      @Override
      public long checksum() {
        return 0L;
      }

      @Override
      public DirectBuffer data() {
        return data;
      }

      @Override
      public DirectBuffer serializedRecord() {
        return data;
      }

      @Override
      public int size() {
        return payload.length;
      }
    };
  }

  private static final class StubJournalReader implements JournalReader {
    private final List<JournalRecord> records;
    private int cursor;

    private StubJournalReader(final List<JournalRecord> records) {
      this.records = records;
    }

    @Override
    public long seek(final long index) {
      for (int i = 0; i < records.size(); i++) {
        if (records.get(i).index() >= index) {
          cursor = i;
          return records.get(i).index();
        }
      }
      cursor = records.size();
      return records.isEmpty() ? 1L : records.getLast().index() + 1L;
    }

    @Override
    public long seekToFirst() {
      cursor = 0;
      return records.isEmpty() ? 1L : records.getFirst().index();
    }

    @Override
    public long seekToLast() {
      cursor = Math.max(0, records.size() - 1);
      return records.isEmpty() ? 0L : records.getLast().index();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      int best = -1;
      for (int i = 0; i < records.size(); i++) {
        final long recAsqn = records.get(i).asqn();
        if (recAsqn >= 0L && recAsqn <= asqn) {
          best = i;
        }
      }
      cursor = best >= 0 ? best : 0;
      return records.isEmpty() ? 1L : records.get(cursor).index();
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return seekToAsqn(asqn);
    }

    @Override
    public long getNextIndex() {
      return cursor < records.size()
          ? records.get(cursor).index()
          : (records.isEmpty() ? 1L : records.getLast().index() + 1L);
    }

    @Override
    public long bytesUntilEnd() {
      return (records.size() - cursor) * 16L;
    }

    @Override
    public boolean hasNext() {
      return cursor < records.size();
    }

    @Override
    public JournalRecord next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return records.get(cursor++);
    }

    @Override
    public void close() {}
  }
}

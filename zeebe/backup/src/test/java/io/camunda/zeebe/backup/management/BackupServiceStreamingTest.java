/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.log.TestBackupLog;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.CommitAwaiter;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.util.Either;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

/**
 * {@link BackupServiceImpl} and {@link BackupService} taking streaming backups through a real
 * {@link StreamingBackupCoordinator} over an in-memory object store, with a mocked {@link
 * BackupStore} to observe which manifests are written, completed, or marked failed.
 */
final class BackupServiceStreamingTest {

  private static final int PARTITION_ID = LOG_ID.partitionId();
  private static final UUID HISTORY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo(LOG_ID.clusterId(), LOG_ID.tenantId(), HISTORY_ID, T0));
  private static final Supplier<CompletableFuture<Void>> NOTHING_TO_CLOSE =
      () -> CompletableFuture.completedFuture(null);
  private static final BackupIdentifierImpl BACKUP_ID =
      new BackupIdentifierImpl(0, PARTITION_ID, 2L);
  private static final BackupIdentifierImpl REUSED_ID =
      new BackupIdentifierImpl(1, PARTITION_ID, 2L);

  @RegisterExtension
  final ControlledActorSchedulerExtension actorScheduler = new ControlledActorSchedulerExtension();

  @TempDir Path tempDir;

  private final InMemoryObjectStore objectStore = new InMemoryObjectStore();
  private final PersistedSnapshotStore snapshotStore = mock(PersistedSnapshotStore.class);
  private final BackupStore backupStore = mock(BackupStore.class);
  private final LogStreamWriter logStreamWriter = mock(LogStreamWriter.class);

  @BeforeEach
  void setUp() {
    // the log is uploaded from index 1 through 50, holding records at positions 1 through 50
    objectStore.put(
        LOG_ID.historyManifestKey(HISTORY_ID),
        HistoryManifest.root(HISTORY_ID, PARTITION_ID, T0).toJson());
    TestBackupLog.put(objectStore, HISTORY_ID, TestBackupLog.entries(1, 1, 50, 0));
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.markFailedIfInProgress(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.markFailed(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(BackupStatusCode.FAILED));
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
  }

  @Test
  void shouldCompleteLightweightManifestAndConfirmContiguousBackup() {
    // given - the checkpoint descriptor carries the previous backup's checkpoint position 10
    final var service = service(() -> coordinator(position -> committed(50L)));
    final var inProgress = inProgressBackup(10L, 40L);

    // when
    service.takeBackup(inProgress, new TestConcurrencyControl()).join();

    // then - no files are collected, the legacy way
    verify(inProgress, never()).reserveSnapshot();
    verify(inProgress, never()).findSegmentFiles();
    verify(inProgress, never()).findSnapshotFiles();

    // then - the IN_PROGRESS manifest does not expose the previous backup's position
    final var initial = ArgumentCaptor.forClass(Backup.class);
    final var completed = ArgumentCaptor.forClass(Backup.class);
    final InOrder inOrder = Mockito.inOrder(backupStore);
    inOrder.verify(backupStore).saveInProgress(initial.capture());
    inOrder.verify(backupStore).completeInProgress(completed.capture());
    assertThat(initial.getValue().descriptor().firstLogPosition()).isEmpty();
    assertThat(initial.getValue().descriptor().checkpointPosition()).isEqualTo(40L);

    // then - the completed manifest names the history instead of listing files
    final Backup saved = completed.getValue();
    assertThat(saved.snapshot().files()).isEmpty();
    assertThat(saved.segments().files()).isEmpty();
    assertThat(saved.descriptor().historyId()).contains(HISTORY_ID);
    assertThat(saved.descriptor().clusterId()).contains(LOG_ID.clusterId());
    assertThat(saved.descriptor().tenantId()).contains(LOG_ID.tenantId());

    // then - preparation proved continuity from the previous backup's position
    final var confirmation = confirmation();
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(1L);
    assertThat(confirmation.getContiguousWithBackupPosition()).isEqualTo(10L);
  }

  @Test
  void shouldWriteInProgressManifestOnlyAfterCheckpointCommits() {
    // given
    final var commit = new CompletableFuture<Long>();
    final var service = service(() -> coordinator(position -> commit));

    // when - the checkpoint is not committed yet
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - no manifest exists that a lost checkpoint could orphan
    verify(backupStore, never()).saveInProgress(any());
    assertThat(future.isDone()).isFalse();

    // when
    commit.complete(50L);

    // then
    future.join();
    final InOrder inOrder = Mockito.inOrder(backupStore);
    inOrder.verify(backupStore).saveInProgress(any());
    inOrder.verify(backupStore).completeInProgress(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"history", "snapshot", "segment"})
  void shouldNotConfirmOnDemandBackupWhenReplicationFails(final String dependency) {
    // given - the reserved snapshot and log have been uploaded, but a dependency is not replicated
    final var snapshot = mock(PersistedSnapshot.class);
    final var snapshotId = "30-1-30-30-30";
    when(snapshot.getIndex()).thenReturn(30L);
    final var metadata = mock(SnapshotMetadata.class);
    when(snapshot.getMetadata()).thenReturn(metadata);
    when(metadata.processedPosition()).thenReturn(30L);
    when(metadata.lastFollowupEventPosition()).thenReturn(30L);
    when(metadata.minExportedPosition()).thenReturn(30L);
    when(metadata.maxExportedPosition()).thenReturn(30L);
    when(snapshotStore.getCompactionBound()).thenReturn(CompletableActorFuture.completed(30L));
    when(snapshotStore.getReservedSnapshot(BACKUP_ID.checkpointId(), snapshotId))
        .thenReturn(CompletableActorFuture.completed(Optional.of(snapshot)));
    final var uploader = mock(SnapshotUploader.class);
    final var manifest =
        new SnapshotManifest(
            snapshotId, 30, 1, 30, 30, 30, 30, Optional.of(HISTORY_ID), T0, List.of());
    when(uploader.uploadNow(snapshot)).thenReturn(CompletableFuture.completedFuture(manifest));
    final var store =
        new ForwardingObjectStore(objectStore) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            final boolean missing =
                switch (dependency) {
                  case "history" -> keys.contains(LOG_ID.historyManifestKey(HISTORY_ID));
                  case "snapshot" -> keys.contains(LOG_ID.snapshotManifestKey(snapshotId));
                  default -> keys.stream().anyMatch(key -> key.endsWith(".seg"));
                };
            if (missing) {
              throw new IllegalStateException("unreplicated " + dependency);
            }
          }
        };
    final var service =
        service(
            () -> coordinator(store, position -> committed(50L), Runnable::run, uploader), true);
    final var backup = inProgressBackup(10L, 40L);
    when(backup.backupDescriptor())
        .thenReturn(
            new BackupDescriptorImpl(
                Optional.of(snapshotId),
                OptionalLong.of(10L),
                40L,
                1,
                "8.11.0",
                T0,
                CheckpointType.MANUAL_BACKUP));

    // when
    final var result = service.takeBackup(backup, new TestConcurrencyControl());

    // then
    assertThatThrownBy(result::join).hasRootCauseMessage("unreplicated " + dependency);
    verify(backupStore).markFailedIfInProgress(eq(BACKUP_ID), any());
    verify(backupStore, never()).completeInProgress(any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldKeepLegacyLayoutForCheckpointCarryingReservedSnapshot() {
    // given - the checkpoint reservation chose the legacy layout before the gate opened
    final var coordinatorRequested = new AtomicBoolean();
    final var service =
        service(
            () -> {
              coordinatorRequested.set(true);
              return null;
            });
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(BACKUP_ID);
    when(inProgress.backupDescriptor())
        .thenReturn(
            new BackupDescriptorImpl(
                Optional.of("30-1-25-20-0"),
                OptionalLong.of(10L),
                40L,
                1,
                "8.11.0",
                T0,
                CheckpointType.SCHEDULED_BACKUP));
    when(inProgress.reserveSnapshot())
        .thenReturn(
            CompletableActorFuture.completedExceptionally(new IllegalStateException("stop")));

    // when
    service.takeBackup(inProgress, new TestConcurrencyControl());

    // then - the reserved snapshot is used by the legacy backup, not bypassed by streaming
    verify(inProgress).reserveSnapshot();
    assertThat(coordinatorRequested).isFalse();
    verify(backupStore, never()).saveInProgress(any());
  }

  @Test
  void shouldNotMarkBackupFailedWhenCoordinatorIsGoneBeforeCheckpointCommitIsProven() {
    // given - the leader tore down its log uploads after the format gate chose streaming backups
    final var service = service(() -> null);

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - no FAILED manifest blocks a later attempt at a checkpoint lost in the failover
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore, never()).saveInProgress(any());
    assertNoManifestMarkedFailed();
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotMarkBackupFailedWhenCheckpointCommitProbeFails() {
    // given - probing whether the checkpoint was committed fails, so it may never be committed
    final var service =
        service(
            () ->
                coordinator(
                    position -> CompletableFuture.failedFuture(new IOException("probe failed"))));

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - no FAILED manifest blocks a later attempt at the backup after a failover
    assertThatThrownBy(future::join).hasRootCauseMessage("probe failed");
    verify(backupStore, never()).saveInProgress(any());
    assertNoManifestMarkedFailed();
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldMarkOnlyInProgressManifestFailedWhenPreparationFails() {
    // given - preparation fails because the cluster identity is not available, while the backup
    // may have been deleted after its IN_PROGRESS manifest was written
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            objectStore,
            new SnapshotArchive(objectStore),
            snapshotStore,
            Optional::empty,
            UploadProgress.empty(),
            () -> 10L,
            (target, replayStart) ->
                CompletableActorFuture.completed(UploadResult.Deferred.INSTANCE),
            null,
            Runnable::run);
    final var service = service(() -> coordinator);

    // when
    final var future = service.takeBackup(inProgressBackup(-1L, 10L), new TestConcurrencyControl());

    // then - only a manifest still in progress is marked failed, so a deleted one stays deleted
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).saveInProgress(any());
    verify(backupStore, never()).completeInProgress(any());
    verify(backupStore).markFailedIfInProgress(eq(BACKUP_ID), any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldMarkBackupFailedWhenInitialManifestWriteFails() {
    // given - the IN_PROGRESS write may have landed remotely even though its response failed
    when(backupStore.saveInProgress(any()))
        .thenReturn(CompletableFuture.failedFuture(new IOException("response lost")));
    final var service = service(() -> coordinator(position -> committed(50L)));

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - the manifest is marked FAILED instead of staying IN_PROGRESS without an owner, but
    // only if it still is: it may have been deleted, completed, or failed since it was written
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).markFailedIfInProgress(eq(BACKUP_ID), any());
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).completeInProgress(any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotMarkBackupFailedWhenAnotherAttemptCreatedTheManifest() {
    // given - another attempt created the manifest after this attempt listed no backup
    when(backupStore.saveInProgress(any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ManifestAlreadyExistsException(
                    BACKUP_ID, new IllegalStateException("exists"))));
    final var service = service(() -> coordinator(position -> committed(50L)));

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - this attempt fails, but leaves the other attempt's manifest untouched
    assertThatThrownBy(future::join).hasRootCauseMessage("exists");
    assertNoManifestMarkedFailed();
    verify(backupStore, never()).completeInProgress(any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotResurrectBackupDeletedWhileCompletionWasPrepared() {
    // given - the backup is deleted after its IN_PROGRESS manifest was written
    when(backupStore.completeInProgress(any()))
        .thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("Manifest does not exist.")));
    when(backupStore.getStatus(BACKUP_ID))
        .thenReturn(
            CompletableFuture.completedFuture(
                status(BACKUP_ID, Optional.empty(), BackupStatusCode.DOES_NOT_EXIST)));
    final var service = service(() -> coordinator(position -> committed(50L)));

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - only a manifest still in progress is marked failed, so the deleted one is not
    // recreated as FAILED
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).markFailedIfInProgress(eq(BACKUP_ID), any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldConfirmBackupWhoseManifestWasCompletedDespiteFailedCompletion() {
    // given - completing the manifest publishes it, but its response is lost
    givenCompletionPublishedButResponseLost();
    when(backupStore.awaitManifestReplication(BACKUP_ID))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var service = service(() -> coordinator(position -> committed(50L)));

    // when
    service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl()).join();

    // then - the completed backup is confirmed, so it enters the restorable backup ranges
    assertNoManifestMarkedFailed();
    final var confirmation = confirmation();
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(1L);
    assertThat(confirmation.getContiguousWithBackupPosition()).isEqualTo(10L);
  }

  @Test
  void shouldNotConfirmBackupWhoseCompletedManifestIsNotReplicatedDespiteFailedCompletion() {
    // given - the published manifest is not verified as replicated
    givenCompletionPublishedButResponseLost();
    when(backupStore.awaitManifestReplication(BACKUP_ID))
        .thenReturn(CompletableFuture.failedFuture(new IOException("not replicated")));
    final var service = service(() -> coordinator(position -> committed(50L)));

    // when
    final var future = service.takeBackup(inProgressBackup(10L, 40L), new TestConcurrencyControl());

    // then - the backup is not confirmed, so it never enters the restorable backup ranges
    assertThatThrownBy(future::join).hasRootCauseMessage("not replicated");
    assertNoManifestMarkedFailed();
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldReuseCompletedBackupTakenAtTheSameCheckpointAsNotContiguous() {
    // given - another broker completed the backup; its manifest does not record contiguity
    givenCompletedBackup(reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));
    when(backupStore.awaitManifestReplication(REUSED_ID))
        .thenReturn(CompletableFuture.completedFuture(null));

    // when - the attempt's descriptor only differs in what preparation fills in
    takeBackupReusing(attemptDescriptor(100L, CheckpointType.SCHEDULED_BACKUP)).join();

    // then - confirmed as not contiguous, so no boundary check merges ranges across a gap
    verify(backupStore).awaitManifestReplication(REUSED_ID);
    final var confirmation = confirmation();
    assertThat(confirmation.getCheckpointTimestamp()).isEqualTo(T0.toEpochMilli());
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(35L);
    assertThat(confirmation.getContiguousWithBackupPosition())
        .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
  }

  @Test
  void shouldNotConfirmReusedCompletedBackupWhoseManifestIsNotReplicated() {
    // given
    givenCompletedBackup(reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));
    when(backupStore.awaitManifestReplication(REUSED_ID))
        .thenReturn(CompletableFuture.failedFuture(new IOException("not replicated")));

    // when
    final var future = takeBackupReusing(attemptDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // then - the backup is not confirmed, so it never enters the restorable backup ranges
    assertThatThrownBy(future::join).hasRootCauseMessage("not replicated");
    assertNoManifestMarkedFailed();
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldKeepLegacyBoundaryCheckWhenReusingCompletedLegacyBackup() {
    // given - an existing COMPLETED legacy backup without a history
    final var legacy =
        new BackupDescriptorImpl(
            Optional.of("50-1-40-35-38"),
            OptionalLong.of(35L),
            100L,
            1,
            "8.10.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP);
    givenCompletedBackup(legacy);
    when(backupStore.awaitManifestReplication(REUSED_ID))
        .thenReturn(CompletableFuture.completedFuture(null));

    // when
    takeBackupReusing(legacy).join();

    // then - its firstLogPosition boundary still decides whether it extends the range
    final var confirmation = confirmation();
    assertThat(confirmation.getFirstLogPosition()).isEqualTo(35L);
    assertThat(confirmation.getContiguousWithBackupPosition()).isEqualTo(-1L);
  }

  @Test
  void shouldRejectCompletedBackupTakenAtAnotherCheckpointPosition() {
    // given - a completed backup with this ID was taken at another checkpoint position, for
    // example before the partition was restored
    givenCompletedBackup(reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // when
    final var future = takeBackupReusing(attemptDescriptor(200L, CheckpointType.SCHEDULED_BACKUP));

    // then - its manifest is not confirmed for this checkpoint
    assertRejectedAsCompleted(future);
  }

  @Test
  void shouldRejectCompletedBackupTakenForAnotherCheckpointType() {
    // given
    givenCompletedBackup(reusableDescriptor(100L, CheckpointType.MANUAL_BACKUP));

    // when
    final var future = takeBackupReusing(attemptDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // then
    assertRejectedAsCompleted(future);
  }

  @Test
  void shouldRejectCompletedBackupWithoutDescriptor() {
    // given
    when(backupStore.list(any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(status(REUSED_ID, Optional.empty(), BackupStatusCode.COMPLETED))));

    // when
    final var future = takeBackupReusing(attemptDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // then
    assertRejectedAsCompleted(future);
  }

  @Test
  void shouldAwaitPreparationWorkerExitOnCloseAfterInitialManifestWriteFails() throws Exception {
    // given - the worker blocks in the replication wait, ignoring interrupts
    final var workerEntered = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var inProgressSave = new CompletableFuture<Void>();
    when(backupStore.saveInProgress(any())).thenReturn(inProgressSave);
    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          coordinator(
              blockingReplication(workerEntered, allowWorkerExit),
              position -> committed(50L),
              workerExecutor);
      final var service = service(() -> coordinator);
      final var cc = new TestConcurrencyControl();
      final var backup = service.takeBackup(inProgressBackup(-1L, 40L), cc);
      assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();

      // when - the initial manifest write fails while the worker still runs
      inProgressSave.completeExceptionally(new IOException("response lost"));
      final var closeFuture = service.closeAsync(cc);

      // then - the failure is reported promptly, but close waits for the worker to exit
      assertThat(backup.isCompletedExceptionally()).isTrue();
      verify(backupStore).markFailedIfInProgress(eq(BACKUP_ID), any());
      assertThat(closeFuture.isDone()).isFalse();

      allowWorkerExit.countDown();
      assertThat(closeFuture).succeedsWithin(Duration.ofSeconds(5));
      verify(backupStore, never()).completeInProgress(any());
    } finally {
      allowWorkerExit.countDown();
      workerExecutor.shutdownNow();
    }
  }

  @Test
  void shouldFinishActorCloseWhenPreparationWorkerExitsAfterCloseStarted() throws Exception {
    // given - the worker blocks in the replication wait, ignoring interrupts
    final var workerEntered = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          coordinator(
              blockingReplication(workerEntered, allowWorkerExit),
              position -> committed(50L),
              workerExecutor);
      final var backupService =
          backupService(
              new StreamingBackupSupport(
                  BackupFormatGate.alwaysNewLayout(),
                  HISTORY,
                  () -> coordinator,
                  NOTHING_TO_CLOSE));
      actorScheduler.submitActor(backupService);
      actorScheduler.workUntilDone();
      backupService.takeBackup(2L, attemptDescriptor(40L, CheckpointType.MANUAL_BACKUP));
      actorScheduler.workUntilDone();
      assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();

      // when - the actor starts closing while the worker is still running
      final var closed = backupService.closeAsync();
      actorScheduler.workUntilDone();
      assertThat(closed.isDone()).isFalse();

      allowWorkerExit.countDown();
      // the worker task has returned once a task queued behind it on the same thread ran
      workerExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
      actorScheduler.workUntilDone();

      // then - the worker's exit is observed by the closing actor
      assertThat(closed.isDone()).isTrue();
      verify(snapshotStore).releaseAllReservations();
    } finally {
      allowWorkerExit.countDown();
      workerExecutor.shutdownNow();
    }
  }

  @Test
  void shouldFinishActorCloseOnlyOnceStreamingSupportIsClosed() {
    // given - the streaming support's background tasks are still running
    final var streamingSupportClosed = new CompletableFuture<Void>();
    final var backupService =
        backupService(
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(),
                HISTORY,
                () -> null,
                () -> streamingSupportClosed));
    actorScheduler.submitActor(backupService);
    actorScheduler.workUntilDone();

    // when
    final var closed = backupService.closeAsync();
    actorScheduler.workUntilDone();

    // then - the actor keeps closing until the background tasks have exited
    assertThat(closed.isDone()).isFalse();

    // when - the last background task exits on its own thread
    streamingSupportClosed.complete(null);
    actorScheduler.workUntilDone();

    // then
    assertThat(closed.isDone()).isTrue();
    verify(snapshotStore).releaseAllReservations();
  }

  private StreamingBackupCoordinator coordinator(final CommitAwaiter commitAwaiter) {
    return coordinator(objectStore, commitAwaiter, Runnable::run);
  }

  private StreamingBackupCoordinator coordinator(
      final ObjectStore store, final CommitAwaiter commitAwaiter, final Executor workerExecutor) {
    return coordinator(store, commitAwaiter, workerExecutor, null);
  }

  private StreamingBackupCoordinator coordinator(
      final ObjectStore store,
      final CommitAwaiter commitAwaiter,
      final Executor workerExecutor,
      final @Nullable SnapshotUploader uploader) {
    final var uploadProgress = mock(UploadProgress.class);
    when(uploadProgress.verified())
        .thenReturn(Optional.of(UploadedPosition.of(HISTORY_ID.toString(), 50L, 45L, true)));
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        store,
        new SnapshotArchive(store, InstantSource.fixed(T0)),
        snapshotStore,
        HISTORY,
        uploadProgress,
        commitAwaiter,
        (target, replayStart) ->
            CompletableActorFuture.completed(new UploadResult.UpToDate(50L, 10L)),
        uploader,
        workerExecutor);
  }

  private ObjectStore blockingReplication(
      final CountDownLatch entered, final CountDownLatch allowExit) {
    return new ForwardingObjectStore(objectStore) {
      @Override
      public void awaitReplication(final Collection<String> keys) {
        entered.countDown();
        while (allowExit.getCount() > 0) {
          try {
            allowExit.await();
          } catch (final InterruptedException ignored) {
            // keep blocking like an uninterruptible replication wait
          }
        }
      }
    };
  }

  private BackupServiceImpl service(
      final Supplier<@Nullable StreamingBackupCoordinator> coordinator) {
    return service(coordinator, false);
  }

  private BackupServiceImpl service(
      final Supplier<@Nullable StreamingBackupCoordinator> coordinator, final boolean onDemand) {
    return new BackupServiceImpl(
        backupStore,
        logStreamWriter,
        mock(DbBackupRangeState.class),
        mock(DbCheckpointMetadataState.class),
        PARTITION_ID,
        new SimpleMeterRegistry(),
        new TestConcurrencyControl(),
        new StreamingBackupSupport(
            BackupFormatGate.alwaysNewLayout(), onDemand, HISTORY, coordinator, NOTHING_TO_CLOSE));
  }

  private BackupService backupService(final StreamingBackupSupport streamingSupport) {
    return new BackupService(
        BrokerMemberId.from(null, 0),
        new PartitionId("raft", PARTITION_ID),
        backupStore,
        snapshotStore,
        tempDir,
        index -> CompletableFuture.completedFuture(null),
        new SimpleMeterRegistry(),
        logStreamWriter,
        mock(DbBackupRangeState.class),
        mock(DbCheckpointMetadataState.class),
        streamingSupport);
  }

  /** Makes the completion publish the prepared manifest, but fail as if its response was lost. */
  private void givenCompletionPublishedButResponseLost() {
    final var completed = new AtomicReference<Backup>();
    when(backupStore.completeInProgress(any()))
        .thenAnswer(
            invocation -> {
              completed.set(invocation.getArgument(0));
              return CompletableFuture.failedFuture(new IOException("response lost"));
            });
    when(backupStore.getStatus(BACKUP_ID))
        .thenAnswer(
            invocation ->
                CompletableFuture.completedFuture(
                    status(
                        BACKUP_ID,
                        Optional.of(completed.get().descriptor()),
                        BackupStatusCode.COMPLETED)));
  }

  private void givenCompletedBackup(final BackupDescriptorImpl descriptor) {
    when(backupStore.list(any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(status(REUSED_ID, Optional.of(descriptor), BackupStatusCode.COMPLETED))));
  }

  private ActorFuture<Void> takeBackupReusing(final BackupDescriptorImpl attempt) {
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(BACKUP_ID);
    when(inProgress.backupDescriptor()).thenReturn(attempt);
    return service(() -> null).takeBackup(inProgress, new TestConcurrencyControl());
  }

  private void assertRejectedAsCompleted(final ActorFuture<Void> future) {
    assertThatThrownBy(future::join).hasCauseInstanceOf(BackupAlreadyExistsException.class);
    verify(backupStore, never()).awaitManifestReplication(any());
    assertNoManifestMarkedFailed();
    verifyNoInteractions(logStreamWriter);
  }

  private void assertNoManifestMarkedFailed() {
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
  }

  private CheckpointRecord confirmation() {
    final var entry = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entry.capture());
    return (CheckpointRecord) entry.getValue().recordValue();
  }

  private static CompletableFuture<Long> committed(final long index) {
    return CompletableFuture.completedFuture(index);
  }

  private static InProgressBackup inProgressBackup(
      final long previousBackupPosition, final long checkpointPosition) {
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(BACKUP_ID);
    when(inProgress.backupDescriptor())
        .thenReturn(
            new BackupDescriptorImpl(
                Optional.empty(),
                OptionalLong.of(previousBackupPosition),
                checkpointPosition,
                1,
                "8.11.0",
                T0,
                CheckpointType.SCHEDULED_BACKUP));
    return inProgress;
  }

  /** A checkpoint's descriptor as a new attempt at {@link #BACKUP_ID} starts with it. */
  private static BackupDescriptorImpl attemptDescriptor(
      final long checkpointPosition, final CheckpointType checkpointType) {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.of(-1L),
        checkpointPosition,
        1,
        "8.11.0",
        T0,
        checkpointType);
  }

  /** A completed streaming backup's descriptor, as another broker wrote it. */
  private static BackupDescriptorImpl reusableDescriptor(
      final long checkpointPosition, final CheckpointType checkpointType) {
    return new BackupDescriptorImpl(
        Optional.of("50-1-40-35-38"),
        OptionalLong.of(35L),
        checkpointPosition,
        1,
        "8.11.0",
        T0,
        checkpointType,
        Optional.of(HISTORY_ID),
        Optional.of(LOG_ID.clusterId()),
        Optional.of(LOG_ID.tenantId()));
  }

  private static BackupStatusImpl status(
      final BackupIdentifierImpl backupId,
      final Optional<BackupDescriptor> descriptor,
      final BackupStatusCode statusCode) {
    return new BackupStatusImpl(
        backupId, descriptor, statusCode, Optional.empty(), Optional.of(T0), Optional.of(T0));
  }
}

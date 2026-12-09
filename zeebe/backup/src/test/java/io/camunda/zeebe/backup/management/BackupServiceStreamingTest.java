/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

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
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.TestPersistedSnapshot;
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
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.util.Either;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.agrona.ExpandableArrayBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

final class BackupServiceStreamingTest {

  private static final int PARTITION_ID = 1;
  private static final String CLUSTER_ID = "cluster-streaming";
  private static final String TENANT_ID = "tenant-a";
  private static final UUID HISTORY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final LogId LOG_ID = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo(CLUSTER_ID, TENANT_ID, HISTORY_ID, T0));
  private static final Supplier<CompletableFuture<Void>> NOTHING_TO_CLOSE =
      () -> CompletableFuture.completedFuture(null);
  private static final BackupIdentifierImpl REUSED_ID =
      new BackupIdentifierImpl(1, PARTITION_ID, 5L);

  @RegisterExtension
  final ControlledActorSchedulerExtension actorScheduler = new ControlledActorSchedulerExtension();

  @TempDir Path tempDir;

  @Test
  void shouldSaveLightweightManifestAndWriteContiguousConfirmationOnStreamingLayout()
      throws Exception {
    // given
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final var uploadProgress =
        new InMemoryUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 45L, true));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            objectStore,
            new SnapshotArchive(objectStore, InstantSource.fixed(T0)),
            snapshotStore,
            HISTORY,
            uploadProgress,
            () -> 50L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(50L)),
            null,
            Runnable::run);

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));

    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));

    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> coordinator, NOTHING_TO_CLOSE));

    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(new BackupIdentifierImpl(0, PARTITION_ID, 2L));
    when(inProgress.backupDescriptor())
        .thenReturn(
            new BackupDescriptorImpl(
                Optional.empty(),
                OptionalLong.of(10L),
                40L,
                1,
                "8.11.0",
                T0,
                CheckpointType.SCHEDULED_BACKUP));

    // when
    service.takeBackup(inProgress, new TestConcurrencyControl()).join();

    // then
    verify(inProgress, never()).reserveSnapshot();
    verify(inProgress, never()).findSegmentFiles();
    verify(inProgress, never()).findSnapshotFiles();

    final var backupCaptor = ArgumentCaptor.forClass(Backup.class);
    final InOrder inOrder = Mockito.inOrder(backupStore);
    inOrder.verify(backupStore).saveInProgress(any());
    inOrder.verify(backupStore).completeInProgress(backupCaptor.capture());
    final Backup saved = backupCaptor.getValue();
    assertThat(saved.snapshot().files()).isEmpty();
    assertThat(saved.segments().files()).isEmpty();
    assertThat(saved.descriptor().historyId()).contains(HISTORY_ID);
    assertThat(saved.descriptor().clusterId()).contains(CLUSTER_ID);
    assertThat(saved.descriptor().tenantId()).contains(TENANT_ID);

    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entryCaptor.capture());
    final var confirmRecord = (CheckpointRecord) entryCaptor.getValue().recordValue();
    assertThat(confirmRecord.getFirstLogPosition()).isEqualTo(1L);
    assertThat(confirmRecord.getContiguousWithBackupPosition()).isEqualTo(10L);
  }

  @Test
  void shouldMarkBackupFailedWithoutSavingWhenStreamingPrepareFails() {
    // given
    final var objectStore = new InMemoryObjectStore();
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            objectStore,
            new SnapshotArchive(objectStore),
            mock(PersistedSnapshotStore.class),
            Optional::empty,
            UploadProgress.empty(),
            () -> 10L,
            target -> CompletableActorFuture.completed(LogUploader.UploadResult.Deferred.INSTANCE),
            null,
            Runnable::run);

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.markFailedIfInProgress(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);

    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> coordinator, NOTHING_TO_CLOSE));

    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
    when(inProgress.backupDescriptor())
        .thenReturn(
            new BackupDescriptorImpl(
                Optional.empty(),
                OptionalLong.of(-1L),
                10L,
                1,
                "8.11.0",
                T0,
                CheckpointType.MANUAL_BACKUP));

    // when
    final var future = service.takeBackup(inProgress, new TestConcurrencyControl());

    // then
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).saveInProgress(any());
    verify(backupStore, never()).completeInProgress(any());
    verify(backupStore, never()).save(any());
    verify(backupStore).markFailedIfInProgress(eq(backupId), any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldConservativelyConfirmNonContiguousWhenReusingCompletedStreamingBackup() {
    // given - existing COMPLETED streaming backup, taken by another broker, has historyId present,
    // but contiguity is unknown
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 5L);
    final var existingId = new BackupIdentifierImpl(1, PARTITION_ID, 5L);
    final var existingDescriptor =
        new BackupDescriptorImpl(
            Optional.of("50-1-40-35-38"),
            OptionalLong.of(35L),
            100L,
            1,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(HISTORY_ID),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID));
    final var existingStatus =
        new BackupStatusImpl(
            existingId,
            Optional.of(existingDescriptor),
            BackupStatusCode.COMPLETED,
            Optional.empty(),
            Optional.of(T0),
            Optional.of(T0));

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any()))
        .thenReturn(CompletableFuture.completedFuture(List.of(existingStatus)));
    when(backupStore.awaitManifestReplication(any()))
        .thenReturn(CompletableFuture.failedFuture(new IOException("not this manifest")));
    when(backupStore.awaitManifestReplication(existingId))
        .thenReturn(CompletableFuture.completedFuture(null));

    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));

    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> null, NOTHING_TO_CLOSE));

    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
    when(inProgress.backupDescriptor()).thenReturn(existingDescriptor);

    // when
    service.takeBackup(inProgress, new TestConcurrencyControl()).join();

    // then - reports the log as not contiguous, so no legacy boundary check merges across a gap
    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entryCaptor.capture());
    final var confirmRecord = (CheckpointRecord) entryCaptor.getValue().recordValue();
    assertThat(confirmRecord.getFirstLogPosition()).isEqualTo(35L);
    assertThat(confirmRecord.getContiguousWithBackupPosition())
        .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
  }

  @Test
  void shouldNotConfirmReusedCompletedBackupWhoseManifestIsNotReplicated() {
    // given - an existing COMPLETED streaming backup whose manifest is not verified as replicated
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 5L);
    final var existingId = new BackupIdentifierImpl(1, PARTITION_ID, 5L);
    final var existingDescriptor =
        new BackupDescriptorImpl(
            Optional.of("50-1-40-35-38"),
            OptionalLong.of(35L),
            100L,
            1,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(HISTORY_ID),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID));
    final var existingStatus =
        new BackupStatusImpl(
            existingId,
            Optional.of(existingDescriptor),
            BackupStatusCode.COMPLETED,
            Optional.empty(),
            Optional.of(T0),
            Optional.of(T0));
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any()))
        .thenReturn(CompletableFuture.completedFuture(List.of(existingStatus)));
    when(backupStore.awaitManifestReplication(existingId))
        .thenReturn(CompletableFuture.failedFuture(new IOException("not replicated")));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> null, NOTHING_TO_CLOSE));
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
    when(inProgress.backupDescriptor()).thenReturn(existingDescriptor);

    // when
    final var future = service.takeBackup(inProgress, new TestConcurrencyControl());

    // then - the backup is not confirmed, so it never enters the restorable backup ranges
    assertThat(future.isCompletedExceptionally()).isTrue();
    assertThatThrownBy(future::join).hasRootCauseMessage("not replicated");
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldKeepLegacyBoundaryCheckWhenReusingCompletedLegacyBackup() {
    // given - an existing COMPLETED legacy backup without a history
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 5L);
    final var existingDescriptor =
        new BackupDescriptorImpl(
            Optional.of("50-1-40-35-38"),
            OptionalLong.of(35L),
            100L,
            1,
            "8.10.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP);
    final var existingStatus =
        new BackupStatusImpl(
            backupId,
            Optional.of(existingDescriptor),
            BackupStatusCode.COMPLETED,
            Optional.empty(),
            Optional.of(T0),
            Optional.of(T0));
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any()))
        .thenReturn(CompletableFuture.completedFuture(List.of(existingStatus)));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> null, NOTHING_TO_CLOSE));
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
    when(inProgress.backupDescriptor()).thenReturn(existingDescriptor);

    // when
    service.takeBackup(inProgress, new TestConcurrencyControl()).join();

    // then - its firstLogPosition boundary still decides whether it extends the range
    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entryCaptor.capture());
    final var confirmRecord = (CheckpointRecord) entryCaptor.getValue().recordValue();
    assertThat(confirmRecord.getFirstLogPosition()).isEqualTo(35L);
    assertThat(confirmRecord.getContiguousWithBackupPosition()).isEqualTo(-1L);
  }

  @Test
  void shouldReuseCompletedBackupTakenAtTheSameCheckpoint() {
    // given - the attempt's descriptor only differs in what preparation fills in
    final var backupStore =
        storeWithCompletedBackup(reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var attempt =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            100L,
            1,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP);

    // when
    final var future = takeBackupReusing(backupStore, logStreamWriter, attempt);

    // then
    future.join();
    verify(backupStore).awaitManifestReplication(REUSED_ID);
    verify(logStreamWriter).tryWrite(any(), any(LogAppendEntry.class));
  }

  @Test
  void shouldRejectCompletedBackupTakenAtAnotherCheckpointPosition() {
    // given - a completed backup with this ID was taken at another checkpoint position, for
    // example before the partition was restored
    final var backupStore =
        storeWithCompletedBackup(reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));
    final var logStreamWriter = mock(LogStreamWriter.class);

    // when
    final var future =
        takeBackupReusing(
            backupStore,
            logStreamWriter,
            reusableDescriptor(200L, CheckpointType.SCHEDULED_BACKUP));

    // then - its manifest is not confirmed for this checkpoint
    assertRejectedAsCompleted(future, backupStore, logStreamWriter);
  }

  @Test
  void shouldRejectCompletedBackupTakenForAnotherCheckpointType() {
    // given
    final var backupStore =
        storeWithCompletedBackup(reusableDescriptor(100L, CheckpointType.MANUAL_BACKUP));
    final var logStreamWriter = mock(LogStreamWriter.class);

    // when
    final var future =
        takeBackupReusing(
            backupStore,
            logStreamWriter,
            reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // then
    assertRejectedAsCompleted(future, backupStore, logStreamWriter);
  }

  @Test
  void shouldRejectCompletedBackupWithoutDescriptor() {
    // given
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(
                    new BackupStatusImpl(
                        REUSED_ID,
                        Optional.empty(),
                        BackupStatusCode.COMPLETED,
                        Optional.empty(),
                        Optional.of(T0),
                        Optional.of(T0)))));
    final var logStreamWriter = mock(LogStreamWriter.class);

    // when
    final var future =
        takeBackupReusing(
            backupStore,
            logStreamWriter,
            reusableDescriptor(100L, CheckpointType.SCHEDULED_BACKUP));

    // then
    assertRejectedAsCompleted(future, backupStore, logStreamWriter);
  }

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
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private static BackupStore storeWithCompletedBackup(final BackupDescriptorImpl descriptor) {
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                List.of(
                    new BackupStatusImpl(
                        REUSED_ID,
                        Optional.of(descriptor),
                        BackupStatusCode.COMPLETED,
                        Optional.empty(),
                        Optional.of(T0),
                        Optional.of(T0)))));
    when(backupStore.awaitManifestReplication(REUSED_ID))
        .thenReturn(CompletableFuture.completedFuture(null));
    return backupStore;
  }

  private static ActorFuture<Void> takeBackupReusing(
      final BackupStore backupStore,
      final LogStreamWriter logStreamWriter,
      final BackupDescriptorImpl attempt) {
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> null, NOTHING_TO_CLOSE));
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(new BackupIdentifierImpl(0, PARTITION_ID, 5L));
    when(inProgress.backupDescriptor()).thenReturn(attempt);
    return service.takeBackup(inProgress, new TestConcurrencyControl());
  }

  private static void assertRejectedAsCompleted(
      final ActorFuture<Void> future,
      final BackupStore backupStore,
      final LogStreamWriter logStreamWriter) {
    assertThat(future.isCompletedExceptionally()).isTrue();
    assertThatThrownBy(future::join).hasCauseInstanceOf(BackupAlreadyExistsException.class);
    verify(backupStore, never()).awaitManifestReplication(any());
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotMarkBackupFailedWhenCoordinatorIsGoneBeforeCheckpointCommitIsProven() {
    // given - the leader tore down its log uploads after the format gate chose streaming backups
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.markFailed(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(BackupStatusCode.FAILED));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(), HISTORY, () -> null, NOTHING_TO_CLOSE));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - no FAILED manifest blocks a later attempt at a checkpoint lost in the failover
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore, never()).saveInProgress(any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldAwaitStreamingPreparationWorkerExitBeforeCompletingCloseAsync() throws Exception {
    // given - worker blocks inside awaitReplication until released by test (ignoring interrupt)
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(backing, 1L, 50L);

    final var workerEntered = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var workerInterrupted = new CountDownLatch(1);
    final var blockingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            workerEntered.countDown();
            while (allowWorkerExit.getCount() > 0) {
              try {
                allowWorkerExit.await();
              } catch (final InterruptedException e) {
                workerInterrupted.countDown();
              }
            }
          }
        };

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              blockingStore,
              new SnapshotArchive(blockingStore, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new InMemoryUploadProgress(
                  UploadedPosition.of(HISTORY_ID.toString(), 50L, 45L, true)),
              () -> 50L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(50L)),
              null,
              workerExecutor);

      final var backupStore = mock(BackupStore.class);
      when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
      when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));

      final var cc = new TestConcurrencyControl();
      final var service =
          new BackupServiceImpl(
              backupStore,
              mock(LogStreamWriter.class),
              mock(DbBackupRangeState.class),
              mock(DbCheckpointMetadataState.class),
              PARTITION_ID,
              new SimpleMeterRegistry(),
              new TestConcurrencyControl(),
              new StreamingBackupSupport(
                  BackupFormatGate.alwaysNewLayout(),
                  HISTORY,
                  () -> coordinator,
                  NOTHING_TO_CLOSE));

      final var inProgress = mock(InProgressBackup.class);
      when(inProgress.id()).thenReturn(new BackupIdentifierImpl(0, PARTITION_ID, 2L));
      when(inProgress.backupDescriptor())
          .thenReturn(
              new BackupDescriptorImpl(
                  Optional.empty(),
                  OptionalLong.of(-1L),
                  40L,
                  1,
                  "8.11.0",
                  T0,
                  CheckpointType.MANUAL_BACKUP));

      service.takeBackup(inProgress, cc);
      assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();

      // when - closeAsync cancels and interrupts the worker, but must wait for worker exit
      final var closeFuture = service.closeAsync(cc);
      assertThat(workerInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(closeFuture.isDone()).isFalse();

      // then - once worker exits, closeAsync completes cleanly
      allowWorkerExit.countDown();
      closeFuture.join();
      verify(backupStore, never()).completeInProgress(any());
    } finally {
      allowWorkerExit.countDown();
      workerExecutor.shutdownNow();
    }
  }

  @Test
  void shouldMarkBackupFailedWhenInitialManifestWriteFails() throws Exception {
    // given - the IN_PROGRESS write may have landed remotely even though its response failed
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any()))
        .thenReturn(CompletableFuture.failedFuture(new IOException("response lost")));
    when(backupStore.markFailedIfInProgress(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service = streamingService(backupStore, logStreamWriter, coordinator);
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - the manifest is marked FAILED instead of staying IN_PROGRESS without an owner, but
    // only if it still is: it may have been deleted, completed, or failed since it was written
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).markFailedIfInProgress(eq(backupId), any());
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).getStatus(any());
    verify(backupStore, never()).completeInProgress(any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotMarkBackupFailedWhenCheckpointCommitProbeFails() throws Exception {
    // given - probing whether the checkpoint was committed fails, so it may never be committed
    final var objectStore = new InMemoryObjectStore();
    final var coordinator =
        immediateCoordinator(
            objectStore,
            position -> CompletableFuture.failedFuture(new IOException("probe failed")));

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.markFailed(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(BackupStatusCode.FAILED));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service = streamingService(backupStore, logStreamWriter, coordinator);
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - no FAILED manifest blocks a later attempt at the backup after a failover
    assertThat(future.isCompletedExceptionally()).isTrue();
    assertThatThrownBy(future::join).hasRootCauseMessage("probe failed");
    verify(backupStore, never()).saveInProgress(any());
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotMarkBackupFailedWhenAnotherAttemptCreatedTheManifest() throws Exception {
    // given - another attempt created the manifest after this attempt listed no backup
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var conflict =
        new ManifestAlreadyExistsException(backupId, new IllegalStateException("exists"));

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.failedFuture(conflict));
    when(backupStore.markFailed(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(BackupStatusCode.FAILED));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - this attempt fails, but leaves the other attempt's manifest untouched
    assertThat(future.isCompletedExceptionally()).isTrue();
    assertThatThrownBy(future::join).hasRootCauseMessage("exists");
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
    verify(backupStore, never()).completeInProgress(any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldAwaitFallbackUploadWorkerExitOnCloseAfterInitialManifestWriteFails() throws Exception {
    // given - the archive has no snapshot, so the worker uploads the local one and blocks in it
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(backing, 30L, 100L);
    final var workerEntered = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var blockingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            workerEntered.countDown();
            while (allowWorkerExit.getCount() > 0) {
              try {
                allowWorkerExit.await();
              } catch (final InterruptedException ignored) {
                // keep reading the reserved snapshot like an uninterruptible upload
              }
            }
            super.putFile(key, file);
          }
        };
    final var localSnapshot =
        TestPersistedSnapshot.builder(tempDir, "50-1-40-30-35", 50L, 1L)
            .positions(40L, 30L, 35L)
            .build();
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(localSnapshot)));

    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              blockingStore,
              new SnapshotArchive(blockingStore, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new InMemoryUploadProgress(
                  UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, true)),
              () -> 90L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
              null,
              workerExecutor);
      final var inProgressSave = new CompletableFuture<Void>();
      final var backupStore = mock(BackupStore.class);
      when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
      when(backupStore.saveInProgress(any())).thenReturn(inProgressSave);
      when(backupStore.markFailedIfInProgress(any(), any()))
          .thenReturn(CompletableFuture.completedFuture(null));
      final var service = streamingService(backupStore, mock(LogStreamWriter.class), coordinator);
      final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
      final var cc = new TestConcurrencyControl();
      final var backup = service.takeBackup(inProgressBackup(backupId, -1L, 80L), cc);
      assertThat(workerEntered.await(5, TimeUnit.SECONDS)).isTrue();

      // when - the initial manifest write fails while the worker still holds the reservation
      inProgressSave.completeExceptionally(new IOException("response lost"));
      final var closeFuture = service.closeAsync(cc);

      // then - the failure is reported promptly, but close waits for the worker to exit
      assertThat(backup.isCompletedExceptionally()).isTrue();
      verify(backupStore).markFailedIfInProgress(eq(backupId), any());
      assertThat(closeFuture.isDone()).isFalse();
      assertThat(localSnapshot.activeReservations()).isOne();

      allowWorkerExit.countDown();
      assertThat(closeFuture).succeedsWithin(Duration.ofSeconds(5));
      assertThat(localSnapshot.activeReservations()).isZero();
    } finally {
      allowWorkerExit.countDown();
      workerExecutor.shutdownNow();
    }
  }

  @Test
  void shouldNotResurrectBackupDeletedWhileCompletionWasPrepared() throws Exception {
    // given - the backup is deleted after its IN_PROGRESS manifest was written
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any()))
        .thenReturn(
            CompletableFuture.failedFuture(new IllegalStateException("Manifest does not exist.")));
    when(backupStore.getStatus(backupId))
        .thenReturn(
            CompletableFuture.completedFuture(status(backupId, BackupStatusCode.DOES_NOT_EXIST)));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - the rejected completion fails the backup, and only a manifest still in progress is
    // marked as failed, so the deleted one is not recreated as FAILED
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).markFailedIfInProgress(eq(backupId), any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldNotResurrectBackupDeletedWhilePreparationFailed() {
    // given - the IN_PROGRESS manifest is written, then the backup is deleted while preparation
    // fails because the cluster identity is not available
    final var objectStore = new InMemoryObjectStore();
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            objectStore,
            new SnapshotArchive(objectStore),
            mock(PersistedSnapshotStore.class),
            Optional::empty,
            UploadProgress.empty(),
            () -> 10L,
            target -> CompletableActorFuture.completed(LogUploader.UploadResult.Deferred.INSTANCE),
            null,
            Runnable::run);
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    final var logStreamWriter = mock(LogStreamWriter.class);
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, -1L, 10L), new TestConcurrencyControl());

    // then - the failed preparation fails the backup, and only a manifest still in progress is
    // marked as failed, so the deleted one is not recreated as FAILED
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).saveInProgress(any());
    verify(backupStore).markFailedIfInProgress(eq(backupId), any());
    verify(backupStore, never()).markFailed(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldConfirmBackupWhoseManifestWasCompletedDespiteFailedCompletion() throws Exception {
    // given - completing the manifest publishes it, but its response is lost
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var completed = new AtomicReference<Backup>();
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any()))
        .thenAnswer(
            invocation -> {
              completed.set(invocation.getArgument(0));
              return CompletableFuture.failedFuture(new IOException("response lost"));
            });
    when(backupStore.getStatus(backupId))
        .thenAnswer(
            invocation ->
                CompletableFuture.completedFuture(
                    new BackupStatusImpl(
                        backupId,
                        Optional.of(completed.get().descriptor()),
                        BackupStatusCode.COMPLETED,
                        Optional.empty(),
                        Optional.of(T0),
                        Optional.of(T0))));
    when(backupStore.awaitManifestReplication(backupId))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - the completed backup is confirmed, so it enters the restorable backup ranges
    future.join();
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entryCaptor.capture());
    final var confirmRecord = (CheckpointRecord) entryCaptor.getValue().recordValue();
    assertThat(confirmRecord.getFirstLogPosition()).isEqualTo(1L);
    assertThat(confirmRecord.getContiguousWithBackupPosition()).isEqualTo(10L);
  }

  @Test
  void shouldNotConfirmBackupWhoseCompletedManifestIsNotReplicatedDespiteFailedCompletion()
      throws Exception {
    // given - completing the manifest publishes it, but its response is lost, and the published
    // manifest is not verified as replicated
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var completed = new AtomicReference<Backup>();
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any()))
        .thenAnswer(
            invocation -> {
              completed.set(invocation.getArgument(0));
              return CompletableFuture.failedFuture(new IOException("response lost"));
            });
    when(backupStore.getStatus(backupId))
        .thenAnswer(
            invocation ->
                CompletableFuture.completedFuture(
                    new BackupStatusImpl(
                        backupId,
                        Optional.of(completed.get().descriptor()),
                        BackupStatusCode.COMPLETED,
                        Optional.empty(),
                        Optional.of(T0),
                        Optional.of(T0))));
    when(backupStore.awaitManifestReplication(backupId))
        .thenReturn(CompletableFuture.failedFuture(new IOException("not replicated")));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - the backup is not confirmed, so it never enters the restorable backup ranges
    assertThat(future.isCompletedExceptionally()).isTrue();
    assertThatThrownBy(future::join).hasRootCauseMessage("not replicated");
    verify(backupStore, never()).markFailed(any(), any());
    verify(backupStore, never()).markFailedIfInProgress(any(), any());
    verifyNoInteractions(logStreamWriter);
  }

  @Test
  void shouldMarkBackupFailedWhenCompletionFailsWhileManifestIsStillInProgress() throws Exception {
    // given
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any()))
        .thenReturn(CompletableFuture.failedFuture(new IOException("connection reset")));
    when(backupStore.getStatus(backupId))
        .thenReturn(
            CompletableFuture.completedFuture(status(backupId, BackupStatusCode.IN_PROGRESS)));
    when(backupStore.markFailedIfInProgress(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var service = streamingService(backupStore, mock(LogStreamWriter.class), coordinator);

    // when
    final var future =
        service.takeBackup(inProgressBackup(backupId, 10L, 40L), new TestConcurrencyControl());

    // then - a manifest reported in progress may be completed and still replicating, so it is
    // only marked as failed if the stored manifest is still in progress
    assertThat(future.isCompletedExceptionally()).isTrue();
    verify(backupStore).markFailedIfInProgress(eq(backupId), any());
    verify(backupStore, never()).markFailed(any(), any());
  }

  @Test
  void shouldSaveInitialManifestWithoutPreviousBackupPositionAsFirstLogPosition() throws Exception {
    // given - the checkpoint descriptor carries the previous backup's checkpoint position 10
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var coordinator = immediateCoordinator(objectStore, position -> completedCommit(50L));
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when
    service
        .takeBackup(
            inProgressBackup(new BackupIdentifierImpl(0, PARTITION_ID, 2L), 10L, 40L),
            new TestConcurrencyControl())
        .join();

    // then - the IN_PROGRESS manifest does not expose the previous backup's position
    final var initialCaptor = ArgumentCaptor.forClass(Backup.class);
    verify(backupStore).saveInProgress(initialCaptor.capture());
    assertThat(initialCaptor.getValue().descriptor().firstLogPosition()).isEmpty();
    assertThat(initialCaptor.getValue().descriptor().checkpointPosition()).isEqualTo(40L);

    // then - preparation still proved continuity from the previous backup's position
    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(), entryCaptor.capture());
    final var confirmRecord = (CheckpointRecord) entryCaptor.getValue().recordValue();
    assertThat(confirmRecord.getContiguousWithBackupPosition()).isEqualTo(10L);
  }

  @Test
  void shouldKeepLegacyLayoutForCheckpointCarryingReservedSnapshot() {
    // given - the checkpoint reservation chose the legacy layout before the gate opened
    final var coordinatorRequested = new AtomicBoolean();
    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.markFailed(any(), any()))
        .thenReturn(CompletableFuture.completedFuture(BackupStatusCode.FAILED));
    final var service =
        new BackupServiceImpl(
            backupStore,
            mock(LogStreamWriter.class),
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
            PARTITION_ID,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(),
            new StreamingBackupSupport(
                BackupFormatGate.alwaysNewLayout(),
                HISTORY,
                () -> {
                  coordinatorRequested.set(true);
                  return null;
                },
                NOTHING_TO_CLOSE));
    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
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
  void shouldWriteInProgressManifestOnlyAfterCheckpointCommits() throws Exception {
    // given
    final var objectStore = new InMemoryObjectStore();
    objectStore.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(objectStore, 1L, 50L);
    final var commit = new CompletableFuture<Long>();
    final var coordinator = immediateCoordinator(objectStore, position -> commit);

    final var backupStore = mock(BackupStore.class);
    when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(backupStore.completeInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
    final var logStreamWriter = mock(LogStreamWriter.class);
    when(logStreamWriter.tryWrite(any(), any(LogAppendEntry.class))).thenReturn(Either.right(100L));
    final var service = streamingService(backupStore, logStreamWriter, coordinator);

    // when - the checkpoint is not committed yet
    final var future =
        service.takeBackup(
            inProgressBackup(new BackupIdentifierImpl(0, PARTITION_ID, 2L), 10L, 40L),
            new TestConcurrencyControl());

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

  @Test
  void shouldFinishActorCloseWhenPreparationWorkerExitsAfterCloseStarted() throws Exception {
    // given - worker blocks inside awaitReplication until released by test (ignoring interrupt)
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(backing, 1L, 50L);
    final var workerEntered = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var blockingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            workerEntered.countDown();
            while (allowWorkerExit.getCount() > 0) {
              try {
                allowWorkerExit.await();
              } catch (final InterruptedException ignored) {
                // keep blocking like an uninterruptible replication wait
              }
            }
          }
        };
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              blockingStore,
              new SnapshotArchive(blockingStore, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new InMemoryUploadProgress(
                  UploadedPosition.of(HISTORY_ID.toString(), 50L, 45L, true)),
              () -> 50L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(50L)),
              null,
              workerExecutor);
      final var backupStore = mock(BackupStore.class);
      when(backupStore.list(any())).thenReturn(CompletableFuture.completedFuture(List.of()));
      when(backupStore.saveInProgress(any())).thenReturn(CompletableFuture.completedFuture(null));
      final var backupService =
          new BackupService(
              BrokerMemberId.from(null, 0),
              new PartitionId("raft", PARTITION_ID),
              backupStore,
              snapshotStore,
              tempDir,
              index -> CompletableFuture.completedFuture(null),
              new SimpleMeterRegistry(),
              mock(LogStreamWriter.class),
              mock(DbBackupRangeState.class),
              mock(DbCheckpointMetadataState.class),
              new StreamingBackupSupport(
                  BackupFormatGate.alwaysNewLayout(),
                  HISTORY,
                  () -> coordinator,
                  NOTHING_TO_CLOSE));
      actorScheduler.submitActor(backupService);
      actorScheduler.workUntilDone();
      backupService.takeBackup(
          2L,
          new BackupDescriptorImpl(
              Optional.empty(),
              OptionalLong.of(-1L),
              40L,
              1,
              "8.11.0",
              T0,
              CheckpointType.MANUAL_BACKUP));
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
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    final var backupService =
        new BackupService(
            BrokerMemberId.from(null, 0),
            new PartitionId("raft", PARTITION_ID),
            mock(BackupStore.class),
            snapshotStore,
            tempDir,
            index -> CompletableFuture.completedFuture(null),
            new SimpleMeterRegistry(),
            mock(LogStreamWriter.class),
            mock(DbBackupRangeState.class),
            mock(DbCheckpointMetadataState.class),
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

  @Test
  void shouldStampClusterAndTenantIdAndContiguousFlagInSyncedBackupMetadata() throws Exception {
    // given
    final var backupStore = mock(BackupStore.class);
    final var contentCaptor = ArgumentCaptor.forClass(byte[].class);
    when(backupStore.storeBackupMetadata(eq(PARTITION_ID), contentCaptor.capture()))
        .thenReturn(CompletableFuture.completedFuture(null));
    final var syncer =
        new BackupMetadataSyncer(
            PARTITION_ID,
            backupStore,
            new SimpleMeterRegistry(),
            HISTORY,
            new TestConcurrencyControl());

    final var cp1 = new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 1L, 1_000L, 100L, 1L, false);
    final var cp2 = new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 2L, 2_000L, 500L, 400L, true);

    // when
    syncer.store(new BackupMetadataSnapshot(1, List.of(cp1, cp2), List.of())).join();

    // then
    final BackupMetadata metadata =
        BackupMetadataSyncer.MAPPER.readValue(contentCaptor.getValue(), BackupMetadata.class);
    assertThat(metadata.clusterId()).contains(CLUSTER_ID);
    assertThat(metadata.tenantId()).contains(TENANT_ID);
    assertThat(metadata.checkpoints()).hasSize(2);
    assertThat(metadata.checkpoints().get(0).contiguous()).isEmpty();
    assertThat(metadata.checkpoints().get(0).isExplicitlyContiguous()).isFalse();
    assertThat(metadata.checkpoints().get(1).contiguous()).contains(true);
    assertThat(metadata.checkpoints().get(1).isExplicitlyContiguous()).isTrue();
  }

  private StreamingBackupCoordinator immediateCoordinator(
      final InMemoryObjectStore objectStore,
      final StreamingBackupCoordinator.CommitAwaiter commitAwaiter) {
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        objectStore,
        new SnapshotArchive(objectStore, InstantSource.fixed(T0)),
        snapshotStore,
        HISTORY,
        new InMemoryUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 45L, true)),
        commitAwaiter,
        target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(50L)),
        null,
        Runnable::run);
  }

  private static CompletableFuture<Long> completedCommit(final long index) {
    return CompletableFuture.completedFuture(index);
  }

  private static BackupServiceImpl streamingService(
      final BackupStore backupStore,
      final LogStreamWriter logStreamWriter,
      final StreamingBackupCoordinator coordinator) {
    return new BackupServiceImpl(
        backupStore,
        logStreamWriter,
        mock(DbBackupRangeState.class),
        mock(DbCheckpointMetadataState.class),
        PARTITION_ID,
        new SimpleMeterRegistry(),
        new TestConcurrencyControl(),
        new StreamingBackupSupport(
            BackupFormatGate.alwaysNewLayout(), HISTORY, () -> coordinator, NOTHING_TO_CLOSE));
  }

  private static BackupStatusImpl status(
      final BackupIdentifierImpl backupId, final BackupStatusCode statusCode) {
    return new BackupStatusImpl(
        backupId,
        Optional.empty(),
        statusCode,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static InProgressBackup inProgressBackup(
      final BackupIdentifierImpl backupId,
      final long previousBackupPosition,
      final long checkpointPosition) {
    final var inProgress = mock(InProgressBackup.class);
    when(inProgress.id()).thenReturn(backupId);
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

  private void putDummySegment(
      final InMemoryObjectStore store, final long firstIndex, final long lastIndex)
      throws IOException {
    final var baos = new ByteArrayOutputStream();
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(EntryType.InitialEntry);
    final byte[] initialEntry = new byte[header.encodedLength() + raft.encodedLength()];
    buffer.getBytes(0, initialEntry);
    try (final var writer = BackupSegmentWriter.open(baos, LOG_ID, HISTORY_ID)) {
      for (long idx = firstIndex; idx <= lastIndex; idx++) {
        writer.append(BackupSegmentEntry.create(idx, -1L, initialEntry));
      }
      writer.finish();
    }
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, lastIndex).key(), baos.toByteArray());
  }

  private static final class InMemoryUploadProgress implements UploadProgress {
    private UploadedPosition current;

    private InMemoryUploadProgress(final UploadedPosition initial) {
      current = initial;
    }

    @Override
    public Optional<UploadedPosition> current() {
      return Optional.ofNullable(current);
    }

    @Override
    public boolean advance(final UploadedPosition progress) {
      current = progress;
      return true;
    }

    @Override
    public void reset(final UploadedPosition progress) {
      current = progress;
    }

    @Override
    public long clearedAtPosition() {
      return NO_CLEAR_POSITION;
    }

    @Override
    public void clearAt(final long clearPosition) {
      current = null;
    }

    @Override
    public void applyReplicated(final UploadedPosition progress, final long clearedAtPosition) {
      current = progress;
    }
  }
}

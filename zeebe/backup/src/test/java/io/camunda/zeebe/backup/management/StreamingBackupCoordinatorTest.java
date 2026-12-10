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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.processing.CheckpointBackupConfirmedApplier;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploadMetrics;
import io.camunda.zeebe.backup.upload.SnapshotUploadPolicy;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.TestPersistedSnapshot;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotCopyUtil;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class StreamingBackupCoordinatorTest {

  private static final int PARTITION_ID = 1;
  private static final String CLUSTER_ID = "cluster-alpha";
  private static final String TENANT_ID = "default";
  private static final UUID HISTORY_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final UUID OTHER_HISTORY_ID =
      UUID.fromString("66666666-7777-8888-9999-000000000000");
  private static final LogId LOG_ID = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo(CLUSTER_ID, TENANT_ID, HISTORY_ID, T0));

  @TempDir Path tempDir;

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(1, 1, null);

  @Test
  void shouldPrepareLightweightManifestReusingArchivedSnapshotAndAwaitingReplication()
      throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final List<String> awaitedKeys = new ArrayList<>();
    final ObjectStore spyStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaitedKeys.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var archive = new SnapshotArchive(spyStore, InstantSource.fixed(T0));
    final var snapshot = createSnapshot("50-1-40-35-38", 50L, 1L, 40L, 35L, 38L);
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    final String historyKey = LOG_ID.historyManifestKey(HISTORY_ID);
    backing.put(historyKey, "{}".getBytes(StandardCharsets.UTF_8));
    final String segBeforePrevBackup = putApplicationSegment(backing, 1L, 20L, 1L);
    final String segEndingAtPrevBackup = putApplicationSegment(backing, 21L, 25L, 21L);
    final String segIntervening = putApplicationSegment(backing, 26L, 40L, 26L);
    final String segAtSnap = putApplicationSegment(backing, 41L, 70L, 41L);
    final String segCoveringCheckpoint = putApplicationSegment(backing, 71L, 120L, 71L);
    final String segPastCheckpoint = putApplicationSegment(backing, 121L, 200L, 121L);

    final var uploadProgress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            spyStore,
            archive,
            snapshotStore,
            HISTORY,
            uploadProgress,
            () -> 110L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(120L)),
            null,
            Runnable::run);

    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 2L);
    final var inputDescriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(25L),
            100L,
            3,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP);

    // when
    final PreparedBackup prepared = coordinator.prepare(backupId, inputDescriptor).join();

    // then
    verifyNoInteractions(snapshotStore);
    final Backup backup = prepared.backup();
    assertThat(backup.snapshot().files()).isEmpty();
    assertThat(backup.segments().files()).isEmpty();
    assertThat(backup.descriptor().snapshotId()).contains("50-1-40-35-38");
    assertThat(backup.descriptor().firstLogPosition()).hasValue(35L);
    assertThat(backup.descriptor().historyId()).contains(HISTORY_ID);
    assertThat(backup.descriptor().clusterId()).contains(CLUSTER_ID);
    assertThat(backup.descriptor().tenantId()).contains(TENANT_ID);
    assertThat(prepared.firstLogPosition()).isEqualTo(35L);
    assertThat(prepared.contiguous()).isTrue();

    // Segments from the previous backup's checkpoint record (pos 25) to the snapshot (index 50)
    // MUST be awaited too, while segments ending before it (pos < 25) or past the checkpoint are
    // skipped.
    assertThat(awaitedKeys)
        .contains(historyKey)
        .containsAll(
            SnapshotArchive.objectKeys(
                LOG_ID, archive.getManifest(LOG_ID, "50-1-40-35-38").orElseThrow()))
        .contains(segEndingAtPrevBackup, segIntervening, segAtSnap, segCoveringCheckpoint)
        .doesNotContain(segBeforePrevBackup, segPastCheckpoint);
  }

  @Test
  void shouldFallbackToUploadingLocalSnapshotWhenArchiveHasNone() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final List<String> awaitedKeys = new ArrayList<>();
    final ObjectStore spyStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaitedKeys.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var clock = InstantSource.fixed(T0);
    final var archive = new SnapshotArchive(spyStore, clock);
    final var registry = new SimpleMeterRegistry();
    final var snapshotMetrics = new SnapshotUploadMetrics(registry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            snapshotMetrics);

    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    // the uploaded log does not start at index 1, so a snapshot is required
    putApplicationSegment(backing, 30L, 100L, 30L);

    final var localSnap = createSnapshot("50-1-40-30-35", 50L, 1L, 40L, 30L, 35L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(localSnap)));

    final var uploadProgress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, true));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            spyStore,
            archive,
            snapshotStore,
            HISTORY,
            uploadProgress,
            () -> 90L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
            uploader,
            Runnable::run);

    final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 1L);
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            80L,
            1,
            "8.11.0",
            T0,
            CheckpointType.MANUAL_BACKUP);

    // when
    final PreparedBackup prepared = coordinator.prepare(backupId, descriptor).join();

    // then
    assertThat(archive.getManifest(LOG_ID, "50-1-40-30-35")).isPresent();
    assertThat(localSnap.activeReservations()).isZero();
    assertThat(uploader.latestUploaded()).isPresent();
    assertThat(snapshotMetrics.uploadedSnapshotCount()).isEqualTo(1.0);
    assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-40-30-35");
    assertThat(prepared.firstLogPosition()).isEqualTo(30L);
    assertThat(prepared.contiguous()).isFalse();
    assertThat(awaitedKeys).contains(LOG_ID.snapshotManifestKey("50-1-40-30-35"));
    registry.close();
  }

  @Test
  void shouldSucceedWithoutSnapshotWhenPartitionHasNoSnapshotsYet() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(store, 1L, 25L);

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final var uploadProgress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 25L, 20L, true));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            snapshotStore,
            HISTORY,
            uploadProgress,
            () -> 25L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(25L)),
            null,
            Runnable::run);

    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            20L,
            1,
            "8.11.0",
            T0,
            CheckpointType.MANUAL_BACKUP);

    // when
    final PreparedBackup prepared =
        coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor).join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).isEmpty();
    assertThat(prepared.firstLogPosition()).isEqualTo(1L);
    assertThat(prepared.backup().snapshot().files()).isEmpty();
    assertThat(prepared.backup().segments().files()).isEmpty();
  }

  @Test
  void shouldFailWhenUploadIsDeferredBecauseClusterIdIsMissing() {
    // given
    final var store = new InMemoryObjectStore();
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            new SnapshotArchive(store),
            mock(PersistedSnapshotStore.class),
            Optional::empty,
            UploadProgress.empty(),
            () -> 10L,
            target -> CompletableActorFuture.completed(LogUploader.UploadResult.Deferred.INSTANCE),
            null,
            Runnable::run);
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            10L,
            1,
            "8.11.0",
            T0,
            CheckpointType.MANUAL_BACKUP);

    // when / then
    assertThatThrownBy(
            () ->
                coordinator
                    .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor)
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cluster identity");
  }

  @Test
  void shouldFailWhenAwaitReplicationThrows() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(backing, 1L, 30L);
    final ObjectStore failingReplication =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            throw new UncheckedIOException(new IOException("replication timed out"));
          }
        };
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            failingReplication,
            new SnapshotArchive(failingReplication),
            snapshotStore,
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 30L, 25L, true)),
            () -> 30L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(30L)),
            null,
            Runnable::run);
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            20L,
            1,
            "8.11.0",
            T0,
            CheckpointType.MANUAL_BACKUP);

    // when / then
    assertThatThrownBy(
            () ->
                coordinator
                    .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor)
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("replication timed out");
  }

  @Test
  void shouldFailWhenNoSnapshotPrecedesCheckpointAndSegmentsStartPastIndexOne() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(store, 50L, 100L);

    final var futureSnapshot = createSnapshot("90-1-85-80-82", 90L, 1L, 85L, 80L, 82L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(futureSnapshot)));

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            new SnapshotArchive(store),
            snapshotStore,
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, true)),
            () -> 100L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
            null,
            Runnable::run);
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(-1L),
            60L,
            1,
            "8.11.0",
            T0,
            CheckpointType.MANUAL_BACKUP);

    // when / then
    assertThatThrownBy(
            () ->
                coordinator
                    .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor)
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
  }

  @Test
  void shouldMarkContiguousFalseAfterUploadGap() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(store, 1L, 100L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            snapshotStore,
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, false)),
            () -> 100L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
            null,
            Runnable::run);
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(20L),
            80L,
            1,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP);

    // when
    final PreparedBackup prepared =
        coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor).join();

    // then
    assertThat(prepared.contiguous()).isFalse();
  }

  @Test
  void shouldComputeFirstLogPositionFromSnapshotBoundaries() {
    // given
    final var withExporters =
        new SnapshotManifest(
            "s1", 50L, 1L, 100L, 80L, 95L, 100L, Optional.of(HISTORY_ID), T0, List.of());
    final var withoutExporters =
        new SnapshotManifest(
            "s2", 50L, 1L, 100L, -1L, -1L, 100L, Optional.of(HISTORY_ID), T0, List.of());
    final var indexZeroUninitializedExporter =
        new SnapshotManifest(
            "s0", 0L, 1L, 100L, 0L, 0L, 100L, Optional.of(HISTORY_ID), T0, List.of());
    final var uninitializedExporter =
        new SnapshotManifest(
            "s3", 50L, 1L, 100L, 0L, 0L, 100L, Optional.of(HISTORY_ID), T0, List.of());

    // when / then
    assertThat(StreamingBackupCoordinator.computeFirstLogPosition(null)).isEqualTo(1L);
    assertThat(StreamingBackupCoordinator.computeFirstLogPosition(indexZeroUninitializedExporter))
        .isEqualTo(1L);
    assertThat(StreamingBackupCoordinator.computeFirstLogPosition(withExporters)).isEqualTo(80L);
    assertThat(StreamingBackupCoordinator.computeFirstLogPosition(withoutExporters))
        .isEqualTo(100L);
    assertThat(StreamingBackupCoordinator.computeFirstLogPosition(uninitializedExporter))
        .isEqualTo(1L);
  }

  @Test
  void shouldClaimLogFromIndexOneForSnapshotWithUninitializedExporter() throws Exception {
    // given - the snapshot at index 50 records no exported position, and the uploaded log is
    // complete from index 1
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 40L, 1L);
    putApplicationSegment(store, 41L, 120L, 41L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("50-1-100-0-0", 50L, 1L, 100L, 0L, 0L), Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true),
            115L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 110L))
            .join();

    // then - the backup claims the log from its first record, which the exporter still needs
    assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-100-0-0");
    assertThat(prepared.firstLogPosition()).isEqualTo(1L);
  }

  @Test
  void shouldSkipSnapshotWhoseLogTailHasGapAndSelectValidNewerSnapshot() throws Exception {
    // given - streaming enabled after legacy backup: segments start at index 100.
    // An archived snapshot at index 50 has a missing tail [51..99], while snapshot at index 110
    // has a complete tail [111..150]. The snapshot at index 145 is past the checkpoint.
    final var store = new InMemoryObjectStore();
    final var archive = spy(new SnapshotArchive(store, InstantSource.fixed(T0)));
    final var snapWithGap = createSnapshot("50-1-45-40-42", 50L, 1L, 45L, 40L, 42L);
    final var snapValid = createSnapshot("110-1-105-100-102", 110L, 1L, 105L, 100L, 102L);
    final var snapPastCheckpoint = createSnapshot("145-1-145-145-145", 145L, 1L, 145L, 145L, 145L);
    archive.uploadIfAbsent(LOG_ID, snapWithGap, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, snapValid, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, snapPastCheckpoint, Optional.of(HISTORY_ID));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 100L, 150L, 100L);

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 150L, 150L, true)),
            () -> 150L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(150L)),
            null,
            Runnable::run);

    // when
    final var prepared =
        coordinator
            .prepare(
                new BackupIdentifierImpl(0, PARTITION_ID, 2L),
                new BackupDescriptorImpl(
                    Optional.empty(),
                    OptionalLong.of(-1L),
                    140L,
                    1,
                    "8.11.0",
                    T0,
                    CheckpointType.MANUAL_BACKUP))
            .join();

    // then - picks valid snapshot 110 instead of broken snapshot 50, reading only the newest
    // eligible one instead of listing every archived snapshot
    assertThat(prepared.backup().descriptor().snapshotId()).contains("110-1-105-100-102");
    verify(archive, never()).listComplete(any());
  }

  @Test
  void shouldFailWhenOnlyAvailableSnapshotHasGapInUploadedLogTail() throws Exception {
    // given - only snapshot is at index 50, but uploaded segments start at index 100 (missing
    // 51..99)
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    final var snapWithGap = createSnapshot("50-1-45-40-42", 50L, 1L, 45L, 40L, 42L);
    archive.uploadIfAbsent(LOG_ID, snapWithGap, Optional.of(HISTORY_ID));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 100L, 150L, 100L);

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(snapWithGap)));

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            snapshotStore,
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 150L, 150L, true)),
            () -> 150L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(150L)),
            null,
            Runnable::run);

    // when / then
    assertThatThrownBy(
            () ->
                coordinator
                    .prepare(
                        new BackupIdentifierImpl(0, PARTITION_ID, 2L),
                        new BackupDescriptorImpl(
                            Optional.empty(),
                            OptionalLong.of(-1L),
                            140L,
                            1,
                            "8.11.0",
                            T0,
                            CheckpointType.MANUAL_BACKUP))
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
  }

  @Test
  void shouldRestoreContiguityOnSubsequentGapFreeBackupAfterEarlierUploadGap() throws Exception {
    // given - gap deleted indices 51..99 between backup 1 (pos 50) and backup 2 (pos 150),
    // leaving UploadProgress.contiguous == false. Then gap-free segments 151..250 follow for B3.
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 50L, 1L);
    // Gap at 51..99
    putApplicationSegment(store, 100L, 150L, 100L);
    final var snap2 = createSnapshot("110-1-110-110-110", 110L, 1L, 110L, 110L, 110L);
    archive.uploadIfAbsent(LOG_ID, snap2, Optional.of(HISTORY_ID));

    final var progress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 150L, 150L, false));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            progress,
            () -> progress.current().orElseThrow().index(),
            target ->
                CompletableActorFuture.completed(
                    new LogUploader.UploadResult.UpToDate(
                        progress.current().orElseThrow().index())),
            null,
            Runnable::run);

    // when - backup 2 spans the gap [51..99] after backup 1 (previousBackupPosition = 50)
    final var backup2 =
        coordinator
            .prepare(
                new BackupIdentifierImpl(0, PARTITION_ID, 2L),
                new BackupDescriptorImpl(
                    Optional.empty(),
                    OptionalLong.of(50L),
                    140L,
                    1,
                    "8.11.0",
                    T0,
                    CheckpointType.SCHEDULED_BACKUP))
            .join();

    // then - backup 2 starts a new range (not contiguous with backup 1)
    assertThat(backup2.contiguous()).isFalse();

    // when - gap-free uploads continue with a newer snapshot past backup 2's checkpoint (140),
    // even though UploadProgress still carries contiguous=false from the historical gap
    putApplicationSegment(store, 151L, 250L, 151L);
    final var snap3 = createSnapshot("200-1-200-200-200", 200L, 1L, 200L, 200L, 200L);
    archive.uploadIfAbsent(LOG_ID, snap3, Optional.of(HISTORY_ID));
    progress.advance(UploadedPosition.of(HISTORY_ID.toString(), 250L, 250L, false));

    final var backup3 =
        coordinator
            .prepare(
                new BackupIdentifierImpl(0, PARTITION_ID, 3L),
                new BackupDescriptorImpl(
                    Optional.empty(),
                    OptionalLong.of(140L),
                    240L,
                    1,
                    "8.11.0",
                    T0,
                    CheckpointType.SCHEDULED_BACKUP))
            .join();

    // then - backup 3 is provably contiguous with backup 2, and its first log position is the
    // first record of the retained segment that holds the snapshot's tail
    assertThat(backup3.contiguous()).isTrue();
    assertThat(backup3.contiguousWithBackupPosition()).isEqualTo(140L);
    assertThat(backup3.firstLogPosition()).isEqualTo(151L);
  }

  @Test
  void shouldAwaitCheckpointCommitBeforeFlushingLogUploader() throws Exception {
    // given - checkpoint at position 100 is not yet committed when prepare() starts
    final var store = new InMemoryObjectStore();
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 100L, 1L);

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));

    final var commitFuture = new CompletableFuture<Long>();
    final var flushedTarget = new AtomicLong(-1L);
    final var uploadProgress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 50L, true));

    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            new SnapshotArchive(store, InstantSource.fixed(T0)),
            snapshotStore,
            HISTORY,
            uploadProgress,
            pos -> commitFuture,
            target -> {
              flushedTarget.set(target);
              uploadProgress.advance(
                  UploadedPosition.of(HISTORY_ID.toString(), target, target, true));
              return CompletableActorFuture.completed(
                  new LogUploader.UploadResult.UpToDate(target));
            },
            null,
            Runnable::run);

    // when
    final var prepareFuture =
        coordinator.prepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 1L),
            new BackupDescriptorImpl(
                Optional.empty(),
                OptionalLong.of(-1L),
                100L,
                1,
                "8.11.0",
                T0,
                CheckpointType.MANUAL_BACKUP));

    // then - does not flush prematurely before commit arrives
    assertThat(prepareFuture.isDone()).isFalse();
    assertThat(flushedTarget.get()).isEqualTo(-1L);

    // when - Raft commits index 100 covering position 100
    commitFuture.complete(100L);
    final var prepared = prepareFuture.join();

    // then
    assertThat(flushedTarget.get()).isEqualTo(100L);
    assertThat(prepared.backup().descriptor().checkpointPosition()).isEqualTo(100L);
  }

  @Test
  void shouldCoalesceFallbackSnapshotUploadWithConcurrentBackgroundSnapshotUploader()
      throws Exception {
    // given - background SnapshotUploader and StreamingBackupCoordinator use distinct
    // SnapshotArchive instances over separate ForwardingObjectStore decorators on the same backing
    // store, mirroring MeteredObjectStore("snapshot-uploader") vs a traced, metered
    // "backup-service" view nested two decorators deep.
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    // the uploaded log does not start at index 1, so a snapshot is required
    putApplicationSegment(backing, 30L, 100L, 30L);

    final var uploadStarted = new CountDownLatch(1);
    final var allowUploadFinish = new CountDownLatch(1);
    final var sstPutCount = new AtomicInteger();

    final ObjectStore uploaderStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            if (key.endsWith(".sst")) {
              sstPutCount.incrementAndGet();
              uploadStarted.countDown();
              try {
                allowUploadFinish.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            super.putFile(key, file);
          }
        };
    final ObjectStore coordinatorStore =
        new ForwardingObjectStore(new ForwardingObjectStore(backing) {}) {
          @Override
          public void putFile(final String key, final Path file) {
            if (key.endsWith(".sst")) {
              sstPutCount.incrementAndGet();
            }
            super.putFile(key, file);
          }
        };

    final var localSnap = createSnapshot("50-1-40-30-35", 50L, 1L, 40L, 30L, 35L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(localSnap)));

    final ExecutorService bgPool = Executors.newSingleThreadExecutor();
    final var coordinatorWorker = new AtomicReference<Thread>();
    final ExecutorService coordPool =
        Executors.newSingleThreadExecutor(
            task -> {
              final var thread = new Thread(task, "coordinator-worker");
              coordinatorWorker.set(thread);
              return thread;
            });
    final var registry = new SimpleMeterRegistry();
    final var snapshotUploader =
        new SnapshotUploader(
            PARTITION_ID,
            new SnapshotArchive(uploaderStore, InstantSource.fixed(T0)),
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            bgPool,
            InstantSource.fixed(T0),
            new SnapshotUploadMetrics(registry, InstantSource.fixed(T0)));
    try {
      snapshotUploader.onNewSnapshot(localSnap);
      assertThat(uploadStarted.await(5, TimeUnit.SECONDS)).isTrue();

      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              coordinatorStore,
              new SnapshotArchive(coordinatorStore, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, true)),
              () -> 100L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
              snapshotUploader,
              coordPool);

      // when - streaming backup starts while background upload of the exact same snapshot is in
      // flight
      final var prepareFuture =
          coordinator.prepare(
              new BackupIdentifierImpl(0, PARTITION_ID, 1L),
              new BackupDescriptorImpl(
                  Optional.empty(),
                  OptionalLong.of(-1L),
                  80L,
                  1,
                  "8.11.0",
                  T0,
                  CheckpointType.MANUAL_BACKUP));

      // then - the fallback upload joins the background upload while that is still blocked
      awaitBlockedOnActiveSnapshotOperation(coordinatorWorker);
      allowUploadFinish.countDown();
      final var prepared = prepareFuture.get(10, TimeUnit.SECONDS);

      // then - snapshot file was uploaded only ONCE across both paths
      assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-40-30-35");
      assertThat(sstPutCount.get()).isEqualTo(1);
    } finally {
      snapshotUploader.closeAsync().get(5, TimeUnit.SECONDS);
      bgPool.shutdownNow();
      coordPool.shutdownNow();
      registry.close();
    }
  }

  @Test
  void shouldDeriveFirstLogPositionFromRetainedSegmentWhenSnapshotIndexIsCapped() throws Exception {
    // given - upload progress capped the snapshot at index 50 while its processed and exported
    // positions are already at 400/380, so the retained tail starts well before them
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 40L, 1L);
    putApplicationSegment(store, 41L, 500L, 41L);
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("50-1-400-380-0", 50L, 1L, 400L, 380L, 390L),
        Optional.of(HISTORY_ID));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 500L, 500L, true)),
            () -> 450L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(500L)),
            null,
            Runnable::run);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 450L))
            .join();

    // then - the segment holding index 51 starts at position 41, not at the metadata position 380
    assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-400-380-0");
    assertThat(prepared.firstLogPosition()).isEqualTo(41L);
    assertThat(prepared.backup().descriptor().firstLogPosition()).hasValue(41L);
  }

  @Test
  void shouldFailBackupsWhoseUploadedLogStartsPastTheExportedPosition() throws Exception {
    // given - log uploads started at index 30 (position 36), after the snapshot at index 29 whose
    // lagging exporter still needs position 11; records 10..35 were never uploaded
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 30L, 40L, 36L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("29-1-35-10-35", 29L, 1L, 35L, 10L, 35L), Optional.of(HISTORY_ID));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 40L, 46L, true)),
            () -> 34L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(40L)),
            null,
            Runnable::run);

    // when
    final var prepared =
        coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 4L), descriptor(25L, 40L));

    // then - a restored partition's exporter could not resume from position 11
    assertThatThrownBy(prepared::join)
        .hasCauseInstanceOf(IllegalStateException.class)
        .cause()
        .hasMessageContaining("start at position 36")
        .hasMessageContaining("minimum exported position 10 + 1");
  }

  @Test
  void shouldClaimTheUploadedLogStartingRightAfterTheExportedPosition() throws Exception {
    // given - log uploads started at index 11 (position 11), right after the snapshot at index 10
    // whose exporter exported up to position 10
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 11L, 40L, 11L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("10-1-10-10-10", 10L, 1L, 10L, 10L, 10L), Optional.of(HISTORY_ID));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 40L, 40L, true)),
            () -> 34L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(40L)),
            null,
            Runnable::run);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 4L), descriptor(-1L, 34L))
            .join();

    // then - the backup claims the first uploaded record, from which the exporter resumes
    assertThat(prepared.backup().descriptor().snapshotId()).contains("10-1-10-10-10");
    assertThat(prepared.firstLogPosition()).isEqualTo(11L);
    assertThat(prepared.backup().descriptor().firstLogPosition()).hasValue(11L);
  }

  @Test
  void shouldClaimAndAwaitLaggingExporterPositionsCoveredByTheUploadedLog() throws Exception {
    // given - the uploaded log covers the lagging exporter position 10 of the snapshot at index 29
    final var backing = new InMemoryObjectStore();
    final List<String> awaitedKeys = new ArrayList<>();
    final ObjectStore spyStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaitedKeys.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var archive = new SnapshotArchive(spyStore, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    final String segBeforeExporter = putApplicationSegment(backing, 1L, 9L, 1L);
    final String segLaggingExporter = putApplicationSegment(backing, 10L, 29L, 10L);
    final String segTail = putApplicationSegment(backing, 30L, 40L, 36L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("29-1-35-10-35", 29L, 1L, 35L, 10L, 35L), Optional.of(HISTORY_ID));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            spyStore,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 40L, 46L, true)),
            () -> 34L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(40L)),
            null,
            Runnable::run);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 40L))
            .join();

    // then - the lagging exporter prefix is claimed and its segment replicated before confirming
    assertThat(prepared.firstLogPosition()).isEqualTo(10L);
    assertThat(prepared.backup().descriptor().firstLogPosition()).hasValue(10L);
    assertThat(awaitedKeys).contains(segLaggingExporter, segTail).doesNotContain(segBeforeExporter);
  }

  @Test
  void shouldUploadLocalBootstrapSnapshotAlthoughUploadedLogCoversFromIndexOne() throws Exception {
    // given - a partition created by scaling up starts from a bootstrap snapshot at index 0 whose
    // state its log never held, and the background uploader has not archived it yet
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 100L, 1L);
    final var bootstrap = createSnapshot("0-0-0-0-0", 0L, 0L, 0L, 0L, 0L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(bootstrap)));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 100L, 100L, true),
            90L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 80L))
            .join();

    // then - the bootstrap state is part of the backup instead of being lost on restore
    assertThat(prepared.backup().descriptor().snapshotId()).contains("0-0-0-0-0");
    assertThat(archive.getManifest(LOG_ID, "0-0-0-0-0")).isPresent();
    assertThat(bootstrap.activeReservations()).isZero();
    assertThat(prepared.firstLogPosition()).isEqualTo(1L);
  }

  @Test
  void shouldUploadReceivedBootstrapSnapshotMissingFromAvailableSnapshots() throws Exception {
    // given - a member of a scaled up partition received the bootstrap snapshot, which its store
    // reports as the latest snapshot but not among its available snapshots
    final var senderStore = startSnapshotStore("sender");
    final var receiverStore = startSnapshotStore("receiver");
    final var bootstrap =
        senderStore
            .copyForBootstrap(takeSnapshot(senderStore), SnapshotCopyUtil::copyAllFiles)
            .join();
    final var receiving = receiverStore.newReceivedSnapshot(bootstrap.getId()).join();
    try (final var chunks = bootstrap.newChunkReader()) {
      while (chunks.hasNext()) {
        receiving.apply(chunks.next()).join();
      }
    }
    final var received = receiving.persist().join();
    assertThat(received.isBootstrap()).isTrue();
    assertThat(receiverStore.getAvailableSnapshots().join()).isEmpty();

    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 100L, 1L);
    final var coordinator =
        coordinator(
            store,
            archive,
            receiverStore,
            UploadedPosition.of(HISTORY_ID.toString(), 100L, 100L, true),
            90L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 80L))
            .join();

    // then - the bootstrap state is part of the backup instead of being lost on restore
    assertThat(prepared.backup().descriptor().snapshotId()).contains(received.getId());
    assertThat(archive.getManifest(LOG_ID, received.getId())).isPresent();
  }

  @Test
  void shouldFailInsteadOfBackingUpWithoutSnapshotWhenOnlyNewerLocalSnapshotsExist()
      throws Exception {
    // given - the uploaded log covers the partition from index 1, but the only local snapshot is
    // newer than the checkpoint; it may have superseded a bootstrap snapshot that was never
    // archived, so the log alone cannot be proven to hold the partition's state
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 100L, 1L);
    final var newerSnapshot = createSnapshot("95-1-85-82-84", 95L, 1L, 85L, 82L, 84L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(newerSnapshot)));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 100L, 100L, true),
            90L);

    // when / then
    assertThatThrownBy(
            () ->
                coordinator
                    .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 80L))
                    .join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
  }

  @Test
  void shouldOnlySelectUntaggedSnapshotsOnTheLineageOfAForkedHistory() throws Exception {
    // given - the active history forked from a root history at index 100 and position 100, and
    // untagged archived snapshots may have been taken on the branch the fork abandoned
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    final UUID rootHistoryId = OTHER_HISTORY_ID;
    store.put(
        LOG_ID.historyManifestKey(rootHistoryId),
        HistoryManifest.root(rootHistoryId, PARTITION_ID, T0).toJson());
    store.put(
        LOG_ID.historyManifestKey(HISTORY_ID),
        HistoryManifest.fork(HISTORY_ID, PARTITION_ID, rootHistoryId, 100L, 100L, T0).toJson());
    putApplicationSegment(store, 1L, 200L, 1L);
    // past the fork index, although holding only state of records before the fork position
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("150-1-95-90-92", 150L, 1L, 95L, 90L, 92L), Optional.empty());
    // before the fork index, but holding state of records past the fork position
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("90-1-120-85-88", 90L, 1L, 120L, 85L, 88L), Optional.empty());
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("80-1-80-75-78", 80L, 1L, 80L, 75L, 78L), Optional.empty());
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 200L, 200L, true),
            190L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 180L))
            .join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).contains("80-1-80-75-78");
  }

  @Test
  void shouldDropCancelledQueuedPreparationsFromTheExecutor() throws Exception {
    // given - the only worker slot is blocked, for example by a preparation stuck on store I/O
    final var store = new InMemoryObjectStore();
    final var executor = new BoundedVirtualThreadExecutor("test-cancel-queued-", 1);
    final var blockerStarted = new CountDownLatch(1);
    final var releaseBlocker = new CountDownLatch(1);
    try {
      executor.execute(
          () -> {
            blockerStarted.countDown();
            awaitUninterruptibly(releaseBlocker);
          });
      assertThat(blockerStarted.await(5, TimeUnit.SECONDS)).isTrue();
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              store,
              new SnapshotArchive(store, InstantSource.fixed(T0)),
              mock(PersistedSnapshotStore.class),
              HISTORY,
              new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 25L, 20L, true)),
              () -> 25L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(25L)),
              null,
              executor);

      // when - repeated backups queue behind the blocked worker and are cancelled
      for (long checkpointId = 1; checkpointId <= 50; checkpointId++) {
        final var handle =
            coordinator.startPrepare(
                new BackupIdentifierImpl(0, PARTITION_ID, checkpointId), descriptor(-1L, 20L));
        handle.cancel();
        assertThat(handle.workerExited()).isDone();
      }

      // then - no cancelled preparation is retained by the executor
      assertThat(executor.queuedTaskCount()).isZero();
    } finally {
      releaseBlocker.countDown();
      executor.close();
    }
  }

  @Test
  void shouldDropPreparationCancelledBeforeItsTaskIsQueued() throws Exception {
    // given - the only worker slot is blocked, and the log flush completes on another thread
    final var store = new InMemoryObjectStore();
    final var executor = new BoundedVirtualThreadExecutor("test-cancel-before-queued-", 1);
    final var blockerStarted = new CountDownLatch(1);
    final var releaseBlocker = new CountDownLatch(1);
    final var flush = new CompletableActorFuture<LogUploader.UploadResult>();
    try {
      executor.execute(
          () -> {
            blockerStarted.countDown();
            awaitUninterruptibly(releaseBlocker);
          });
      assertThat(blockerStarted.await(5, TimeUnit.SECONDS)).isTrue();
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              store,
              new SnapshotArchive(store, InstantSource.fixed(T0)),
              mock(PersistedSnapshotStore.class),
              HISTORY,
              new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 25L, 20L, true)),
              () -> 25L,
              target -> flush,
              null,
              executor);
      final var handle =
          coordinator.startPrepare(
              new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 20L));
      final var flushCompleter =
          new Thread(() -> flush.complete(new LogUploader.UploadResult.UpToDate(25L)));

      // when - the preparation is cancelled after publishing its worker task, while the flush
      // callback waits to queue it
      final Object queueLock = queueLockOf(executor);
      synchronized (queueLock) {
        flushCompleter.start();
        awaitBlockedOn(flushCompleter, queueLock);
        handle.cancel();
      }
      flushCompleter.join(TimeUnit.SECONDS.toMillis(5));

      // then - the cancelled preparation is not retained by the executor
      assertThat(flushCompleter.isAlive()).isFalse();
      assertThat(handle.workerExited()).isDone();
      assertThat(executor.queuedTaskCount()).isZero();
    } finally {
      releaseBlocker.countDown();
      executor.close();
    }
  }

  @Test
  void shouldReleaseReservationGrantedAfterCancellationBeforeWorkerExits() throws Exception {
    // given - the snapshot store has not granted the reservation when the backup is cancelled
    final var store = new InMemoryObjectStore();
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(store, 30L, 100L);
    final var reserving = new CompletableActorFuture<SnapshotReservation>();
    final var reserveRequested = new CountDownLatch(1);
    final var localSnapshot =
        spy(
            TestPersistedSnapshot.builder(tempDir, "50-1-40-30-35", 50L, 1L)
                .positions(40L, 30L, 35L)
                .reservationFuture(reserving)
                .build());
    doAnswer(
            invocation -> {
              reserveRequested.countDown();
              return invocation.callRealMethod();
            })
        .when(localSnapshot)
        .reserve();
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(localSnapshot)));
    final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    try {
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              store,
              new SnapshotArchive(store, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 100L, 90L, true)),
              () -> 90L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(100L)),
              null,
              workerExecutor);
      final var handle =
          coordinator.startPrepare(
              new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 80L));
      assertThat(reserveRequested.await(5, TimeUnit.SECONDS)).isTrue();

      // when - cancellation interrupts the worker waiting for the reservation
      handle.cancel();
      // the worker task has returned once a task queued behind it on the same thread ran
      workerExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);

      // then - the worker is not considered exited while the reservation is still pending
      assertThat(handle.workerExited()).isNotDone();

      // when - the snapshot store grants the reservation late
      final var releasing = new CompletableActorFuture<Void>();
      final var released = new AtomicInteger();
      reserving.complete(
          () -> {
            released.incrementAndGet();
            return releasing;
          });

      // then - the late reservation is released, and the worker exits once the release completes
      assertThat(released).hasValue(1);
      assertThat(handle.workerExited()).isNotDone();
      releasing.complete(null);
      assertThat(handle.workerExited()).isDone();
    } finally {
      workerExecutor.shutdownNow();
    }
  }

  @Test
  void shouldBoundSegmentListingByArchivedSnapshotAndExpandOnlyWhenOlderCoverageIsNeeded()
      throws Exception {
    // given - the background uploader already archived the snapshot at index 70, whose exporter
    // positions all lie in the log tail after it
    final var backing = new InMemoryObjectStore();
    final List<String> listStartAfters = new ArrayList<>();
    final List<String> footerReads = new ArrayList<>();
    final List<String> awaited = new ArrayList<>();
    final ObjectStore spyStore =
        new ForwardingObjectStore(backing) {
          @Override
          public List<io.camunda.zeebe.backup.api.StoredObject> list(
              final String prefix, final String startAfter, final int limit) {
            if (prefix.equals(LOG_ID.segmentsPrefix(HISTORY_ID))) {
              listStartAfters.add(String.valueOf(startAfter));
            }
            return super.list(prefix, startAfter, limit);
          }

          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            footerReads.add(key);
            return super.getRange(key, offset, length);
          }

          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaited.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var clock = InstantSource.fixed(T0);
    final var archive = new SnapshotArchive(spyStore, clock);
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    final String seg1 = putApplicationSegment(backing, 1L, 25L, 1L);
    final String seg2 = putApplicationSegment(backing, 26L, 40L, 26L);
    final String seg3 = putApplicationSegment(backing, 41L, 70L, 41L);
    putApplicationSegment(backing, 71L, 120L, 71L);
    final var registry = new SimpleMeterRegistry();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            new SnapshotUploadMetrics(registry, clock));
    uploader.recordUploadedExternally(
        archive.uploadIfAbsent(
            LOG_ID,
            createSnapshot("70-1-80-75-78", 70L, 1L, 80L, 75L, 78L),
            Optional.of(HISTORY_ID)),
        java.time.Duration.ZERO);
    final var progress =
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, false));
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            spyStore,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            progress,
            () -> 110L,
            target -> CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(120L)),
            uploader,
            Runnable::run);

    try {
      // when - first backup only needs the tail after the archived snapshot
      final PreparedBackup first =
          coordinator
              .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L))
              .join();

      // then - listing started after the snapshot index and never read older footers
      assertThat(first.backup().descriptor().snapshotId()).contains("70-1-80-75-78");
      assertThat(listStartAfters).doesNotContain("null");
      assertThat(footerReads).doesNotContain(seg1, seg2, seg3);

      // when - after an upload gap, continuity with a backup at position 30 needs older segments
      awaited.clear();
      final PreparedBackup second =
          coordinator
              .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(30L, 105L))
              .join();

      // then - the proven suffix expanded only down to the segment holding the previous
      // checkpoint, although the listing window ending before the tail may read older footers
      assertThat(second.contiguousWithBackupPosition()).isEqualTo(30L);
      assertThat(footerReads).contains(seg2, seg3);
      assertThat(awaited).contains(seg2, seg3).doesNotContain(seg1);
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldProveContinuityAcrossManySegmentsWithLogarithmicListings() throws Exception {
    // given - after a failover, the previous checkpoint lies 300 two-entry segments back
    final var backing = new InMemoryObjectStore();
    final var segmentListings = new AtomicInteger();
    final ObjectStore countingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (prefix.equals(LOG_ID.segmentsPrefix(HISTORY_ID))) {
              segmentListings.incrementAndGet();
            }
            return super.list(prefix, startAfter, limit);
          }
        };
    final var archive = new SnapshotArchive(countingStore, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    for (long first = 1L; first < 600L; first += 2L) {
      putApplicationSegment(backing, first, first + 1L, first);
    }
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("590-1-590-590-590", 590L, 1L, 590L, 590L, 590L),
        Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            countingStore,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 600L, 600L, true),
            598L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(5L, 595L))
            .join();

    // then - the walk back to position 5 lists the history a logarithmic number of times instead
    // of once per segment
    assertThat(prepared.contiguousWithBackupPosition()).isEqualTo(5L);
    assertThat(segmentListings).hasValueLessThan(20);
  }

  @Test
  void shouldNotClaimContinuityThroughLogReplicatedOnlyByOverlappingLaterBackup() throws Exception {
    // given - ten-entry segments where index equals position, and snapshots at 40, 120, and 200
    final var backing = new InMemoryObjectStore();
    final List<String> awaited = new ArrayList<>();
    final ObjectStore recordingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final java.util.Collection<String> keys) {
            awaited.addAll(keys);
          }
        };
    final var archive = new SnapshotArchive(recordingStore, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    final List<String> segments = new ArrayList<>();
    for (long first = 1L; first <= 241L; first += 10L) {
      segments.add(putApplicationSegment(backing, first, first + 9L, first));
    }
    for (final long index : List.of(40L, 120L, 200L)) {
      archive.uploadIfAbsent(
          LOG_ID,
          createSnapshot(
              "%d-1-%d-%d-%d".formatted(index, index, index, index),
              index,
              1L,
              index,
              index,
              index),
          Optional.of(HISTORY_ID));
    }
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            recordingStore,
            archive,
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 250L, 250L, true)),
            position -> CompletableFuture.completedFuture(position),
            target ->
                CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(target)),
            null,
            Runnable::run);

    // when - B2 (checkpoint 130) prepares before B1 (checkpoint 60) is confirmed, so it only
    // replicates the tail after the snapshot at 120; then B1 prepares and is confirmed
    coordinator
        .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(-1L, 130L))
        .join();
    coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 60L)).join();
    awaited.clear();
    final PreparedBackup backup3 =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 3L), descriptor(60L, 240L))
            .join();

    // then - continuity with B1 awaits the log between B1 and B2 instead of trusting B2's range
    assertThat(backup3.contiguousWithBackupPosition()).isEqualTo(60L);
    assertThat(awaited).contains(segments.get(6), segments.get(11), segments.get(12));
  }

  @Test
  void shouldBoundConcurrentPreparationsAndAwaitInterruptedWorkersOnCancel() throws Exception {
    // given - every preparation worker blocks in its first segment listing
    final var backing = new InMemoryObjectStore();
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putDummySegment(backing, 1L, 25L);
    final var listing = new AtomicInteger();
    final var peakListing = new AtomicInteger();
    final var twoListing = new CountDownLatch(2);
    final var threeListing = new CountDownLatch(3);
    final var twoInterrupted = new CountDownLatch(2);
    final var allowWorkersToExit = new CountDownLatch(1);
    final ObjectStore blockingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            peakListing.accumulateAndGet(listing.incrementAndGet(), Math::max);
            twoListing.countDown();
            threeListing.countDown();
            try {
              new CountDownLatch(1).await();
              return super.list(prefix, startAfter, limit);
            } catch (final InterruptedException e) {
              twoInterrupted.countDown();
              awaitUninterruptibly(allowWorkersToExit);
              throw new UncheckedIOException(new IOException("interrupted", e));
            } finally {
              listing.decrementAndGet();
            }
          }
        };
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    final var executor = new BoundedVirtualThreadExecutor("test-prepare-", 2);
    try {
      final var coordinator =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              blockingStore,
              new SnapshotArchive(blockingStore, InstantSource.fixed(T0)),
              snapshotStore,
              HISTORY,
              new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 25L, 20L, true)),
              () -> 25L,
              target ->
                  CompletableActorFuture.completed(new LogUploader.UploadResult.UpToDate(25L)),
              null,
              executor);

      // when - a burst of four backups is prepared
      final List<StreamingBackupCoordinator.PrepareHandle> handles = new ArrayList<>();
      for (long checkpointId = 1; checkpointId <= 4; checkpointId++) {
        handles.add(
            coordinator.startPrepare(
                new BackupIdentifierImpl(0, PARTITION_ID, checkpointId), descriptor(-1L, 20L)));
      }

      // then - only two workers run; the others wait without blocking on the store
      assertThat(twoListing.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(threeListing.await(200, TimeUnit.MILLISECONDS)).isFalse();

      // when - the partition closes and cancels every preparation
      handles.forEach(StreamingBackupCoordinator.PrepareHandle::cancel);

      // then - queued preparations exit at once, running ones only once their worker left I/O
      assertThat(twoInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(handles.stream().filter(h -> h.workerExited().isDone())).hasSize(2);

      allowWorkersToExit.countDown();
      CompletableFuture.allOf(
              handles.stream()
                  .map(StreamingBackupCoordinator.PrepareHandle::workerExited)
                  .toArray(CompletableFuture[]::new))
          .get(5, TimeUnit.SECONDS);
      assertThat(peakListing).hasValue(2);
      assertThat(listing).hasValue(0);
    } finally {
      allowWorkersToExit.countDown();
      executor.close();
    }
  }

  @Test
  void shouldSkipLocalSnapshotWhoseExistingArchivedManifestBelongsToAnotherHistory()
      throws Exception {
    // given - the newer local snapshot was archived before under another history
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 31L, 70L, 31L);
    putApplicationSegment(store, 71L, 120L, 71L);
    final var older = createSnapshot("35-1-35-30-32", 35L, 1L, 35L, 30L, 32L);
    final var newer = createSnapshot("60-1-60-55-58", 60L, 1L, 60L, 55L, 58L);
    archive.uploadIfAbsent(LOG_ID, newer, Optional.of(OTHER_HISTORY_ID));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(older, newer)));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L))
            .join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).contains("35-1-35-30-32");
    assertThat(older.activeReservations()).isZero();
    assertThat(newer.activeReservations()).isZero();
  }

  @Test
  void shouldUploadNewestLocalSnapshotAmongSnapshotsAtTheSameIndexAndTerm() throws Exception {
    // given - two local snapshots at index 50 and term 1, whose IDs order the older one first as
    // strings
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 41L, 160L, 91L);
    final var older = createSnapshot("50-1-99-90-0", 50L, 1L, 99L, 90L, 90L);
    final var newer = createSnapshot("50-1-100-95-0", 50L, 1L, 100L, 95L, 95L);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(older, newer)));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 160L, 210L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 150L))
            .join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-100-95-0");
    assertThat(archive.getManifest(LOG_ID, "50-1-99-90-0")).isEmpty();
  }

  @Test
  void shouldNotClaimContinuityWhenRaftEntriesBetweenAdjacentPositionsAreMissing()
      throws Exception {
    // given - the previous checkpoint is the record at index 50; indices 51..55 held only
    // non-application entries and are missing, so the next uploaded record position is adjacent
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 1L, 50L, 1L);
    putApplicationSegment(store, 56L, 120L, 51L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("80-1-75-70-72", 80L, 1L, 75L, 70L, 72L), Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 115L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(50L, 100L))
            .join();

    // then - the gap is recorded explicitly, as the first log position alone looks adjacent
    assertThat(prepared.backup().descriptor().snapshotId()).contains("80-1-75-70-72");
    assertThat(prepared.contiguous()).isFalse();
    assertThat(prepared.firstLogPosition()).isEqualTo(51L);
    assertThat(prepared.contiguousWithBackupPosition()).isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);

    // when - the backup is confirmed after the previous backup at position 50
    final var checkpointState = mock(CheckpointState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(50L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));
    new CheckpointBackupConfirmedApplier(
            checkpointState, mock(DbCheckpointMetadataState.class), rangeState, true)
        .apply(
            new CheckpointRecord()
                .setCheckpointId(2L)
                .setCheckpointPosition(100L)
                .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
                .setFirstLogPosition(prepared.firstLogPosition())
                .setContiguousWithBackupPosition(prepared.contiguousWithBackupPosition()),
            T0.toEpochMilli(),
            CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then - it starts a new range instead of extending the previous backup's range
    verify(rangeState).startNewRange(2L);
    verify(rangeState, never()).updateRangeEnd(anyLong(), anyLong());
  }

  @Test
  void shouldAwaitRollupEndingWithEntriesAfterPreviousCheckpointRecord() throws Exception {
    // given - a rollup holds the previous checkpoint record at index 50 (position 50) followed by
    // the non-application entries 51..60, which the previous backup did not replicate as part of
    // this object
    final var backing = new InMemoryObjectStore();
    final List<String> awaitedKeys = new ArrayList<>();
    final ObjectStore store =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaitedKeys.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    final String rollup = BackupSegmentKey.random(LOG_ID, HISTORY_ID, 60L).key();
    backing.put(rollup, mixedSegmentBytes(1L, 50L, 60L, 1L));
    putApplicationSegment(backing, 61L, 120L, 51L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("80-1-70-65-68", 80L, 1L, 70L, 65L, 68L), Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 110L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(50L, 100L))
            .join();

    // then - the rollup is replicated before the backup claims continuity through it
    assertThat(prepared.contiguousWithBackupPosition()).isEqualTo(50L);
    assertThat(awaitedKeys).contains(rollup);
  }

  @Test
  void shouldCoverTailThroughLaterEndingRollupThatStartsEarlier() throws Exception {
    // given - the segment ending right after the required index starts after the snapshot, but a
    // rollup ending later covers the whole tail
    final var backing = new InMemoryObjectStore();
    final List<String> awaitedKeys = new ArrayList<>();
    final ObjectStore store =
        new ForwardingObjectStore(backing) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaitedKeys.addAll(keys);
            super.awaitReplication(keys);
          }
        };
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(backing, 51L, 100L, 51L);
    final String rollup = putApplicationSegment(backing, 1L, 150L, 1L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("40-1-40-35-38", 40L, 1L, 40L, 35L, 38L), Optional.of(HISTORY_ID));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    final var coordinator =
        coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 150L, 150L, true),
            90L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 85L))
            .join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).contains("40-1-40-35-38");
    assertThat(awaitedKeys).contains(rollup);
  }

  @Test
  void shouldBoundSegmentListingByNewestArchivedSnapshotWithoutLeaderHints() throws Exception {
    // given - no background uploader and no earlier backup on this leader, as after a failover
    final var backing = new InMemoryObjectStore();
    final List<String> listStartAfters = new ArrayList<>();
    final List<String> footerReads = new ArrayList<>();
    final ObjectStore spyStore =
        new ForwardingObjectStore(backing) {
          @Override
          public List<StoredObject> list(
              final String prefix, final String startAfter, final int limit) {
            if (prefix.equals(LOG_ID.segmentsPrefix(HISTORY_ID))) {
              listStartAfters.add(String.valueOf(startAfter));
            }
            return super.list(prefix, startAfter, limit);
          }

          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            footerReads.add(key);
            return super.getRange(key, offset, length);
          }
        };
    final var archive = new SnapshotArchive(spyStore, InstantSource.fixed(T0));
    backing.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    final String seg1 = putApplicationSegment(backing, 1L, 25L, 1L);
    final String seg2 = putApplicationSegment(backing, 26L, 40L, 26L);
    final String seg3 = putApplicationSegment(backing, 41L, 70L, 41L);
    putApplicationSegment(backing, 71L, 120L, 71L);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("70-1-80-75-78", 70L, 1L, 80L, 75L, 78L), Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            spyStore,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L))
            .join();

    // then - listing never started at the beginning of the history
    assertThat(prepared.backup().descriptor().snapshotId()).contains("70-1-80-75-78");
    assertThat(listStartAfters).isNotEmpty().doesNotContain("null");
    assertThat(footerReads).doesNotContain(seg1, seg2, seg3);
  }

  @Test
  void shouldSkipCorruptSegmentAndCoverTailFromValidAlternative() throws Exception {
    // given - a corrupt object sorts after a valid segment ending at the same index
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    putApplicationSegment(store, 41L, 120L, 41L);
    store.put(
        new BackupSegmentKey(LOG_ID, HISTORY_ID, 120L, "ffffffffffff").key(),
        new byte[BackupSegmentFooter.LENGTH * 2]);
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("40-1-40-40-40", 40L, 1L, 40L, 40L, 40L), Optional.of(HISTORY_ID));
    final var coordinator =
        coordinator(
            store,
            archive,
            mock(PersistedSnapshotStore.class),
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true),
            110L);

    // when
    final PreparedBackup prepared =
        coordinator
            .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L))
            .join();

    // then
    assertThat(prepared.backup().descriptor().snapshotId()).contains("40-1-40-40-40");
  }

  @Test
  void shouldNotAcceptSegmentWhoseFooterBelongsToAnotherHistory() throws Exception {
    // given - the only segment covering the tail was written for another history
    final var store = new InMemoryObjectStore();
    store.put(
        new BackupSegmentKey(LOG_ID, HISTORY_ID, 120L, "ffffffffffff").key(),
        applicationSegmentBytes(OTHER_HISTORY_ID, 41L, 120L, 41L));

    // when / then
    assertThatThrownBy(() -> prepareWithArchivedSnapshotAt40(store).join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
  }

  @Test
  void shouldNotAcceptSegmentWhoseFooterEndsAtAnotherIndexThanItsKey() throws Exception {
    // given - the only segment covering the tail is listed under a key ending at another index
    final var store = new InMemoryObjectStore();
    store.put(
        new BackupSegmentKey(LOG_ID, HISTORY_ID, 120L, "ffffffffffff").key(),
        applicationSegmentBytes(HISTORY_ID, 41L, 130L, 41L));

    // when / then
    assertThatThrownBy(() -> prepareWithArchivedSnapshotAt40(store).join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
  }

  @Test
  void shouldNotStartLogFlushWhenCheckpointCommittedListenerCancels() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var commitFuture = new CompletableFuture<Long>();
    final var flushes = new AtomicInteger();
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            new SnapshotArchive(store, InstantSource.fixed(T0)),
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 50L, true)),
            pos -> commitFuture,
            target -> {
              flushes.incrementAndGet();
              return new CompletableActorFuture<>();
            },
            null,
            Runnable::run);
    final var handle =
        coordinator.startPrepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));
    handle.checkpointCommitted().thenRun(handle::cancel);

    // when
    commitFuture.complete(100L);

    // then
    assertThat(flushes).hasValue(0);
    assertThat(handle.workerExited()).isCompleted();
  }

  @Test
  void shouldCompleteWorkerExitedOnlyOnceInFlightLogFlushSettlesAfterCancel() throws Exception {
    // given - the log flush is in flight when the preparation is cancelled
    final var store = new InMemoryObjectStore();
    final var flush = new CompletableActorFuture<LogUploader.UploadResult>();
    final var coordinator =
        new StreamingBackupCoordinator(
            PARTITION_ID,
            store,
            new SnapshotArchive(store, InstantSource.fixed(T0)),
            mock(PersistedSnapshotStore.class),
            HISTORY,
            new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 50L, true)),
            pos -> CompletableFuture.completedFuture(100L),
            target -> flush,
            null,
            Runnable::run);
    final var handle =
        coordinator.startPrepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));

    // when
    handle.cancel();

    // then
    assertThat(handle.result()).isCompletedExceptionally();
    assertThat(handle.workerExited()).isNotDone();

    // when
    flush.complete(new LogUploader.UploadResult.UpToDate(100L));

    // then
    assertThat(handle.workerExited()).isCompleted();
  }

  @Test
  void shouldIssueOneLogFlushForBackupsCancelledWhileItIsBlocked() {
    // given - the log flush of a first backup is blocked on store I/O
    final var flushes = new ArrayList<CompletableActorFuture<LogUploader.UploadResult>>();
    final var flushTargets = new ArrayList<Long>();
    final var coordinator = coordinatorWithBlockedFlushes(flushTargets, flushes, new ArrayList<>());
    final var first =
        coordinator.startPrepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));

    // when - many later backups start and are cancelled while it stays blocked
    final var cancelled = new ArrayList<StreamingBackupCoordinator.PrepareHandle>();
    for (long checkpoint = 2L; checkpoint <= 1_000L; checkpoint++) {
      final var handle =
          coordinator.startPrepare(
              new BackupIdentifierImpl(0, PARTITION_ID, checkpoint),
              descriptor(-1L, 100L + checkpoint));
      handle.cancel();
      cancelled.add(handle);
    }
    first.cancel();
    flushes.getFirst().complete(new LogUploader.UploadResult.UpToDate(100L));

    // then - only the first backup's flush ran, and no cancelled backup asked for another one
    assertThat(flushTargets).containsExactly(100L);
    assertThat(cancelled).allSatisfy(handle -> assertThat(handle.workerExited()).isCompleted());
    assertThat(first.workerExited()).isCompleted();
  }

  @Test
  void shouldDetachBackupCancelledWhileWaitingForALaterLogFlush() {
    // given - a second backup waits for a flush beyond the blocked one of a first backup
    final var flushes = new ArrayList<CompletableActorFuture<LogUploader.UploadResult>>();
    final var coordinator =
        coordinatorWithBlockedFlushes(new ArrayList<>(), flushes, new ArrayList<>());
    coordinator.startPrepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));
    final var second =
        coordinator.startPrepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(-1L, 200L));

    // when
    second.cancel();

    // then - it neither waits for the blocked flush nor for one of its own
    assertThat(flushes.getFirst()).isNotDone();
    assertThat(second.result()).isCompletedExceptionally();
    assertThat(second.workerExited()).isCompleted();
  }

  @Test
  void shouldFlushHigherTargetOfWaitingBackupOnceTheBlockedFlushSettles() {
    // given - backups at higher targets wait for the blocked flush of a first backup, and the
    // backup at the highest target is cancelled
    final var flushes = new ArrayList<CompletableActorFuture<LogUploader.UploadResult>>();
    final var flushTargets = new ArrayList<Long>();
    final var workers = new ArrayList<Runnable>();
    final var coordinator = coordinatorWithBlockedFlushes(flushTargets, flushes, workers);
    coordinator.startPrepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));
    final var second =
        coordinator.startPrepare(
            new BackupIdentifierImpl(0, PARTITION_ID, 2L), descriptor(-1L, 200L));
    coordinator
        .startPrepare(new BackupIdentifierImpl(0, PARTITION_ID, 3L), descriptor(-1L, 300L))
        .cancel();

    // when
    flushes.getFirst().complete(new LogUploader.UploadResult.UpToDate(100L));

    // then - one follow-up flush serves the remaining backup only
    assertThat(flushTargets).containsExactly(100L, 200L);
    assertThat(workers).hasSize(1);

    // when
    flushes.getLast().complete(new LogUploader.UploadResult.UpToDate(200L));

    // then
    assertThat(flushTargets).containsExactly(100L, 200L);
    assertThat(workers).hasSize(2);
    assertThat(second.result()).isNotDone();
  }

  /**
   * A coordinator whose checkpoints commit at the index equal to their position, whose log flushes
   * only complete through {@code flushes}, and whose workers are only collected into {@code
   * workers}.
   */
  private StreamingBackupCoordinator coordinatorWithBlockedFlushes(
      final List<Long> flushTargets,
      final List<CompletableActorFuture<LogUploader.UploadResult>> flushes,
      final List<Runnable> workers) {
    final var store = new InMemoryObjectStore();
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        store,
        new SnapshotArchive(store, InstantSource.fixed(T0)),
        mock(PersistedSnapshotStore.class),
        HISTORY,
        new StubUploadProgress(UploadedPosition.of(HISTORY_ID.toString(), 50L, 50L, true)),
        CompletableFuture::completedFuture,
        target -> {
          flushTargets.add(target);
          final var flush = new CompletableActorFuture<LogUploader.UploadResult>();
          flushes.add(flush);
          return flush;
        },
        null,
        workers::add);
  }

  /**
   * Waits until {@code worker} waits for a snapshot operation that another {@link SnapshotArchive}
   * coordinates, as no store call reveals that it joined the operation instead of running its own.
   */
  private static void awaitBlockedOnActiveSnapshotOperation(final AtomicReference<Thread> worker) {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!isBlockedOnActiveSnapshotOperation(worker.get())) {
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("Expected the worker to wait on the active snapshot operation");
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  private static boolean isBlockedOnActiveSnapshotOperation(final @Nullable Thread worker) {
    if (worker == null || worker.getState() != Thread.State.WAITING) {
      return false;
    }
    final var frames = List.of(worker.getStackTrace());
    return frames.stream()
            .anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName()))
        && frames.stream()
            .anyMatch(frame -> frame.getClassName().startsWith(SnapshotArchive.class.getName()));
  }

  private FileBasedSnapshotStore startSnapshotStore(final String name) {
    final var snapshotStore =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            tempDir.resolve(name),
            snapshotPath -> SnapshotFilesInfo.none(),
            new SimpleMeterRegistry());
    actorScheduler.submitActor(snapshotStore).join();
    return snapshotStore;
  }

  private static PersistedSnapshot takeSnapshot(final FileBasedSnapshotStore snapshotStore) {
    final var transientSnapshot =
        snapshotStore.newTransientSnapshot(10L, 1L, 10L, 10L, false).get();
    transientSnapshot
        .take(
            path -> {
              try {
                Files.createDirectories(path);
                Files.writeString(path.resolve("000001.sst"), "sst");
              } catch (final IOException e) {
                throw new UncheckedIOException(e);
              }
            })
        .join();
    return transientSnapshot.persist().join();
  }

  /**
   * Returns the private monitor guarding the executor's queue: holding it lets a test pause a
   * thread right before it queues a task, a window no public method exposes.
   */
  private static Object queueLockOf(final BoundedVirtualThreadExecutor executor)
      throws ReflectiveOperationException {
    final Field lock = BoundedVirtualThreadExecutor.class.getDeclaredField("lock");
    lock.setAccessible(true);
    return lock.get(executor);
  }

  private static void awaitBlockedOn(final Thread thread, final Object monitor) {
    final var threads = ManagementFactory.getThreadMXBean();
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      final var info = threads.getThreadInfo(thread.threadId());
      if (info != null
          && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockInfo() != null
          && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)) {
        return;
      }
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("Expected " + thread + " to block on the executor's queue");
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  private static void awaitUninterruptibly(final CountDownLatch latch) {
    boolean interrupted = false;
    while (true) {
      try {
        if (latch.await(5, TimeUnit.SECONDS)) {
          break;
        }
        throw new IllegalStateException("Timed out waiting for test latch");
      } catch (final InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static BackupDescriptorImpl descriptor(
      final long previousBackupPosition, final long checkpointPosition) {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.of(previousBackupPosition),
        checkpointPosition,
        1,
        "8.11.0",
        T0,
        CheckpointType.SCHEDULED_BACKUP);
  }

  private String putApplicationSegment(
      final InMemoryObjectStore store,
      final long firstIndex,
      final long lastIndex,
      final long firstPosition)
      throws IOException {
    final String key = BackupSegmentKey.random(LOG_ID, HISTORY_ID, lastIndex).key();
    store.put(key, applicationSegmentBytes(HISTORY_ID, firstIndex, lastIndex, firstPosition));
    return key;
  }

  private static byte[] applicationSegmentBytes(
      final UUID historyId, final long firstIndex, final long lastIndex, final long firstPosition)
      throws IOException {
    final var baos = new ByteArrayOutputStream();
    try (final var writer = BackupSegmentWriter.open(baos, LOG_ID, historyId)) {
      long pos = firstPosition;
      for (long idx = firstIndex; idx <= lastIndex; idx++) {
        writer.append(BackupSegmentEntry.create(idx, pos, encodeApplicationRaftEntry(pos, pos)));
        pos++;
      }
      writer.finish();
    }
    return baos.toByteArray();
  }

  /**
   * Returns a segment holding records with consecutive positions from {@code firstPosition} at
   * indices {@code [firstIndex, lastRecordIndex]}, followed by non-application entries through
   * {@code lastIndex}.
   */
  private static byte[] mixedSegmentBytes(
      final long firstIndex,
      final long lastRecordIndex,
      final long lastIndex,
      final long firstPosition)
      throws IOException {
    final var baos = new ByteArrayOutputStream();
    final byte[] initialEntry = encodeInitialRaftEntry();
    try (final var writer = BackupSegmentWriter.open(baos, LOG_ID, HISTORY_ID)) {
      long pos = firstPosition;
      for (long idx = firstIndex; idx <= lastRecordIndex; idx++) {
        writer.append(BackupSegmentEntry.create(idx, pos, encodeApplicationRaftEntry(pos, pos)));
        pos++;
      }
      for (long idx = lastRecordIndex + 1; idx <= lastIndex; idx++) {
        writer.append(BackupSegmentEntry.create(idx, -1L, initialEntry));
      }
      writer.finish();
    }
    return baos.toByteArray();
  }

  /**
   * Prepares a backup of checkpoint position 100 (committed at index 110) whose tail after the
   * archived snapshot at index 40 must be covered by the segments already in {@code store}.
   */
  private CompletableFuture<PreparedBackup> prepareWithArchivedSnapshotAt40(
      final InMemoryObjectStore store) throws IOException {
    final var archive = new SnapshotArchive(store, InstantSource.fixed(T0));
    store.put(LOG_ID.historyManifestKey(HISTORY_ID), "{}".getBytes(StandardCharsets.UTF_8));
    archive.uploadIfAbsent(
        LOG_ID, createSnapshot("40-1-40-35-38", 40L, 1L, 40L, 35L, 38L), Optional.of(HISTORY_ID));
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    return coordinator(
            store,
            archive,
            snapshotStore,
            UploadedPosition.of(HISTORY_ID.toString(), 120L, 120L, true),
            110L)
        .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 1L), descriptor(-1L, 100L));
  }

  private static StreamingBackupCoordinator coordinator(
      final ObjectStore store,
      final SnapshotArchive archive,
      final PersistedSnapshotStore snapshotStore,
      final UploadedPosition uploaded,
      final long commitIndex) {
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        store,
        archive,
        snapshotStore,
        HISTORY,
        new StubUploadProgress(uploaded),
        () -> commitIndex,
        target ->
            CompletableActorFuture.completed(
                new LogUploader.UploadResult.UpToDate(uploaded.index())),
        null,
        Runnable::run);
  }

  private static byte[] encodeApplicationRaftEntry(final long lowestAsqn, final long highestAsqn) {
    final byte[] appData = encodeSingleRawRecord(lowestAsqn);
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(EntryType.ApplicationEntry);
    final int offset = header.encodedLength() + raft.encodedLength();
    final var application = new ApplicationEntryEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(ApplicationEntryEncoder.BLOCK_LENGTH)
        .templateId(ApplicationEntryEncoder.TEMPLATE_ID)
        .schemaId(ApplicationEntryEncoder.SCHEMA_ID)
        .version(ApplicationEntryEncoder.SCHEMA_VERSION);
    application
        .wrap(buffer, offset + header.encodedLength())
        .lowestAsqn(lowestAsqn)
        .highestAsqn(highestAsqn)
        .putApplicationData(appData, 0, appData.length);
    final int length = offset + header.encodedLength() + application.encodedLength();
    final byte[] bytes = new byte[length];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static byte[] encodeSingleRawRecord(final long position) {
    final var buffer = new ExpandableArrayBuffer();
    final var metadata =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED);
    final int message = DataFrameDescriptor.messageOffset(0);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.skipProcessing(buffer, message, false);
    LogEntryDescriptor.zeroReserved(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, -1);
    LogEntryDescriptor.setKey(buffer, message, position);
    LogEntryDescriptor.setTimestamp(buffer, message, T0.toEpochMilli());
    final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
    final var value =
        new VariableRecord()
            .setName(new UnsafeBuffer("v".getBytes(StandardCharsets.UTF_8)))
            .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"x\"")))
            .setScopeKey(position)
            .setProcessInstanceKey(position)
            .setProcessDefinitionKey(position)
            .setBpmnProcessId(new UnsafeBuffer("proc".getBytes(StandardCharsets.UTF_8)));
    final int valueLength =
        value.write(buffer, LogEntryDescriptor.valueOffset(message, metadataLength));
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataLength) + valueLength);
    DataFrameDescriptor.write(buffer, 0, framedLength);
    final int end = DataFrameDescriptor.alignedLength(framedLength);
    final byte[] bytes = new byte[end];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private String putDummySegment(
      final InMemoryObjectStore store, final long firstIndex, final long lastIndex)
      throws IOException {
    final var baos = new ByteArrayOutputStream();
    final byte[] initialEntry = encodeInitialRaftEntry();
    try (final var writer = BackupSegmentWriter.open(baos, LOG_ID, HISTORY_ID)) {
      for (long idx = firstIndex; idx <= lastIndex; idx++) {
        writer.append(BackupSegmentEntry.create(idx, -1L, initialEntry));
      }
      writer.finish();
    }
    final String key = BackupSegmentKey.random(LOG_ID, HISTORY_ID, lastIndex).key();
    store.put(key, baos.toByteArray());
    return key;
  }

  private static byte[] encodeInitialRaftEntry() {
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
    final byte[] bytes = new byte[header.encodedLength() + raft.encodedLength()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private TestPersistedSnapshot createSnapshot(
      final String id,
      final long index,
      final long term,
      final long processedPosition,
      final long minExportedPosition,
      final long maxExportedPosition)
      throws IOException {
    return TestPersistedSnapshot.builder(tempDir, id, index, term)
        .positions(processedPosition, minExportedPosition, maxExportedPosition)
        .build();
  }

  private static final class StubUploadProgress implements UploadProgress {
    private UploadedPosition current;

    private StubUploadProgress(final UploadedPosition initial) {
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

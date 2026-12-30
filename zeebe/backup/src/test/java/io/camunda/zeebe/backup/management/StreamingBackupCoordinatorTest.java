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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.TestBackupLog;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.CommitAwaiter;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.LogFlusher;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PrepareHandle;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class StreamingBackupCoordinatorTest {

  private static final int PARTITION_ID = LOG_ID.partitionId();
  private static final UUID HISTORY_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final UUID OTHER_HISTORY_ID =
      UUID.fromString("66666666-7777-8888-9999-000000000000");
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo(LOG_ID.clusterId(), LOG_ID.tenantId(), HISTORY_ID, T0));

  private final InMemoryObjectStore memory = new InMemoryObjectStore();
  private final RecordingStore store = new RecordingStore(memory);
  private final SnapshotArchive archive = new SnapshotArchive(store);
  private final PersistedSnapshotStore snapshotStore = mock(PersistedSnapshotStore.class);
  private final SnapshotUploader uploader = mock(SnapshotUploader.class);
  private final UploadProgress uploadProgress = mock(UploadProgress.class);
  private final List<Long> flushedTargets = new CopyOnWriteArrayList<>();
  private final List<Long> replayStarts = new CopyOnWriteArrayList<>();
  private long confirmedBackupPosition;
  private final LogFlusher immediateFlusher =
      (target, replayStart) -> {
        flushedTargets.add(target);
        replayStarts.add(replayStart);
        return CompletableActorFuture.completed(
            new UploadResult.UpToDate(target, confirmedBackupPosition));
      };

  @BeforeEach
  void setUp() {
    memory.put(
        LOG_ID.historyManifestKey(HISTORY_ID),
        HistoryManifest.root(HISTORY_ID, PARTITION_ID, T0).toJson());
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of()));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());
    when(uploader.lastArchivedSnapshot()).thenReturn(Optional.empty());
    uploaded(120, 120, true);
  }

  private void uploaded(final long index, final long position, final boolean contiguous) {
    when(uploadProgress.verified())
        .thenReturn(
            Optional.of(UploadedPosition.of(HISTORY_ID.toString(), index, position, contiguous)));
  }

  private StreamingBackupCoordinator coordinator(final long commitIndex) {
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        store,
        archive,
        snapshotStore,
        HISTORY,
        uploadProgress,
        () -> commitIndex,
        immediateFlusher,
        uploader,
        Runnable::run);
  }

  private StreamingBackupCoordinator coordinator(
      final CommitAwaiter commitAwaiter, final LogFlusher flusher, final Executor workerExecutor) {
    return new StreamingBackupCoordinator(
        PARTITION_ID,
        store,
        archive,
        snapshotStore,
        HISTORY,
        uploadProgress,
        commitAwaiter,
        flusher,
        uploader,
        workerExecutor);
  }

  private static PreparedBackup prepare(
      final StreamingBackupCoordinator coordinator,
      final long previousBackupPosition,
      final long checkpointPosition) {
    return start(coordinator, previousBackupPosition, checkpointPosition).result().join();
  }

  private static PrepareHandle start(
      final StreamingBackupCoordinator coordinator,
      final long previousBackupPosition,
      final long checkpointPosition) {
    return coordinator.startPrepare(
        new BackupIdentifierImpl(0, PARTITION_ID, checkpointPosition),
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(previousBackupPosition),
            checkpointPosition,
            1,
            "8.11.0",
            T0,
            CheckpointType.SCHEDULED_BACKUP));
  }

  /** Uploads entries {@code [firstIndex, lastIndex]} with one record each from position. */
  private String segment(final long firstIndex, final long lastIndex, final long firstPosition) {
    return TestBackupLog.put(
        memory,
        HISTORY_ID,
        TestBackupLog.entries(firstIndex, firstPosition, (int) (lastIndex - firstIndex + 1), 0));
  }

  private String recordlessSegment(final long firstIndex, final long lastIndex) {
    final List<BackupSegmentEntry> entries =
        LongStream.rangeClosed(firstIndex, lastIndex)
            .mapToObj(index -> TestBackupLog.entry(index, -1, 0, 0, 0))
            .toList();
    return TestBackupLog.put(memory, HISTORY_ID, entries);
  }

  private static SnapshotManifest manifest(
      final String id,
      final long index,
      final long processed,
      final long minExported,
      final long maxExported,
      final Optional<UUID> historyId) {
    return new SnapshotManifest(
        id, index, 1, processed, minExported, maxExported, processed, historyId, T0, List.of());
  }

  private SnapshotManifest archived(
      final String id,
      final long index,
      final long processed,
      final long minExported,
      final long maxExported) {
    final var manifest =
        manifest(id, index, processed, minExported, maxExported, Optional.of(HISTORY_ID));
    archive(manifest);
    return manifest;
  }

  private void archive(final SnapshotManifest manifest) {
    memory.put(LOG_ID.snapshotManifestKey(manifest.snapshotId()), manifest.toJson());
  }

  /** A local snapshot whose on-demand upload archives it for the active history. */
  private PersistedSnapshot local(
      final String id,
      final long index,
      final long processed,
      final long minExported,
      final long maxExported) {
    final var snapshot = mock(PersistedSnapshot.class);
    final var metadata = mock(SnapshotMetadata.class);
    when(snapshot.getId()).thenReturn(id);
    when(snapshot.getIndex()).thenReturn(index);
    when(snapshot.getTerm()).thenReturn(1L);
    when(snapshot.getMetadata()).thenReturn(metadata);
    when(metadata.processedPosition()).thenReturn(processed);
    when(metadata.lastFollowupEventPosition()).thenReturn(processed);
    when(metadata.minExportedPosition()).thenReturn(minExported);
    when(metadata.maxExportedPosition()).thenReturn(maxExported);
    when(uploader.uploadNow(snapshot))
        .thenAnswer(
            ignored -> {
              final var manifest =
                  manifest(id, index, processed, minExported, maxExported, Optional.of(HISTORY_ID));
              archive(manifest);
              return CompletableFuture.completedFuture(manifest);
            });
    return snapshot;
  }

  private void available(final PersistedSnapshot... snapshots) {
    when(snapshotStore.getAvailableSnapshots())
        .thenReturn(CompletableActorFuture.completed(Set.of(snapshots)));
  }

  @Nested
  final class SnapshotSelection {

    @Test
    void shouldCoverAnOlderReservationEvenWhenTheNewerBackupFlushesFirst() {
      // given - the older checkpoint is still waiting on its store lookup
      final var previous = local("50-1-65-50-55", 50, 65, 50, 55);
      final var current = local("90-1-95-90-95", 90, 95, 90, 95);
      final var older = reserve(7L, previous, 80L);
      final var newer = reserve(8L, current, 110L);
      available(previous, current);
      final var coordinator =
          coordinator(
              CompletableFuture::completedFuture,
              (target, replayStart) -> {
                if (flushedTargets.isEmpty()) {
                  segment(replayStart, target, replayStart);
                }
                return immediateFlusher.uploadUpTo(target, replayStart);
              },
              Runnable::run);

      // when - separate runs, with the verified tail already at 110 for the second run
      final var second =
          coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 8L), newer).join();
      final var first =
          coordinator.prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), older).join();

      // then
      assertThat(flushedTargets).containsExactly(110L, 80L);
      assertThat(first.backup().descriptor().snapshotId()).isEqualTo(older.snapshotId());
      assertThat(second.backup().descriptor().snapshotId()).isEqualTo(newer.snapshotId());
      assertThat(store.awaited)
          .contains(LOG_ID.snapshotManifestKey(older.snapshotId().orElseThrow()));
    }

    @ParameterizedTest
    @CsvSource({"40, 1", "0, 21"})
    void shouldOmitOnlyAPreRecordPrefixWhenExporterProgressIsUnknown(
        final long processed, final long expectedStart) {
      // given - the snapshot reused an earlier index while exporter progress was unknown
      final var snapshot = local("20-1-%d-0-0".formatted(processed), 20, processed, 0, 0);
      final var descriptor = reserve(7L, snapshot, 60L);
      available(snapshot);
      final var prefix = recordlessSegment(1, 20);
      final var records = segment(21, 90, 1);

      // when
      final var prepared =
          coordinator(90).prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), descriptor).join();

      // then
      assertThat(replayStarts).containsExactly(expectedStart);
      assertThat(prepared.firstLogPosition()).isOne();
      assertThat(store.awaited).contains(records);
      assertThat(store.awaited.contains(prefix)).isEqualTo(processed > 0);
    }

    @ParameterizedTest
    @CsvSource({
      "40, 6, 1, required indices 1 through 110",
      "40, 1, 6, record position 1",
      "0, 21, 2, record position 1"
    })
    void shouldNotTrustVerifiedProgressWithoutExporterCoverage(
        final long processed,
        final long firstIndex,
        final long firstPosition,
        final String missing) {
      // given - even a snapshot before the first record needs position 1 in the uploaded suffix
      final var snapshot = local("20-1-%d-0-0".formatted(processed), 20, processed, 0, 0);
      final var descriptor = reserve(7L, snapshot, 80L);
      available(snapshot);
      segment(firstIndex, 110, firstPosition);
      uploaded(110, 110 - firstIndex + firstPosition, true);

      // when / then
      assertThatThrownBy(
              () ->
                  coordinator(110)
                      .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), descriptor)
                      .join())
          .cause()
          .hasMessageContaining(missing);
    }

    @Test
    void shouldRequireOnlyUnexportedRecordsWhenAFirstBackupReusesACompactedIndex() {
      // given - nothing before index 21 is left, and the exporter resumes at position 41
      final var snapshot = local("20-1-60-40-50", 20, 60, 40, 50);
      final var descriptor = reserve(7L, snapshot, 80L);
      available(snapshot);
      final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 7L);
      final var incomplete = segment(21, 110, 42);

      // when / then - the record at position 41 is missing
      assertThatThrownBy(() -> coordinator(110).prepare(backupId, descriptor).join())
          .cause()
          .hasMessageContaining("minimum exported position 40 + 1")
          .hasMessageContaining("not backfilled");

      // when
      memory.delete(incomplete);
      segment(21, 110, 41);
      final var prepared = coordinator(110).prepare(backupId, descriptor).join();

      // then
      assertThat(replayStarts).containsExactly(21L, 21L);
      assertThat(prepared.firstLogPosition()).isEqualTo(41L);
      assertThat(prepared.contiguousWithBackupPosition())
          .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
    }

    @Test
    void shouldExplainMissingHistoryWhenUploadsStartPastRequiredIndex() {
      // given - existing uploads only cover 50..110, while unknown exporter progress needs index 1
      final var snapshot = local("20-1-40-0-0", 20, 40, 0, 0);
      final var descriptor = reserve(7L, snapshot, 80L);
      available(snapshot);
      segment(50, 110, 50);

      // when / then
      assertThatThrownBy(
              () ->
                  coordinator(110)
                      .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), descriptor)
                      .join())
          .cause()
          .hasMessageContaining("20-1-40-0-0")
          .hasMessageContaining("required indices 1 through 110")
          .hasMessageContaining("uploaded suffix covers indices 50 through 110")
          .hasMessageContaining("not backfilled");
    }

    @Test
    void shouldPinTheReplacementBeforeFlushingWhenThePreviousLeaderReservedTheSnapshot() {
      // given
      final var pin = mock(SnapshotReservation.class);
      final var reserving = new CompletableActorFuture<SnapshotReservation>();
      final var handle = prepareAfterFailover(reserving);
      assertThat(flushedTargets).isEmpty();

      // when
      reserving.complete(pin);

      // then
      assertThat(handle.result().join().backup().descriptor().snapshotId())
          .contains("50-1-65-50-55");
      assertThat(replayStarts).containsExactly(51L);
      verify(pin).release();
    }

    @Test
    void shouldReleaseReplacementAfterReplicationFailure() {
      // given
      final var pin = mock(SnapshotReservation.class);
      store.onAwaitReplication =
          () -> {
            throw new IllegalStateException("replication failed");
          };

      // when
      final var handle = prepareAfterFailover(CompletableActorFuture.completed(pin));

      // then
      assertThatThrownBy(handle.result()::join).hasRootCauseMessage("replication failed");
      verify(pin).release();
    }

    @Test
    void shouldReleaseFallbackReservedAfterCancellationWithoutFlushing() {
      // given
      final var pin = mock(SnapshotReservation.class);
      final var reserving = new CompletableActorFuture<SnapshotReservation>();
      final var handle = prepareAfterFailover(reserving);

      // when
      handle.cancel();
      reserving.complete(pin);

      // then
      assertThat(handle.workerExited()).isCompleted();
      assertThat(flushedTargets).isEmpty();
      verify(pin).release();
    }

    private PrepareHandle prepareAfterFailover(
        final CompletableActorFuture<SnapshotReservation> reserving) {
      // Exclude snapshots past the committed target index or the checkpoint position.
      final var replacement = local("50-1-65-50-55", 50, 65, 50, 55);
      when(replacement.reserve()).thenReturn(reserving);
      when(snapshotStore.getReservedSnapshot(7L, "60-1-70-60-65"))
          .thenReturn(CompletableActorFuture.completed(Optional.empty()));
      available(
          replacement,
          local("90-1-75-70-75", 90, 75, 70, 75),
          local("70-1-95-90-95", 70, 95, 90, 95));
      segment(51, 80, 51);
      return coordinator(80)
          .startPrepare(
              new BackupIdentifierImpl(0, PARTITION_ID, 7L),
              new BackupDescriptorImpl(
                  "60-1-70-60-65", 80L, 1, "8.11.0", T0, CheckpointType.MANUAL_BACKUP));
    }

    @Test
    void shouldRequireAndReplicateEarlierExporterRecordsForReservedSnapshot() {
      // given - the standalone suffix starts at 30, but the exporter resumes at position 11
      final var suffix = segment(30, 40, 30);
      uploaded(40, 40, false);
      confirmedBackupPosition = 5L;
      final var backupId = new BackupIdentifierImpl(0, PARTITION_ID, 7L);
      final var descriptor = reserve(7L, local("29-1-35-10-35", 29, 35, 10, 35), 40L);

      // when / then - the snapshot index alone cannot prove exporter coverage
      assertThatThrownBy(() -> coordinator(40).prepare(backupId, descriptor).join())
          .hasCauseInstanceOf(IllegalStateException.class)
          .cause()
          .hasMessageContaining("minimum exported position 10 + 1");

      // when - the store covers the exporter, but not the previous checkpoint
      final var exporter = segment(10, 29, 10);
      final var prepared = coordinator(40).prepare(backupId, descriptor).join();

      // then
      assertThat(prepared.firstLogPosition()).isEqualTo(10L);
      assertThat(prepared.contiguousWithBackupPosition())
          .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
      assertThat(store.awaited).contains(exporter, suffix);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldRejectMismatchedArchiveForReservedSnapshot(final boolean wrongIndex) {
      // given - same ID, but the manifest does not describe the snapshot restore would install
      segment(51, 100, 51);
      final var reserved = local("50-1-65-50-55", 50, 65, 50, 55);
      final var descriptor = reserve(7L, reserved, 80L);
      final var mismatch =
          archived(reserved.getId(), wrongIndex ? 51 : 50, 65, 50, wrongIndex ? 55 : 56);
      doReturn(CompletableFuture.completedFuture(mismatch)).when(uploader).uploadNow(reserved);

      // when / then
      assertThatThrownBy(
              () ->
                  coordinator(90)
                      .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), descriptor)
                      .join())
          .hasCauseInstanceOf(SnapshotNotFoundException.class);
    }

    private BackupDescriptorImpl reserve(
        final long id, final PersistedSnapshot snapshot, final long checkpoint) {
      when(snapshotStore.getReservedSnapshot(id, snapshot.getId()))
          .thenReturn(CompletableActorFuture.completed(Optional.of(snapshot)));
      return new BackupDescriptorImpl(
          Optional.of(snapshot.getId()),
          OptionalLong.of(confirmedBackupPosition),
          checkpoint,
          1,
          "8.11.0",
          T0,
          CheckpointType.MANUAL_BACKUP);
    }

    @Test
    void shouldPrepareManifestReusingArchivedSnapshotAndAwaitingItsDependencies() {
      // given
      final var beforePreviousBackup = segment(1, 20, 1);
      final var endingAtPreviousBackup = segment(21, 25, 21);
      final var intervening = segment(26, 40, 26);
      final var atSnapshot = segment(41, 70, 41);
      final var coveringCheckpoint = segment(71, 120, 71);
      final var pastCheckpoint = segment(121, 200, 121);
      archived("50-1-40-35-38", 50, 40, 35, 38);

      // when
      confirmedBackupPosition = 25L;
      final var prepared = prepare(coordinator(110), 25, 100);

      // then
      final var descriptor = prepared.backup().descriptor();
      assertThat(prepared.backup().snapshot().files()).isEmpty();
      assertThat(prepared.backup().segments().files()).isEmpty();
      assertThat(descriptor.snapshotId()).contains("50-1-40-35-38");
      assertThat(descriptor.firstLogPosition()).hasValue(35L);
      assertThat(descriptor.historyId()).contains(HISTORY_ID);
      assertThat(descriptor.clusterId()).contains(LOG_ID.clusterId());
      assertThat(descriptor.tenantId()).contains(LOG_ID.tenantId());
      assertThat(prepared.firstLogPosition()).isEqualTo(35L);
      assertThat(prepared.contiguousWithBackupPosition()).isEqualTo(25L);
      assertThat(flushedTargets).containsExactly(110L);
      // segments from the one holding the previous checkpoint record up to the checkpoint
      assertThat(store.awaited)
          .contains(
              LOG_ID.historyManifestKey(HISTORY_ID),
              LOG_ID.snapshotManifestKey("50-1-40-35-38"),
              endingAtPreviousBackup,
              intervening,
              atSnapshot,
              coveringCheckpoint)
          .doesNotContain(beforePreviousBackup, pastCheckpoint);
      verifyNoInteractions(snapshotStore);
    }

    @Test
    void shouldUploadLocalSnapshotOnDemandWhenNoArchivedSnapshotQualifies() {
      // given - the uploaded log does not start at index 1, so a snapshot is required
      segment(30, 100, 30);
      final var snapshot = local("50-1-40-30-35", 50, 40, 30, 35);
      available(snapshot);
      uploaded(100, 90, true);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      verify(uploader).uploadNow(snapshot);
      assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-40-30-35");
      assertThat(prepared.firstLogPosition()).isEqualTo(30L);
      assertThat(prepared.contiguous()).isFalse();
      assertThat(store.awaited).contains(LOG_ID.snapshotManifestKey("50-1-40-30-35"));
    }

    @Test
    void shouldUploadNewestLocalSnapshotNotPurgedBeforeItsUpload() {
      // given - the newest snapshot is purged; two remain at the same index and term
      segment(30, 100, 30);
      final var purged = local("60-1-45-30-35", 60, 45, 30, 35);
      final var older = local("50-1-40-30-35", 50, 40, 30, 35);
      final var newer = local("50-1-41-30-35", 50, 41, 30, 35);
      doReturn(CompletableFuture.failedFuture(new SnapshotNotFoundException("purged")))
          .when(uploader)
          .uploadNow(purged);
      available(older, purged, newer);
      uploaded(100, 90, true);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("50-1-41-30-35");
      final var uploads = inOrder(uploader);
      uploads.verify(uploader).uploadNow(purged);
      uploads.verify(uploader).uploadNow(newer);
      verify(uploader, never()).uploadNow(older);
    }

    @Test
    void shouldFailWhenOnDemandSnapshotUploadFails() {
      // given
      segment(30, 100, 30);
      final var snapshot = local("50-1-40-30-35", 50, 40, 30, 35);
      final var failure = new UncheckedIOException(new java.io.IOException("store unavailable"));
      doReturn(CompletableFuture.failedFuture(failure)).when(uploader).uploadNow(snapshot);
      available(snapshot);
      uploaded(100, 90, true);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80)).hasCause(failure);
    }

    @Test
    void shouldUploadReceivedBootstrapSnapshotAlthoughLogCoversFromIndexOne() {
      // given - a scaled up partition's bootstrap snapshot holds state its log does not, and the
      // store only reports it as its latest snapshot
      segment(1, 100, 1);
      final var bootstrap = local("10-1-5-5-5", 10, 5, 5, 5);
      when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.of(bootstrap));
      uploaded(100, 100, true);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("10-1-5-5-5");
    }

    @Test
    void shouldFailInsteadOfBackingUpWithoutSnapshotWhenLocalSnapshotsCannotBackIt() {
      // given - the log covers from index 1, but the local snapshot does not strictly precede the
      // checkpoint, and without an uploader no local snapshot can be archived
      segment(1, 100, 1);
      available(local("90-1-80-80-80", 90, 80, 80, 80));
      final var withoutUploader =
          new StreamingBackupCoordinator(
              PARTITION_ID,
              store,
              archive,
              snapshotStore,
              HISTORY,
              uploadProgress,
              () -> 90L,
              immediateFlusher,
              null,
              Runnable::run);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .hasCauseInstanceOf(SnapshotNotFoundException.class)
          .cause()
          .hasMessageContaining("local snapshots [90-1-80-80-80] exist");
      available(local("50-1-40-40-40", 50, 40, 40, 40));
      assertThatThrownBy(() -> prepare(withoutUploader, -1, 80))
          .hasCauseInstanceOf(SnapshotNotFoundException.class)
          .cause()
          .hasMessageContaining("none can be uploaded");
    }

    @Test
    void shouldPrepareWithoutSnapshotWhenPartitionHasNone() {
      // given
      segment(1, 100, 1);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).isEmpty();
      assertThat(prepared.firstLogPosition()).isOne();
    }

    @Test
    void shouldRejectMissingReplayEntryEvenWhenExporterPositionsAreAdjacent() {
      // given - position 30 follows the exporter's position, but Raft index 29 is missing
      segment(30, 100, 30);
      final var descriptor = reserve(7L, local("28-1-29-29-29", 28, 29, 29, 29), 80L);

      // when / then
      assertThatThrownBy(
              () ->
                  coordinator(90)
                      .prepare(new BackupIdentifierImpl(0, PARTITION_ID, 7L), descriptor)
                      .join())
          .hasCauseInstanceOf(SnapshotNotFoundException.class)
          .cause()
          .hasMessageContaining("required indices 29 through 90");
    }

    @Test
    void shouldFailWithoutSnapshotWhenLogStartsPastIndexOne() {
      // given
      segment(30, 100, 30);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .hasCauseInstanceOf(SnapshotNotFoundException.class)
          .cause()
          .hasMessageContaining("checkpoint position 80")
          .hasMessageContaining("required indices 1 through 90");
    }

    @Test
    void shouldSelectOnlySnapshotsOfTheActiveHistoryOrUntaggedOnItsLineage() {
      // given - the newest snapshot belongs to another history
      segment(1, 100, 1);
      archive(manifest("60-1-50-50-50", 60, 50, 50, 50, Optional.of(OTHER_HISTORY_ID)));
      archive(manifest("40-1-30-30-30", 40, 30, 30, 30, Optional.empty()));

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("40-1-30-30-30");
    }

    @Test
    void shouldAcceptArchivedSnapshotAtTheRequiredIndex() {
      // given
      segment(1, 100, 1);
      archived("at-target", 90, 70, 70, 70);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("at-target");
    }

    @Test
    void shouldUploadLocalSnapshotAtButNotBeyondTheRequiredIndex() {
      // given
      segment(1, 100, 1);
      final var beyond = local("beyond", 91, 71, 71, 71);
      available(beyond, local("at-target", 90, 70, 70, 70));

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("at-target");
      verify(uploader, never()).uploadNow(beyond);
    }

    @Test
    void shouldReuseSnapshotArchivedLastByUploaderWithoutListingTheArchive() {
      // given - the exporter needs a segment before the standalone tail
      final var exporterLog = segment(1, 60, 1);
      segment(61, 100, 61);
      final var last = archived("recent", 60, 50, 50, 50);
      when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(last));

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("recent");
      assertThat(store.listedPrefixes)
          .noneMatch(prefix -> prefix.startsWith(LOG_ID.snapshotsPrefix()));
      assertThat(store.awaited).contains(LOG_ID.snapshotManifestKey("recent"), exporterLog);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"deleted", "replaced", "wrong-history", "past-target", "past-checkpoint", "gap"})
    void shouldScanArchiveWhenUploaderSnapshotCannotBackCheckpoint(final String reason) {
      // given - only the tail after index 60 is available
      segment(61, 100, 61);
      final var cached =
          switch (reason) {
            case "deleted" -> manifest("last", 70, 50, -1, 50, Optional.of(HISTORY_ID));
            case "replaced" -> {
              archived("last", 70, 80, -1, 80);
              yield manifest("last", 70, 50, -1, 50, Optional.of(HISTORY_ID));
            }
            case "wrong-history" -> {
              final var other = manifest("last", 70, 50, -1, 50, Optional.of(OTHER_HISTORY_ID));
              archive(other);
              yield other;
            }
            case "past-target" -> archived("last", 91, 50, -1, 50);
            case "past-checkpoint" -> archived("last", 70, 80, -1, 80);
            case "gap" -> {
              // Missing indices 51..60 rule this out before reading the corrupt manifest.
              memory.put(LOG_ID.snapshotManifestKey("last"), new byte[0]);
              yield manifest("last", 50, 50, -1, 50, Optional.of(HISTORY_ID));
            }
            default -> throw new AssertionError(reason);
          };
      when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(cached));
      archived("usable", 60, 55, -1, 55);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("usable");
      assertThat(store.listedPrefixes).contains(LOG_ID.snapshotManifestsPrefix());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 10})
    void shouldFallBackWhenTheCachedSnapshotLacksExporterCoverage(final long exported) {
      // given - the standalone tail is intact, but the exporter needs older records
      segment(61, 100, 61);
      final var last = archived("last", 60, 60, exported, 60);
      when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(last));
      archived("newer", 70, 70, 65, 70);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("newer");
    }
  }

  @Nested
  final class Failures {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldFailBackupWhoseHistoryManifestIsMissingOrCorrupt(final boolean missing) {
      // given
      segment(1, 100, 1);
      if (missing) {
        memory.delete(LOG_ID.historyManifestKey(HISTORY_ID));
      } else {
        memory.put(LOG_ID.historyManifestKey(HISTORY_ID), "{".getBytes(StandardCharsets.UTF_8));
      }

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .hasCauseInstanceOf(BackupLogException.class);
      assertThat(store.awaited).isEmpty();
    }

    @Test
    void shouldFailWhenUploadIsDeferredForMissingClusterIdentity() {
      // given
      segment(1, 100, 1);
      final var coordinator =
          coordinator(
              position -> CompletableFuture.completedFuture(90L),
              (target, replayStart) ->
                  CompletableActorFuture.completed(UploadResult.Deferred.INSTANCE),
              Runnable::run);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator, -1, 80))
          .hasCauseInstanceOf(IllegalStateException.class)
          .cause()
          .hasMessageContaining("cluster identity is not yet available");
    }

    @Test
    void shouldPrepareAfterFailoverOnceTheCheckpointPositionIsVerified() {
      // given - the recovered index alone cannot confirm a checkpoint
      segment(1, 5, 1);
      recordlessSegment(6, 7);
      when(uploadProgress.verified())
          .thenReturn(Optional.of(UploadedPosition.withoutRecords(HISTORY_ID.toString(), 7, true)));
      assertThatThrownBy(() -> prepare(coordinator(7), -1, 5))
          .cause()
          .hasMessageContaining("has not reached checkpoint position 5");

      // when - the next application entry carries a new checkpoint
      segment(8, 8, 6);
      uploaded(8, 6, true);
      final var prepared = prepare(coordinator(8), -1, 6);

      // then
      assertThat(prepared.backup().descriptor().checkpointPosition()).isEqualTo(6L);
    }

    @Test
    void shouldFailWhenUploadedLogHasNotReachedCheckpoint() {
      // given
      segment(1, 100, 1);
      uploaded(100, 79, true);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .hasCauseInstanceOf(IllegalStateException.class)
          .cause()
          .hasMessageContaining("has not reached checkpoint position 80");
    }

    @Test
    void shouldFailBackupWhoseUploadedLogStartsPastTheExportedPosition() {
      // given - log uploads started at index 30 (position 36), after the snapshot at index 29
      // whose lagging exporter still needs position 11
      segment(30, 40, 36);
      archived("29-1-35-10-35", 29, 35, 10, 35);
      uploaded(40, 46, true);

      // when / then - a restored partition's exporter could not resume from position 11
      assertThatThrownBy(() -> prepare(coordinator(34), 25, 40))
          .hasCauseInstanceOf(IllegalStateException.class)
          .cause()
          .hasMessageContaining("start at position 36")
          .hasMessageContaining("minimum exported position 10 + 1");
    }
  }

  @Nested
  final class FirstLogPosition {

    @Test
    void shouldAcceptSnapshotBeforeTheFirstRecordWhenUploadsStartAfterIt() {
      // given - only a recordless Raft entry precedes the uploaded log
      final var snapshot = archived("before-records", 1, 0, 0, 0);
      when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(snapshot));
      final var tail = segment(2, 90, 1);

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.firstLogPosition()).isOne();
      assertThat(prepared.backup().descriptor().snapshotId()).contains(snapshot.snapshotId());
      assertThat(store.awaited).contains(tail);
      assertThat(store.listedPrefixes).doesNotContain(LOG_ID.snapshotManifestsPrefix());
    }

    @Test
    void shouldRejectSnapshotBeforeTheFirstRecordWhenPositionOneIsMissing() {
      // given
      archived("before-records", 1, 0, 0, 0);
      segment(2, 90, 2);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .cause()
          .hasMessageContaining("requires continuous exporter coverage from index 1");
    }

    @Test
    void shouldRequireIndexOneEvenWhenTheFirstRecordIsPresentForANewExporter() {
      // given - the first record follows recordless entries
      final var start = recordlessSegment(1, 10);
      segment(11, 100, 1);
      archived("new-exporter", 60, 50, 0, 50);
      final var coordinator = coordinator(90);

      // when / then
      assertThat(prepare(coordinator, -1, 70).firstLogPosition()).isOne();
      assertThat(store.awaited).contains(start);
      memory.delete(start);
      confirmedBackupPosition = 70L;
      assertThatThrownBy(() -> prepare(coordinator, 70, 80))
          .cause()
          .hasMessageContaining("requires continuous exporter coverage from index 1");
    }

    @Test
    void shouldClaimUploadedLogStartingRightAfterTheExportedPosition() {
      // given
      segment(11, 40, 11);
      archived("10-1-10-10-10", 10, 10, 10, 10);
      uploaded(40, 40, true);

      // when
      final var prepared = prepare(coordinator(34), -1, 34);

      // then
      assertThat(prepared.firstLogPosition()).isEqualTo(11L);
      assertThat(prepared.backup().descriptor().firstLogPosition()).hasValue(11L);
    }

    @Test
    void shouldClaimAndAwaitLaggingExporterPositionsCoveredByTheUploadedLog() {
      // given - the uploaded log covers the lagging exporter position 10 of the snapshot at 29
      final var beforeExporter = segment(1, 9, 1);
      final var laggingExporter = segment(10, 29, 10);
      final var tail = segment(30, 40, 36);
      archived("29-1-35-10-35", 29, 35, 10, 35);
      uploaded(40, 46, true);

      // when
      final var prepared = prepare(coordinator(34), -1, 40);

      // then
      assertThat(prepared.firstLogPosition()).isEqualTo(10L);
      assertThat(store.awaited).contains(laggingExporter, tail).doesNotContain(beforeExporter);
    }

    @Test
    void shouldDeriveFirstLogPositionFromRetainedSegmentWhenSnapshotIndexIsCapped() {
      // given - upload progress capped the snapshot at index 50 while its positions are at 400
      segment(1, 40, 1);
      segment(41, 500, 41);
      archived("50-1-400-380-390", 50, 400, 380, 390);
      uploaded(500, 500, true);

      // when
      final var prepared = prepare(coordinator(450), -1, 450);

      // then - the segment holding index 51 starts at position 41
      assertThat(prepared.firstLogPosition()).isEqualTo(41L);
    }

    @Test
    void shouldComputeStandaloneFirstLogPositionFromSnapshotBoundaries() {
      assertThat(StreamingBackupCoordinator.computeFirstLogPosition(null)).isOne();
      assertThat(computeFor(manifest("0-1-0-0-0", 0, 50, 40, 45, Optional.empty()))).isOne();
      // an exporter that exported nothing yet needs the log from the start
      assertThat(computeFor(manifest("10-1-50-0-45", 10, 50, 0, 45, Optional.empty()))).isOne();
      assertThat(computeFor(manifest("10-1-50-40-45", 10, 50, 40, 45, Optional.empty())))
          .isEqualTo(40);
      assertThat(computeFor(manifest("10-1-30-40-45", 10, 30, 40, 45, Optional.empty())))
          .isEqualTo(30);
      assertThat(
              StreamingBackupCoordinator.computeFirstLogPosition(
                  manifest("10-1-50-40-45", 10, 50, 40, 45, Optional.empty()), OptionalLong.of(20)))
          .isEqualTo(20);
    }

    private static long computeFor(final SnapshotManifest manifest) {
      return StreamingBackupCoordinator.computeFirstLogPosition(manifest);
    }
  }

  @Nested
  final class Continuity {

    @Test
    void shouldProbeAndAwaitOnlyNewSegmentsIncludingAfterASpanningSegment() {
      // given - the lagging exporter needs a segment before the standalone tail
      final var exporter = segment(1, 20, 1);
      final var snapshot = archived("shared", 40, 40, 15, 20);
      final var middle = segment(21, 40, 21);
      final var spanning = segment(41, 80, 41);
      final var coordinator =
          coordinator(CompletableFuture::completedFuture, immediateFlusher, Runnable::run);
      prepare(coordinator, -1, 50);
      assertThat(store.awaited).contains(exporter, middle, spanning);
      store.probed.clear();
      store.awaited.clear();

      // when - both checkpoints are covered by the same segment
      confirmedBackupPosition = 50L;
      final var second = prepare(coordinator, 50, 70);

      // then
      assertThat(second.firstLogPosition()).isEqualTo(15);
      assertThat(second.contiguousWithBackupPosition()).isEqualTo(50);
      assertThat(store.probed).isEmpty();
      assertThat(store.awaited)
          .containsExactly(
              LOG_ID.historyManifestKey(HISTORY_ID),
              LOG_ID.snapshotManifestKey(snapshot.snapshotId()));

      // when - only the new suffix needs probing and replication
      store.awaited.clear();
      final var next = segment(81, 120, 81);
      confirmedBackupPosition = 70L;
      final var third = prepare(coordinator, 70, 110);

      // then
      assertThat(third.firstLogPosition()).isEqualTo(15);
      assertThat(third.contiguousWithBackupPosition()).isEqualTo(70);
      assertThat(store.probed).containsOnly(next);
      assertThat(store.awaited)
          .containsExactly(
              LOG_ID.historyManifestKey(HISTORY_ID),
              LOG_ID.snapshotManifestKey(snapshot.snapshotId()),
              next);
    }

    @Test
    void shouldReuseCoverageAtBothPageBoundaries() {
      // given - the first index of the last segment is the required index
      segment(1, 49, 1);
      segment(50, 60, 50);
      final var coordinator = coordinator(50);
      prepare(coordinator, -1, 49);
      store.probed.clear();

      // when - still starting at index 1
      confirmedBackupPosition = 49L;
      prepare(coordinator, 49, 50);

      // then
      assertThat(store.probed).isEmpty();
    }

    @Test
    void shouldReuseAFullPageBeforeTheStandaloneTailOnlyWithAGapFreeBridge() {
      // given - the exporter needs the entire cached page, well before the snapshot
      final var page = LongStream.rangeClosed(1, 1_000).mapToObj(i -> segment(i, i, i)).toList();
      final var bridge = segment(1_001, 1_500, 1_001);
      final var tail = segment(1_501, 2_000, 1_501);
      archived("shared", 1_500, 1_500, 1, 1_500);
      uploaded(2_000, 2_000, true);
      final var coordinator = coordinator(2_000);
      prepare(coordinator, -1, 1_800);
      store.probed.clear();
      store.awaited.clear();

      // when
      confirmedBackupPosition = 1_800L;
      final var second = prepare(coordinator, 1_800, 1_900);

      // then
      assertThat(second.firstLogPosition()).isOne();
      assertThat(store.probed).containsOnly(bridge, tail);
      assertThat(store.awaited).contains(bridge, tail).doesNotContainAnyElementsOf(page);

      memory.delete(bridge);
      confirmedBackupPosition = 1_900L;
      assertThatThrownBy(() -> prepare(coordinator, 1_900, 2_000))
          .cause()
          .hasMessageContaining("minimum exported position 1 + 1");
    }

    @Test
    void shouldNotReuseAnUnreplicatedTailAfterFailure() {
      // given
      final var coordinator = coordinator(100);
      final var key = segment(1, 100, 1);
      store.onAwaitReplication =
          () -> {
            throw new IllegalStateException("replication failed");
          };
      assertThatThrownBy(() -> prepare(coordinator, -1, 90))
          .hasRootCauseMessage("replication failed");
      store.onAwaitReplication = () -> {};
      store.probed.clear();

      // when
      prepare(coordinator, -1, 90);

      // then
      assertThat(store.probed).contains(key);
      assertThat(store.awaited).contains(key);
    }

    @Test
    void shouldDetectDeletedPrefixAndAwaitReplacementEvenAtSameIndices() {
      // given
      final var coordinator =
          coordinator(CompletableFuture::completedFuture, immediateFlusher, Runnable::run);
      final var original = segment(1, 50, 1);
      prepare(coordinator, -1, 50);
      memory.delete(original);
      final var next = segment(51, 100, 51);
      store.awaited.clear();

      // when - the prefix no longer exists
      confirmedBackupPosition = 50L;
      assertThatThrownBy(() -> prepare(coordinator, 50, 100))
          .hasRootCauseInstanceOf(SnapshotNotFoundException.class);

      // then - the same indices under a different immutable key need their own wait
      final var replacement = segment(1, 50, 1);
      prepare(coordinator, 50, 100);
      assertThat(store.probed).contains(replacement);
      assertThat(store.awaited).contains(replacement, next);
    }

    @Test
    void shouldNotBridgeMissingIndicesAfterReplicatedPrefix() {
      // given
      final var coordinator =
          coordinator(CompletableFuture::completedFuture, immediateFlusher, Runnable::run);
      segment(1, 50, 1);
      prepare(coordinator, -1, 50);
      segment(52, 100, 51);
      confirmedBackupPosition = 50L;

      // when - then
      assertThatThrownBy(() -> prepare(coordinator, 50, 99))
          .hasRootCauseInstanceOf(SnapshotNotFoundException.class);
    }

    @Test
    void shouldNotLinkToCheckpointMissingFromConfiguredStore() {
      // given - the uploaded log reaches the old checkpoint but the backup was not copied
      segment(1, 100, 1);
      uploaded(100, 100, false);

      // when
      final var prepared = prepare(coordinator(100), 50, 90);

      // then
      assertThat(prepared.contiguousWithBackupPosition())
          .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
    }

    @Test
    void shouldStartNewRangeAfterUploadGapAndContinueItOnceGapFree() {
      // given - indices 51..99 were never uploaded between backup 1 (50) and backup 2 (140)
      segment(1, 50, 1);
      segment(100, 150, 100);
      archived("110-1-110-110-110", 110, 110, 110, 110);
      uploaded(150, 150, false);
      final var coordinator = coordinator(150);

      // when
      confirmedBackupPosition = 50L;
      final var backup2 = prepare(coordinator, 50, 140);

      // then
      assertThat(backup2.contiguousWithBackupPosition()).isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);

      // when - gap-free uploads continue, while upload progress still reports the old gap
      segment(151, 250, 151);
      archived("200-1-200-200-200", 200, 200, 200, 200);
      uploaded(250, 250, false);
      confirmedBackupPosition = 140L;
      final var backup3 = prepare(coordinator(250), 140, 240);

      // then - the object store proves that backup 3 continues backup 2
      assertThat(backup3.contiguousWithBackupPosition()).isEqualTo(140L);
      assertThat(backup3.firstLogPosition()).isEqualTo(151L);
    }

    @Test
    void shouldNotClaimContinuityWhenRecordlessEntriesBetweenAdjacentPositionsAreMissing() {
      // given - the previous checkpoint is the record at index 50; indices 51..55 held only
      // record-less entries and are missing, so the next uploaded position looks adjacent
      segment(1, 50, 1);
      segment(56, 120, 51);
      archived("80-1-75-70-72", 80, 75, 70, 72);
      uploaded(120, 115, true);

      // when
      confirmedBackupPosition = 50L;
      final var prepared = prepare(coordinator(110), 50, 100);

      // then
      assertThat(prepared.firstLogPosition()).isEqualTo(51L);
      assertThat(prepared.contiguousWithBackupPosition())
          .isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);
    }

    @Test
    void shouldClaimContinuityThroughRecordlessSegmentsFromIndexOne() {
      // given - only record-less entries were uploaded since the previous backup's checkpoint
      recordlessSegment(1, 100);
      when(uploadProgress.verified())
          .thenReturn(
              Optional.of(UploadedPosition.withoutRecords(HISTORY_ID.toString(), 100, true)));
      final var coordinator =
          coordinator(
              position -> CompletableFuture.completedFuture(100L), immediateFlusher, Runnable::run);

      // when
      confirmedBackupPosition = 20L;
      final var prepared = prepare(coordinator, 20, -1);

      // then
      assertThat(prepared.contiguousWithBackupPosition()).isEqualTo(20L);
    }

    @Test
    void shouldNotClaimContinuityThroughLogReplicatedOnlyByOverlappingLaterBackup() {
      // given - ten-entry segments where index equals position, and snapshots at 40, 120, and 200
      final List<String> segments = new ArrayList<>();
      for (long first = 1; first <= 241; first += 10) {
        segments.add(segment(first, first + 9, first));
      }
      for (final long index : List.of(40L, 120L, 200L)) {
        archived("%d-1-%d-%d-%d".formatted(index, index, index, index), index, index, index, index);
      }
      uploaded(250, 250, true);
      final var coordinator =
          coordinator(CompletableFuture::completedFuture, immediateFlusher, Runnable::run);

      // when - backup 2 (130) prepares before backup 1 (60) is confirmed, so it only replicates
      // the tail after the snapshot at 120; then backup 1 prepares
      prepare(coordinator, -1, 130);
      prepare(coordinator, -1, 60);
      store.awaited.clear();
      confirmedBackupPosition = 60L;
      final var backup3 = prepare(coordinator, 60, 240);

      // then - continuity with backup 1 awaits the log between it and backup 2
      assertThat(backup3.contiguousWithBackupPosition()).isEqualTo(60L);
      assertThat(store.awaited).contains(segments.get(6), segments.get(11), segments.get(12));
    }
  }

  @Nested
  final class Lifecycle {

    @Test
    void shouldFlushTheLogOnlyOnceTheCheckpointIsCommittedDelegatingEachFlush() {
      // given
      segment(1, 100, 1);
      final var commits = new CopyOnWriteArrayList<CompletableFuture<Long>>();
      final var coordinator =
          coordinator(
              position -> {
                final var commit = new CompletableFuture<Long>();
                commits.add(commit);
                return commit;
              },
              immediateFlusher,
              Runnable::run);

      // when
      final var first = start(coordinator, -1, 70);
      final var second = start(coordinator, -1, 80);

      // then
      assertThat(flushedTargets).isEmpty();
      assertThat(first.checkpointCommitted()).isNotDone();

      // when
      commits.get(0).complete(85L);
      commits.get(1).complete(90L);

      // then - every preparation flushes through its own target; the flusher coalesces them
      assertThat(first.checkpointCommitted()).isCompleted();
      assertThat(flushedTargets).containsExactly(85L, 90L);
      assertThat(first.result().join().backup().descriptor().checkpointPosition()).isEqualTo(70);
      assertThat(second.result().join().backup().descriptor().checkpointPosition()).isEqualTo(80);
      assertThat(second.workerExited()).isCompleted();
    }

    @Test
    void shouldStartNoFlushWhenCancelledBeforeOrRightAfterTheCheckpointCommits() {
      // given
      final var commit = new CompletableFuture<Long>();
      final var coordinator = coordinator(position -> commit, immediateFlusher, Runnable::run);
      final var cancelledWhileWaiting = start(coordinator, -1, 80);
      final var committedThenCancelled = coordinator(90);

      // when
      cancelledWhileWaiting.cancel();
      final var handle = start(committedThenCancelled, -1, 80);

      // then
      assertThat(commit).isCancelled();
      assertThat(cancelledWhileWaiting.workerExited()).isCompleted();
      assertThat(cancelledWhileWaiting.result()).isCompletedExceptionally();
      assertThat(handle.result()).isNotCancelled();

      // when - a listener cancels as soon as the checkpoint is committed
      final var commitOnListening = new CompletableFuture<Long>();
      final var listening =
          coordinator(position -> commitOnListening, immediateFlusher, Runnable::run);
      flushedTargets.clear();
      final var cancelledOnCommit = start(listening, -1, 80);
      cancelledOnCommit.checkpointCommitted().thenRun(cancelledOnCommit::cancel);
      commitOnListening.complete(90L);
      cancelledOnCommit.workerExited().join();

      // then
      assertThat(cancelledOnCommit.result()).isCompletedExceptionally();
      assertThat(flushedTargets).isEmpty();
    }

    @Test
    void shouldExitOnlyOnceTheFlushInFlightSettlesWhenCancelled() {
      // given
      final var flush = new CompletableActorFuture<UploadResult>();
      final var coordinator =
          coordinator(
              position -> CompletableFuture.completedFuture(90L),
              (target, replayStart) -> flush,
              Runnable::run);
      final var handle = start(coordinator, -1, 80);

      // when
      handle.cancel();

      // then
      assertThat(handle.result()).isCancelled();
      assertThat(handle.workerExited()).isNotDone();

      // when
      flush.complete(new UploadResult.UpToDate(90));

      // then - the worker never ran
      assertThat(handle.workerExited()).isCompleted();
      assertThat(store.awaited).isEmpty();
    }

    @Test
    void shouldDropCancelledPreparationFromTheExecutorQueue() throws Exception {
      // given - the executor's only slot is taken
      segment(1, 100, 1);
      final var release = new CountDownLatch(1);
      try (final var executor = new BoundedVirtualThreadExecutor("test-", 1)) {
        executor.execute(() -> awaitUninterruptibly(release));
        final var handle =
            start(
                coordinator(
                    position -> CompletableFuture.completedFuture(90L), immediateFlusher, executor),
                -1,
                80);
        assertThat(executor.queuedTaskCount()).isOne();

        // when
        handle.cancel();

        // then
        assertThat(executor.queuedTaskCount()).isZero();
        assertThat(handle.workerExited()).isCompleted();
        assertThat(handle.result()).isCompletedExceptionally();
        release.countDown();
      }
    }

    @Test
    void shouldInterruptRunningWorkerOnCancelAndExitOnlyAfterIt() throws Exception {
      // given - the worker blocks while awaiting replication until interrupted
      segment(1, 100, 1);
      final var blocked = new CountDownLatch(1);
      final var interrupted = new CountDownLatch(1);
      store.onAwaitReplication =
          () -> {
            blocked.countDown();
            try {
              new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
              interrupted.countDown();
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
          };
      try (final var executor = new BoundedVirtualThreadExecutor("test-", 2)) {
        final var handle =
            start(
                coordinator(
                    position -> CompletableFuture.completedFuture(90L), immediateFlusher, executor),
                -1,
                80);
        assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();

        // when
        handle.cancel();

        // then
        handle.workerExited().get(10, TimeUnit.SECONDS);
        assertThat(interrupted.getCount()).isZero();
        assertThat(handle.result()).isCompletedExceptionally();
      }
    }

    @Test
    void shouldProbeSegmentTailsInParallelOnTheWorkerExecutor() throws Exception {
      // given - every tail read waits until three of them run at once, which only works if the
      // probes run on the executor next to the worker rather than one after another on it
      for (long first = 1; first <= 71; first += 10) {
        segment(first, first + 9, first);
      }
      uploaded(80, 80, true);
      final var concurrentReads = new CountDownLatch(3);
      store.onGetRange =
          () -> {
            concurrentReads.countDown();
            try {
              if (!concurrentReads.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Expected tail reads to run concurrently");
              }
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
          };

      // when
      final PreparedBackup prepared;
      try (final var executor = new BoundedVirtualThreadExecutor("test-", 4)) {
        prepared =
            prepare(
                coordinator(
                    position -> CompletableFuture.completedFuture(80L), immediateFlusher, executor),
                -1,
                70);
      }

      // then
      assertThat(prepared.firstLogPosition()).isOne();
    }

    private static void awaitUninterruptibly(final CountDownLatch latch) {
      try {
        latch.await();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Records awaited replications and listings, and lets tests block reads or replication. */
  private static final class RecordingStore extends ForwardingObjectStore {

    private final List<String> awaited = new CopyOnWriteArrayList<>();
    private final List<String> probed = new CopyOnWriteArrayList<>();
    private final List<String> listedPrefixes = new CopyOnWriteArrayList<>();
    private volatile Runnable onAwaitReplication = () -> {};
    private volatile Runnable onGetRange = () -> {};

    private RecordingStore(final InMemoryObjectStore delegate) {
      super(delegate);
    }

    @Override
    public void awaitReplication(final Collection<String> keys) {
      onAwaitReplication.run();
      awaited.addAll(keys);
      super.awaitReplication(keys);
    }

    @Override
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      if (key.endsWith(".seg")) {
        probed.add(key);
        onGetRange.run();
      }
      return super.getRange(key, offset, length);
    }

    @Override
    public List<io.camunda.zeebe.backup.api.StoredObject> list(
        final String prefix,
        final @org.jspecify.annotations.Nullable String startAfter,
        final int limit) {
      listedPrefixes.add(prefix);
      return super.list(prefix, startAfter, limit);
    }
  }
}

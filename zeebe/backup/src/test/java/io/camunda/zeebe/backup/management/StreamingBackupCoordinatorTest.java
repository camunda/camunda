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

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.log.TestBackupLog;
import io.camunda.zeebe.backup.maintenance.CatalogFixture;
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
  private final LogFlusher immediateFlusher =
      target -> {
        flushedTargets.add(target);
        return CompletableActorFuture.completed(new UploadResult.UpToDate(target));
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
    when(uploadProgress.current())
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

  @Test
  void shouldRejectStaleCacheAndUnknownExporterEvenWhenPreparationSucceeds() {
    // given: the bucket still has all the old dependencies
    final var oldest = segment(1, 20, 1);
    segment(21, 50, 21);
    segment(51, 120, 51);
    final var cached = archived("10-1-10-10-0", 10, 10, 10, 10);
    archived("50-1-50-50-0", 50, 50, 50, 50);
    final var partition = new CatalogFixture(memory, LOG_ID, HISTORY_ID);
    final var confirmed = prepare(coordinator(70), -1, 70);
    partition.confirm(80, confirmed).run();
    partition.delete(81, 70).run();

    // when: after the final inventory both preparations succeed, but neither can commit
    final var backups = mock(BackupStore.class);
    when(backups.objectStore()).thenReturn(memory);
    new CatalogFixture(memory, LOG_ID, HISTORY_ID)
        .sweep(
            backups,
            () -> {
              when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(cached));
              final var stale = prepare(coordinator(90), -1, 90);
              when(uploader.lastArchivedSnapshot()).thenReturn(Optional.empty());
              archived("50-1-55-0-0", 50, 55, 0, 55);
              final var unknown = prepare(coordinator(100), -1, 100);
              assertThat(stale.snapshotIndex()).isEqualTo(10);
              assertThat(unknown.snapshotIndex()).isEqualTo(confirmed.snapshotIndex());
              assertThat(unknown.requiredSegmentEnd()).hasValue(1);
              assertThatThrownBy(() -> partition.confirm(110, stale))
                  .hasMessageContaining("Regressing");
              assertThatThrownBy(() -> partition.confirm(111, unknown))
                  .hasMessageContaining("Regressing");
            });

    // then: the sweep really did reclaim each rejected proposal's dependency
    assertThat(memory.head(LOG_ID.snapshotManifestKey(cached.snapshotId()))).isEmpty();
    assertThat(memory.head(oldest)).isEmpty();
    assertThat(partition.backups()).isEmpty();
  }

  @Test
  void shouldExcludePredecessorReadsButKeepRecordlessTailAndExporterDependencies() {
    // given
    segment(1, 20, 1);
    segment(21, 50, 21);
    recordlessSegment(51, 60);
    segment(61, 120, 51);
    archived("50-1-50-40-0", 50, 50, 40, 50);

    // when
    final var spanning = prepare(coordinator(90), 10, 80);
    final var standalone = prepare(coordinator(90), -1, 80);

    // then
    assertThat(spanning.contiguous()).isTrue();
    assertThat(spanning.snapshotIndex()).isEqualTo(50);
    assertThat(spanning.requiredSegmentEnd())
        .hasValue(50)
        .isEqualTo(standalone.requiredSegmentEnd());
  }

  @Test
  void shouldProveReplayOnlyOnceTheUploadTargetExtendsPastTheSnapshot() {
    // given - the exporter position is covered but restore would start its walk at index 51
    segment(1, 50, 1);
    archived("50-1-40-40-0", 50, 40, 40, 40);
    uploaded(50, 50, true);

    // when / then
    assertThat(prepare(coordinator(50), -1, 50).requiredSegmentEnd()).isEmpty();

    // A single replay index suffices, but the exporter still needs the segment ending at 50.
    segment(51, 51, 51);
    uploaded(51, 51, true);
    assertThat(prepare(coordinator(51), -1, 51).requiredSegmentEnd()).hasValue(50);
  }

  @Test
  void shouldKeepRecordlessTailBeforeTheFirstAvailableRecord() {
    // given: the object containing position 50 is gone
    recordlessSegment(51, 60);
    segment(61, 120, 51);
    archived("50-1-50-50-0", 50, 50, 50, 50);

    // when
    final var prepared = prepare(coordinator(90), -1, 80);

    // then
    assertThat(prepared.firstLogPosition()).isEqualTo(51);
    assertThat(prepared.requiredSegmentEnd()).hasValue(51);
  }

  @Test
  void shouldAdmitAPreRecordSnapshotWhenUploadsStartAtItsTail() {
    // given: there is no log object at the bootstrap snapshot's index
    archived("1-1-0-0-0", 1, 0, 0, 0);
    segment(2, 120, 1);

    // when
    final var prepared = prepare(coordinator(90), -1, 80);

    // then: restore starts at index 2, but retention still protects everything from index 1
    assertThat(
            new BackupLogView(memory)
                .streamStartTowardPosition(LOG_ID, HISTORY_ID, prepared.firstLogPosition(), 2))
        .isEqualTo(2);
    assertThat(prepared.requiredSegmentEnd()).hasValue(1);
    new CatalogFixture(memory, LOG_ID, HISTORY_ID).confirm(100, prepared);
  }

  @Test
  void shouldRequirePositionOneEvenForAPreRecordSnapshot() {
    // given
    archived("1-1-0-0-0", 1, 0, 0, 0);
    segment(2, 120, 2);

    // when / then
    assertThat(prepare(coordinator(90), -1, 80).requiredSegmentEnd()).isEmpty();
  }

  @Test
  void shouldRequireTheFullIndexProofForProcessedSnapshotsWithUnknownExporters() {
    // given: position 1 is present but there is an index gap before it
    archived("50-1-40-0-0", 50, 40, 0, 40);
    segment(11, 50, 1);
    segment(51, 120, 41);

    // when / then
    assertThat(prepare(coordinator(90), -1, 80).requiredSegmentEnd()).isEmpty();
  }

  @Test
  void shouldOnlyCreditAnIntactRecordlessPrefixIfPreparationVerifiedIt() {
    // given: restore can stop at position 1 without reading the intact recordless prefix
    final var prefix = recordlessSegment(1, 10);
    segment(11, 50, 1);
    segment(51, 120, 41);
    archived("50-1-40-0-0", 50, 40, 0, 40);

    // when
    final var split = prepare(coordinator(90), -1, 80);

    // then: presence alone isn't proof; the prefix must have participated in preparation
    assertThat(new BackupLogView(memory).streamStartTowardPosition(LOG_ID, HISTORY_ID, 1, 51))
        .isEqualTo(11);
    assertThat(split.requiredSegmentEnd())
        .isEqualTo(store.awaited.contains(prefix) ? OptionalLong.of(1) : OptionalLong.empty());
  }

  @Test
  void shouldAdmitAProcessedSnapshotWhenCoverageIncludesTheRecordlessPrefix() {
    // given: the segment holding position 1 also proves coverage from index 1
    archived("50-1-49-0-0", 50, 49, 0, 49);
    final var entries = new ArrayList<>(TestBackupLog.entries(2, 1, 49, 0));
    entries.addFirst(TestBackupLog.entry(1, -1, 0, 0, 0));
    final var prefix = TestBackupLog.put(memory, HISTORY_ID, entries);
    segment(51, 120, 50);

    // when
    final var prepared = prepare(coordinator(90), -1, 80);

    // then
    assertThat(store.awaited).contains(prefix);
    assertThat(prepared.requiredSegmentEnd()).hasValue(1);
  }

  @Test
  void shouldNotConfuseFirstIndexWithFirstRecordForUnknownExporter() {
    // given
    recordlessSegment(1, 10);
    segment(11, 120, 20);
    archived("50-1-55-0-0", 50, 55, 0, 55);

    // when
    final var prepared = prepare(coordinator(90), -1, 90);

    // then
    assertThat(prepared.firstLogPosition()).isEqualTo(20);
    assertThat(prepared.requiredSegmentEnd()).isEmpty();
  }

  @Test
  void shouldRequireTheRecordlessPrefixForSnapshotlessReplay() {
    // given
    recordlessSegment(1, 10);
    segment(11, 120, 1);

    // when
    final var prepared = prepare(coordinator(90), -1, 80);

    // then
    assertThat(prepared.snapshotIndex()).isZero();
    assertThat(prepared.requiredSegmentEnd()).hasValue(1);
  }

  @Nested
  final class SnapshotSelection {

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
    void shouldFailWithoutSnapshotWhenLogStartsPastIndexOne() {
      // given
      segment(30, 100, 30);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator(90), -1, 80))
          .hasCauseInstanceOf(SnapshotNotFoundException.class)
          .cause()
          .hasMessageContaining("No archived or local snapshot precedes checkpoint position 80");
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
    void shouldReuseSnapshotArchivedLastByUploaderWithoutListingTheArchive() {
      // given
      segment(1, 100, 1);
      final var last = archived("60-1-50-50-50", 60, 50, 50, 50);
      when(uploader.lastArchivedSnapshot()).thenReturn(Optional.of(last));

      // when
      final var prepared = prepare(coordinator(90), -1, 80);

      // then
      assertThat(prepared.backup().descriptor().snapshotId()).contains("60-1-50-50-50");
      assertThat(store.listedPrefixes)
          .noneMatch(prefix -> prefix.startsWith(LOG_ID.snapshotsPrefix()));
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
              target -> CompletableActorFuture.completed(UploadResult.Deferred.INSTANCE),
              Runnable::run);

      // when / then
      assertThatThrownBy(() -> prepare(coordinator, -1, 80))
          .hasCauseInstanceOf(IllegalStateException.class)
          .cause()
          .hasMessageContaining("cluster identity is not yet available");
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
    void shouldStartNewRangeAfterUploadGapAndContinueItOnceGapFree() {
      // given - indices 51..99 were never uploaded between backup 1 (50) and backup 2 (140)
      segment(1, 50, 1);
      segment(100, 150, 100);
      archived("110-1-110-110-110", 110, 110, 110, 110);
      uploaded(150, 150, false);
      final var coordinator = coordinator(150);

      // when
      final var backup2 = prepare(coordinator, 50, 140);

      // then
      assertThat(backup2.contiguousWithBackupPosition()).isEqualTo(CheckpointRecord.NOT_CONTIGUOUS);

      // when - gap-free uploads continue, while upload progress still reports the old gap
      segment(151, 250, 151);
      archived("200-1-200-200-200", 200, 200, 200, 200);
      uploaded(250, 250, false);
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
      uploaded(100, 100, true);
      final var coordinator =
          coordinator(
              position -> CompletableFuture.completedFuture(100L), immediateFlusher, Runnable::run);

      // when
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
              position -> CompletableFuture.completedFuture(90L), target -> flush, Runnable::run);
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

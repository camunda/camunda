/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.LogUploader.InitialUploadStart;
import io.camunda.zeebe.backup.upload.LogUploader.Options;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32C;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LogUploaderTest {

  private static final String CLUSTER_ID = "cluster-test";
  private static final String TENANT_ID = "default";
  private static final int PARTITION_ID = 1;

  /** Shared by every test; idle workers exit after the keep-alive, so it is never closed. */
  private static final BackupCompressor COMPRESSOR =
      BackupCompressor.create(
          BackupCompressionBudget.withConcurrency(4), () -> null, 4, "log-uploader-test-");

  @Test
  void shouldDeferUploadUntilClusterIdIsAvailable(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    final var clusterId = new AtomicReference<Optional<String>>(Optional.empty());
    final var history = new DeterministicHistorySupplier(clusterId::get, TENANT_ID);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var clockMillis = new AtomicLong(5_000L);
    final var metrics =
        new LogUploadMetrics(
            new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(clockMillis.get()));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            history,
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);

    // when - clusterId is initially missing
    final var deferred = uploader.uploadUpTo(Long.MAX_VALUE);

    // then - deferred with zero store writes and lag reported
    assertThat(deferred).isEqualTo(UploadResult.Deferred.INSTANCE);
    assertThat(store.list("", null, 100)).isEmpty();
    assertThat(metrics.lagBytes()).isGreaterThan(0L);

    // when - clusterId becomes available
    clusterId.set(Optional.of(CLUSTER_ID));
    final var result = uploader.uploadUpTo(Long.MAX_VALUE);

    // then - uploads segment, advances progress, clears lag
    assertThat(result).isInstanceOf(UploadResult.Uploaded.class);
    final var uploaded = (UploadResult.Uploaded) result;
    assertThat(uploaded.objectsWritten()).isEqualTo(1);
    assertThat(uploaded.position().index()).isEqualTo(1L);
    assertThat(uploaded.position().position()).hasValue(10L);
    assertThat(uploaded.position().contiguous()).isTrue();
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
  }

  @Test
  void shouldWriteHistoryManifestOnceAndSkipNoOpTicks(@TempDir final Path dir) throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var putCount = new AtomicInteger();
    final var countingStore = wrappingStore(store, putCount, null);
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    journal.appendApplication(2, 20, 2_000L);
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var historyInfo = history.current().orElseThrow();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            countingStore,
            journal::openReader,
            progress,
            broadcasts::add,
            history,
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);

    // when - initial upload, idle tick, then one more appended entry
    final var first = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);
    final int putsAfterFirst = putCount.get();
    final var idle = uploader.uploadUpTo(Long.MAX_VALUE);
    final int putsAfterIdle = putCount.get();
    journal.appendApplication(3, 30, 3_000L);
    final var second = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then
    assertThat(first.objectsWritten()).isEqualTo(1);
    assertThat(putsAfterFirst).isEqualTo(2); // 1 manifest + 1 segment
    assertThat(broadcasts).containsExactly(first.position(), second.position());
    final byte[] manifestBytes =
        store.get(logId.historyManifestKey(historyInfo.historyId())).orElseThrow();
    final var manifest = HistoryManifest.fromJson(manifestBytes);
    assertThat(manifest.historyId()).isEqualTo(historyInfo.historyId());
    assertThat(manifest.partitionId()).isEqualTo(PARTITION_ID);
    assertThat(manifest.createdAt()).isEqualTo(DeterministicHistorySupplier.FIXED_CREATED_AT);
    assertThat(idle).isEqualTo(new UploadResult.UpToDate(2L));
    assertThat(putsAfterIdle).isEqualTo(2);
    assertThat(second.objectsWritten()).isEqualTo(1);
    assertThat(second.position().index()).isEqualTo(3L);
    assertThat(second.position().position()).hasValue(30L);
    assertThat(putCount.get()).isEqualTo(3);
    final var recovered = readAllEntries(store, logId, historyInfo.historyId());
    assertThat(recovered).extracting(BackupSegmentEntry::index).containsExactly(1L, 2L, 3L);
  }

  @Test
  void shouldCutChunksAtMaxObjectBytesEndingOnApplicationEntry(@TempDir final Path dir)
      throws IOException {
    // given - size threshold 1 byte above entry 1 forces chunk 1 to cross on non-app entry 2
    // and continue through application entry 3 before cutting
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L, 400);
    journal.appendInitial(2);
    journal.appendApplication(3, 20, 2_000L, 400);
    journal.appendApplication(4, 30, 3_000L, 400);
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var historyInfo = history.current().orElseThrow();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    final int entry1Size = journal.entrySize(1);
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            history,
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT.withMaxObjectBytes(entry1Size + 1).withMaxFrameBytes(entry1Size + 1));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then
    assertThat(result.objectsWritten()).isEqualTo(2);
    final long totalStoredBytes =
        store.list(logId.segmentsPrefix(historyInfo.historyId()), null, 100).stream()
            .mapToLong(StoredObject::size)
            .sum();
    assertThat(result.compressedBytes()).isEqualTo(totalStoredBytes);
    final var segs =
        store.list(logId.segmentsPrefix(historyInfo.historyId()), null, 100).stream()
            .map(o -> BackupSegmentKey.tryParse(o.key()).orElseThrow())
            .toList();
    assertThat(segs).extracting(BackupSegmentKey::lastIndex).containsExactly(3L, 4L);
    final var recovered = readAllEntries(store, logId, historyInfo.historyId());
    assertThat(recovered).extracting(BackupSegmentEntry::index).containsExactly(1L, 2L, 3L, 4L);
  }

  @Test
  void shouldHonorInitialStartIndexWhenProgressAndStoreAreEmpty(@TempDir final Path dir)
      throws IOException {
    // given - last confirmed checkpoint at index 3
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var historyInfo = history.current().orElseThrow();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            history,
            () -> 3L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then
    assertThat(result.position().index()).isEqualTo(5L);
    assertThat(result.position().position()).hasValue(50L);
    final var recovered = readAllEntries(store, logId, historyInfo.historyId());
    assertThat(recovered).extracting(BackupSegmentEntry::index).containsExactly(3L, 4L, 5L);
  }

  @Test
  void shouldRecoverFromObjectStoreOnLeaderFailoverAfterSnapshotTransfer(@TempDir final Path dir)
      throws IOException {
    // given - leader 1 uploads 1..5 and recordless 6; journal compacts to 7; leader 2 has stale
    // local progress at index 2 after snapshot transfer
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.appendInitial(6);
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var historyInfo = history.current().orElseThrow();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    final var leader1 =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("leader1")), dir, Options.DEFAULT);
    leader1.uploadUpTo(5L);
    leader1.uploadUpTo(6L);
    journal.appendApplication(7, 70, 7_000L);
    journal.compactBefore(7L);

    final var leader2Progress = FileUploadProgress.open(dir.resolve("leader2"));
    leader2Progress.advance(UploadedPosition.of(historyInfo.historyId().toString(), 2L, 20L, true));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var leader2 =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            leader2Progress,
            broadcasts::add,
            history,
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch2"),
            metrics,
            Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) leader2.uploadUpTo(Long.MAX_VALUE);

    // then - recovered tail (index 6, position 50 via lookback) and uploaded index 7 contiguously
    assertThat(result.position().index()).isEqualTo(7L);
    assertThat(result.position().position()).hasValue(70L);
    assertThat(result.position().contiguous()).isTrue();
    assertThat(leader2Progress.current()).contains(result.position());
    assertThat(broadcasts).hasSize(2);
    assertThat(broadcasts.get(0).index()).isEqualTo(6L);
    assertThat(broadcasts.get(0).position()).hasValue(50L);
    final var recovered = readAllEntries(store, logId, historyInfo.historyId());
    assertThat(recovered)
        .extracting(BackupSegmentEntry::index)
        .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
  }

  @Test
  void shouldListOnlySegmentsFromJournalHeadWhenRecoveringFromStore(@TempDir final Path dir) {
    // given - 1..10 uploaded as one segment each, then the journal is compacted up to 8
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    final var writer =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT);
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
      writer.uploadUpTo(i);
    }
    journal.compactBefore(8L);
    final var startAfters = new ArrayList<@Nullable String>();
    final var listedIndices = new ArrayList<Long>();
    final var listingStore =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            startAfters.add(startAfter);
            final var listed = super.list(prefix, startAfter, limit);
            listed.forEach(o -> listedIndices.add(BackupSegmentKey.parse(o.key()).lastIndex()));
            return listed;
          }
        };
    final var recoveredProgress = FileUploadProgress.open(dir.resolve("p2"));

    // when
    final var result =
        defaultUploader(listingStore, journal, recoveredProgress, dir, Options.DEFAULT)
            .uploadUpTo(10L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(recoveredProgress.current().orElseThrow().position()).hasValue(100L);
    assertThat(startAfters).isNotEmpty().doesNotContainNull();
    assertThat(listedIndices).isNotEmpty().allSatisfy(index -> assertThat(index).isGreaterThan(6L));
    assertThat(listedIndices).contains(7L);
  }

  @Test
  void shouldFailWithUploadGapExceptionWhenGapDetectedInContinuousMode(@TempDir final Path dir) {
    // given - upload 1..3 then compact away 4..6
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        defaultUploader(store, journal, progress, dir, Options.DEFAULT.withAllowGaps(false));
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOf(UploadGapException.class)
        .satisfies(
            e -> {
              final var gap = (UploadGapException) e;
              assertThat(gap.expectedNextIndex()).isEqualTo(4L);
              assertThat(gap.journalFirstIndex()).isEqualTo(7L);
              assertThat(gap.storeLastIndex()).hasValue(3L);
            });
  }

  @Test
  void shouldMarkNonContiguousWhenGapDetectedAndGapsAllowed(@TempDir final Path dir) {
    // given - upload 1..3 then compact away 4..6
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    defaultUploader(store, journal, progress, dir, Options.DEFAULT).uploadUpTo(3L);
    journal.compactBefore(7L);
    final var uploader =
        defaultUploader(store, journal, progress, dir, Options.DEFAULT.withAllowGaps(true));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(10L);

    // then
    assertThat(result.position().index()).isEqualTo(10L);
    assertThat(result.position().contiguous()).isFalse();
  }

  @Test
  void shouldReportPersistedPositionWhenRecordlessObjectFollowsAllowedGap(@TempDir final Path dir) {
    // given - 1..3 uploaded, then a gap before the recordless entries 7 and 8
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    for (long i = 4; i <= 8; i++) {
      journal.appendInitial(i);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    defaultUploader(store, journal, progress, dir, Options.DEFAULT).uploadUpTo(3L);
    journal.compactBefore(7L);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withAllowGaps(true));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(8L);

    // then - the recordless object keeps the previously uploaded position 30
    final var persisted = progress.current().orElseThrow();
    assertThat(persisted.index()).isEqualTo(8L);
    assertThat(persisted.position()).hasValue(30L);
    assertThat(result.position()).isEqualTo(persisted);
    assertThat(broadcasts).containsExactly(persisted);
  }

  @Test
  void shouldNotBroadcastIgnoredProgressAndReportPersistedProgress(@TempDir final Path dir) {
    // given - progress at 1 that ignores every further advance
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var fileProgress = FileUploadProgress.open(dir.resolve("progress"));
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID)
            .current()
            .orElseThrow()
            .historyId()
            .toString();
    fileProgress.advance(UploadedPosition.of(historyId, 1L, 10L, true));
    final var ignoringProgress =
        new UploadProgress() {
          @Override
          public Optional<UploadedPosition> current() {
            return fileProgress.current();
          }

          @Override
          public long clearedAtPosition() {
            return fileProgress.clearedAtPosition();
          }

          @Override
          public boolean advance(final UploadedPosition progress) {
            return false;
          }

          @Override
          public void reset(final UploadedPosition progress) {
            fileProgress.reset(progress);
          }

          @Override
          public void clearAt(final long clearPosition) {
            fileProgress.clearAt(clearPosition);
          }

          @Override
          public void applyReplicated(
              final UploadedPosition progress, final long clearedAtPosition) {
            fileProgress.applyReplicated(progress, clearedAtPosition);
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            ignoringProgress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(3L);

    // then
    assertThat(broadcasts).isEmpty();
    assertThat(result.position()).isEqualTo(fileProgress.current().orElseThrow());
    assertThat(result.position().index()).isOne();
  }

  @Test
  void shouldNotRecordUploadedObjectWhenProgressIsClearedDuringUpload(@TempDir final Path dir) {
    // given - a clear runs while the first segment is written
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var clearingStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void put(final String key, final byte[] content) {
            super.put(key, content);
            if (key.endsWith(".seg")) {
              progress.clearAt(500L);
            }
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            clearingStore,
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotRecordRecoveredStoreTailWhenProgressIsClearedDuringRecovery(
      @TempDir final Path dir) {
    // given - 1..3 uploaded; a new leader's progress is cleared while it lists the store tail
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var progress = FileUploadProgress.open(dir.resolve("p2"));
    final var clearingStore =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            progress.clearAt(500L);
            return super.list(prefix, startAfter, limit);
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            clearingStore,
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(progress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastUploadedProgressClearedRightAfterRecordingIt(@TempDir final Path dir) {
    // given - a clear runs right after the first uploaded object is recorded
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var fileProgress = FileUploadProgress.open(dir.resolve("progress"));
    final var progress =
        interferingAfterFirstAdvance(fileProgress, () -> fileProgress.clearAt(500L));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            new InMemoryObjectStore(),
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastUploadedProgressReplacedByOtherHistoryRightAfterRecordingIt(
      @TempDir final Path dir) {
    // given - progress of another history replaces the first uploaded object right after it is
    // recorded
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var fileProgress = FileUploadProgress.open(dir.resolve("progress"));
    final var otherHistory = UploadedPosition.of(UUID.randomUUID().toString(), 7L, 70L, true);
    final var progress =
        interferingAfterFirstAdvance(fileProgress, () -> fileProgress.reset(otherHistory));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            new InMemoryObjectStore(),
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no longer holds");
    assertThat(fileProgress.current()).contains(otherHistory);
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastRecoveredStoreTailClearedRightAfterRecordingIt(@TempDir final Path dir) {
    // given - 1..3 uploaded; a new leader's progress is cleared right after it records the
    // recovered store tail
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var fileProgress = FileUploadProgress.open(dir.resolve("p2"));
    final var progress =
        interferingAfterFirstAdvance(fileProgress, () -> fileProgress.clearAt(500L));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldResolveStartAgainWhenRecoveredStoreTailIsIgnoredByProgress(@TempDir final Path dir) {
    // given - 1..3 uploaded; a new leader's progress ignores the first update without a clear
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var fileProgress = FileUploadProgress.open(dir.resolve("p2"));
    final var ignoreNextAdvance = new AtomicBoolean(true);
    final var ignoringOnceProgress =
        new UploadProgress() {
          @Override
          public Optional<UploadedPosition> current() {
            return fileProgress.current();
          }

          @Override
          public long clearedAtPosition() {
            return fileProgress.clearedAtPosition();
          }

          @Override
          public boolean advance(final UploadedPosition progress) {
            return !ignoreNextAdvance.getAndSet(false) && fileProgress.advance(progress);
          }

          @Override
          public void reset(final UploadedPosition progress) {
            fileProgress.reset(progress);
          }

          @Override
          public void clearAt(final long clearPosition) {
            fileProgress.clearAt(clearPosition);
          }

          @Override
          public void applyReplicated(
              final UploadedPosition progress, final long clearedAtPosition) {
            fileProgress.applyReplicated(progress, clearedAtPosition);
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            ignoringOnceProgress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then - the ignored recovery is neither broadcast nor resumed from
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("recovered from the object store");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();

    // when - the next run resolves the start again
    final var result = uploader.uploadUpTo(3L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
    assertThat(broadcasts).containsExactly(fileProgress.current().orElseThrow());
    assertThat(broadcasts.getFirst().index()).isEqualTo(3L);
  }

  @Test
  void shouldBroadcastPersistedProgressWhenRecoveringRecordlessStoreTail(@TempDir final Path dir) {
    // given - only recordless entries 1..4 are uploaded; a new leader's progress at index 2 still
    // covers position 20 and lags behind the journal head 5
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 4; i++) {
      journal.appendInitial(i);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(4L);
    journal.appendApplication(5, 50, 5_000L);
    journal.compactBefore(5L);
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID)
            .current()
            .orElseThrow()
            .historyId()
            .toString();
    final var progress = FileUploadProgress.open(dir.resolve("p2"));
    progress.advance(UploadedPosition.of(historyId, 2L, 20L, true));
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            broadcasts::add,
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when
    final var result = uploader.uploadUpTo(4L);

    // then - the recovered tail keeps the stored position, and that is what is broadcast
    final var persisted = UploadedPosition.of(historyId, 4L, 20L, true);
    assertThat(result).isEqualTo(new UploadResult.UpToDate(4L));
    assertThat(progress.current()).contains(persisted);
    assertThat(broadcasts).containsExactly(persisted);
  }

  @Test
  void shouldAwaitSegmentAndManifestReplicationBeforeAdvancingProgress(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var awaited = new ArrayList<List<String>>();
    final var progressWhileAwaiting = new ArrayList<Optional<UploadedPosition>>();
    final var recordingStore =
        new ForwardingObjectStore(store) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaited.add(List.copyOf(keys));
            progressWhileAwaiting.add(progress.current());
            super.awaitReplication(keys);
          }
        };
    final var uploader = defaultUploader(recordingStore, journal, progress, dir, Options.DEFAULT);
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);

    // when
    uploader.uploadUpTo(1L);
    journal.appendApplication(2, 20, 2_000L);
    uploader.uploadUpTo(2L);

    // then - the manifest is awaited with the first segment only, each before progress covers it
    final var segmentKeys =
        store.list(logId.segmentsPrefix(historyId), null, 100).stream()
            .map(StoredObject::key)
            .toList();
    assertThat(awaited)
        .containsExactly(
            List.of(logId.historyManifestKey(historyId), segmentKeys.get(0)),
            List.of(segmentKeys.get(1)));
    assertThat(progressWhileAwaiting.get(0)).isEmpty();
    assertThat(progressWhileAwaiting.get(1))
        .get()
        .extracting(UploadedPosition::index)
        .isEqualTo(1L);
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(2L);
  }

  @Test
  void shouldNotAdvanceProgressWhenReplicationAwaitFails(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var replicationFails = new AtomicBoolean(true);
    final var awaited = new ArrayList<List<String>>();
    final var failingStore =
        new ForwardingObjectStore(store) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaited.add(List.copyOf(keys));
            if (replicationFails.get()) {
              throw new IllegalStateException("simulated replication timeout");
            }
            super.awaitReplication(keys);
          }
        };
    final var uploader = defaultUploader(failingStore, journal, progress, dir, Options.DEFAULT);
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    final var manifestKey =
        new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID).historyManifestKey(historyId);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(1L)).hasMessage("simulated replication timeout");
    assertThat(progress.current()).isEmpty();

    // when - replication recovers
    replicationFails.set(false);
    final var result = uploader.uploadUpTo(1L);

    // then - the uploaded segment is recovered from the store, awaiting the manifest again as its
    // replication was never confirmed
    assertThat(result).isEqualTo(new UploadResult.UpToDate(1L));
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(1L);
    assertThat(awaited).hasSize(2).allSatisfy(keys -> assertThat(keys).startsWith(manifestKey));
  }

  @Test
  void shouldAwaitRecoveredStoreTailAndManifestReplicationBeforeRecordingProgress(
      @TempDir final Path dir) {
    // given - 1..3 uploaded by a previous leader
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var progress = FileUploadProgress.open(dir.resolve("p2"));
    final var awaited = new ArrayList<List<String>>();
    final var progressWhileAwaiting = new ArrayList<Optional<UploadedPosition>>();
    final var recordingStore =
        new ForwardingObjectStore(store) {
          @Override
          public void awaitReplication(final Collection<String> keys) {
            awaited.add(List.copyOf(keys));
            progressWhileAwaiting.add(progress.current());
            super.awaitReplication(keys);
          }
        };
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);

    // when
    final var result =
        defaultUploader(recordingStore, journal, progress, dir, Options.DEFAULT).uploadUpTo(3L);

    // then
    final var tailKey = store.list(logId.segmentsPrefix(historyId), null, 100).getLast().key();
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
    assertThat(awaited).containsExactly(List.of(logId.historyManifestKey(historyId), tailKey));
    assertThat(progressWhileAwaiting).containsExactly(Optional.empty());
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(3L);
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastNextIndexDuringUpload(@TempDir final Path dir) {
    // given - the journal is compacted up to 6 while the first segment is written
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 200);
    }
    final var store = compactingOnFirstSegmentWrite(journal, 6L);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        defaultUploader(store, journal, progress, dir, Options.DEFAULT.withMaxObjectBytes(300));

    // when / then - the entries skipped by the compaction surface as a gap
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOfSatisfying(
            UploadGapException.class,
            gap -> {
              final long uploadedIndex = progress.current().orElseThrow().index();
              assertThat(uploadedIndex).isLessThan(5L);
              assertThat(gap.expectedNextIndex()).isEqualTo(uploadedIndex + 1L);
              assertThat(gap.journalFirstIndex()).isEqualTo(6L);
              assertThat(gap.storeLastIndex()).hasValue(uploadedIndex);
            });
  }

  @Test
  void shouldMarkNonContiguousWhenJournalHeadMovesPastNextIndexAndGapsAllowed(
      @TempDir final Path dir) {
    // given - the journal is compacted up to 6 while the first segment is written
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 200);
    }
    final var store = compactingOnFirstSegmentWrite(journal, 6L);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        defaultUploader(
            store,
            journal,
            progress,
            dir,
            Options.DEFAULT.withMaxObjectBytes(300).withAllowGaps(true));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(10L);

    // then
    assertThat(result.position().index()).isEqualTo(10L);
    assertThat(result.position().contiguous()).isFalse();
  }

  @Test
  void shouldReportGapWhenReaderSkipsEntriesWhileReadingObject(@TempDir final Path dir) {
    // given - once the first segment is written, the reader jumps from its next index to the head
    // of a journal compacted up to 6, like a reader whose segment was deleted under it
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 200);
    }
    final var firstSegmentWritten = new AtomicBoolean(false);
    final var segmentStore =
        new ForwardingObjectStore(store) {
          @Override
          public void put(final String key, final byte[] content) {
            super.put(key, content);
            afterWrite(key);
          }

          @Override
          public void putFile(final String key, final Path file) {
            super.putFile(key, file);
            afterWrite(key);
          }

          @Override
          public void putStagedFile(final String key, final Path file) {
            super.putStagedFile(key, file);
            afterWrite(key);
          }

          private void afterWrite(final String key) {
            if (key.endsWith(".seg")) {
              firstSegmentWritten.set(true);
            }
          }
        };
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            segmentStore,
            () ->
                new ForwardingJournalReader(journal.openReader()) {
                  @Override
                  public JournalRecord next() {
                    if (firstSegmentWritten.get() && getNextIndex() < 6L) {
                      journal.compactBefore(6L);
                      seek(6L);
                    }
                    return super.next();
                  }
                },
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withMaxObjectBytes(300));

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOfSatisfying(
            UploadGapException.class, gap -> assertThat(gap.journalFirstIndex()).isEqualTo(6L));
    assertThat(progress.current().orElseThrow().index()).isLessThan(5L);
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastTrailingEntriesBeforeSeekingBack(
      @TempDir final Path dir) {
    // given - [App(1), Initial(2), Initial(3), App(4)] with a confirmed checkpoint at 1; the object
    // up to 3 ends on App(1), and the journal is compacted up to 4 as the uploader seeks back to
    // the trailing Initial(2)
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    journal.appendInitial(2);
    journal.appendInitial(3);
    journal.appendApplication(4, 40, 4_000L);
    final var compacted = new AtomicBoolean(false);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var store = new InMemoryObjectStore();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            () ->
                new ForwardingJournalReader(journal.openReader()) {
                  @Override
                  public long seek(final long index) {
                    if (index == 2L && compacted.compareAndSet(false, true)) {
                      journal.compactBefore(4L);
                    }
                    return super.seek(index);
                  }
                },
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 1L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then - the trailing entries skipped by the compaction surface as a gap instead of the
    // upload continuing from the new head as if contiguous
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOfSatisfying(
            UploadGapException.class,
            gap -> {
              assertThat(gap.expectedNextIndex()).isLessThanOrEqualTo(2L);
              assertThat(gap.journalFirstIndex()).isEqualTo(4L);
            });
    assertThat(compacted).isTrue();
    assertThat(progress.current().map(UploadedPosition::index).orElse(0L)).isLessThanOrEqualTo(1L);
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastTargetWhileResolvingStart(@TempDir final Path dir) {
    // given - 1..3 uploaded; a new leader's store recovery races with compaction up to 8
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var compacted = new AtomicBoolean(false);
    final var compactingStore =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (compacted.compareAndSet(false, true)) {
              journal.compactBefore(8L);
            }
            return super.list(prefix, startAfter, limit);
          }
        };
    final var uploader =
        defaultUploader(
            compactingStore,
            journal,
            FileUploadProgress.open(dir.resolve("p2")),
            dir,
            Options.DEFAULT);

    // when / then - entries 4..7 are gone, so the upload up to 5 cannot be up to date
    assertThatThrownBy(() -> uploader.uploadUpTo(5L))
        .isInstanceOfSatisfying(
            UploadGapException.class,
            gap -> {
              assertThat(gap.expectedNextIndex()).isEqualTo(4L);
              assertThat(gap.journalFirstIndex()).isEqualTo(8L);
            });
  }

  @Test
  void shouldReportGapWhenReaderSegmentIsDeletedBeforeCheckingForEntriesToUpload(
      @TempDir final Path dir) {
    // given - 1..3 uploaded; a new leader's store recovery races with compaction up to 8, which
    // deletes the segment its reader then seeks into
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final var compacted = new AtomicBoolean(false);
    final var compactingStore =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (compacted.compareAndSet(false, true)) {
              journal.compactBefore(8L);
            }
            return super.list(prefix, startAfter, limit);
          }
        };
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            compactingStore,
            () -> new DeletedSegmentReader(journal),
            FileUploadProgress.open(dir.resolve("p2")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then - running out of entries at 4 is no sign of being caught up
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOfSatisfying(
            UploadGapException.class,
            gap -> {
              assertThat(gap.expectedNextIndex()).isEqualTo(4L);
              assertThat(gap.journalFirstIndex()).isEqualTo(8L);
            });
  }

  @Test
  void shouldReportGapWhenReaderSegmentIsDeletedAfterUploadingObject(@TempDir final Path dir) {
    // given - the journal is compacted up to 6 while the first segment is written, deleting the
    // segment the reader then seeks into for the next object
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 200);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            compactingOnFirstSegmentWrite(journal, 6L),
            () -> new DeletedSegmentReader(journal),
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withMaxObjectBytes(300));

    // when / then - the entries removed after the first object surface as a gap
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOfSatisfying(
            UploadGapException.class,
            gap -> {
              final long uploadedIndex = progress.current().orElseThrow().index();
              assertThat(uploadedIndex).isLessThan(5L);
              assertThat(gap.expectedNextIndex()).isEqualTo(uploadedIndex + 1L);
              assertThat(gap.journalFirstIndex()).isEqualTo(6L);
            });
  }

  /**
   * Returns a store that compacts {@code journal} up to {@code newFirstIndex} on a segment write.
   */
  private static ObjectStore compactingOnFirstSegmentWrite(
      final FakeJournal journal, final long newFirstIndex) {
    final var compacted = new AtomicBoolean(false);
    return new ForwardingObjectStore(new InMemoryObjectStore()) {
      @Override
      public void put(final String key, final byte[] content) {
        super.put(key, content);
        afterWrite(key);
      }

      @Override
      public void putFile(final String key, final Path file) {
        super.putFile(key, file);
        afterWrite(key);
      }

      @Override
      public void putStagedFile(final String key, final Path file) {
        super.putStagedFile(key, file);
        afterWrite(key);
      }

      private void afterWrite(final String key) {
        if (key.endsWith(".seg") && compacted.compareAndSet(false, true)) {
          journal.compactBefore(newFirstIndex);
        }
      }
    };
  }

  @Test
  void shouldNeverReadJournalOrCallStoreInsideCompression(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var workerPrefix = "checked-" + UUID.randomUUID() + "-";
    final var compressor = singleWorkerCompressor(workerPrefix);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 6; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 400);
    }
    final var permitHeldDuringStoreIo = new AtomicBoolean(false);
    final var permitHeldDuringJournalRead = new AtomicBoolean(false);
    final var checkedStore =
        wrappingStore(
            store,
            new AtomicInteger(),
            () -> {
              if (isCompressorWorker(workerPrefix)) {
                permitHeldDuringStoreIo.set(true);
              }
            });
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            checkedStore,
            () -> {
              final var inner = journal.openReader();
              return new JournalReader() {
                @Override
                public long seek(final long index) {
                  return inner.seek(index);
                }

                @Override
                public long seekToFirst() {
                  return inner.seekToFirst();
                }

                @Override
                public long seekToLast() {
                  return inner.seekToLast();
                }

                @Override
                public long seekToAsqn(final long asqn) {
                  return inner.seekToAsqn(asqn);
                }

                @Override
                public long seekToAsqn(final long asqn, final long indexUpperBound) {
                  return inner.seekToAsqn(asqn, indexUpperBound);
                }

                @Override
                public long getNextIndex() {
                  return inner.getNextIndex();
                }

                @Override
                public long bytesUntilEnd() {
                  return inner.bytesUntilEnd();
                }

                @Override
                public boolean hasNext() {
                  return inner.hasNext();
                }

                @Override
                public JournalRecord next() {
                  if (isCompressorWorker(workerPrefix)) {
                    permitHeldDuringJournalRead.set(true);
                  }
                  return inner.next();
                }

                @Override
                public void close() {
                  inner.close();
                }
              };
            },
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            compressor,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT
                .withMaxObjectBytes(1_200)
                .withMaxFrameBytes(500)
                .withSpillThresholdBytes(128));

    // when
    final UploadResult.Uploaded result;
    try (compressor) {
      result = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);
      assertThat(compressorWorkerExists(workerPrefix)).isTrue();
    }

    // then
    assertThat(result.objectsWritten()).isGreaterThanOrEqualTo(2);
    assertThat(permitHeldDuringJournalRead.get()).isFalse();
    assertThat(permitHeldDuringStoreIo.get()).isFalse();
    assertThat(dir.resolve("scratch")).isEmptyDirectory();
  }

  @Test
  void shouldPreserveChunkProgressAcrossMidCatchupStoreOutage(@TempDir final Path dir) {
    // given - fail on put #3 (1=manifest, 2=chunk1, 3=chunk2)
    final var store = new InMemoryObjectStore();
    final var failOnPutNumber = new AtomicInteger(3);
    final var putCounter = new AtomicInteger();
    final var flakyStore =
        wrappingStore(
            store,
            putCounter,
            () -> {
              if (putCounter.get() == failOnPutNumber.get()) {
                throw new IllegalStateException("simulated store outage");
              }
            });
    final var journal = new FakeJournal();
    for (long i = 1; i <= 6; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 400);
    }
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(10_000L));
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            flakyStore,
            journal::openReader,
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT.withMaxObjectBytes(500).withMaxFrameBytes(500));

    // when - first run fails on chunk 2
    assertThatThrownBy(() -> uploader.uploadUpTo(Long.MAX_VALUE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("simulated store outage");

    // then - chunk 1 progress persisted and remaining lag reported
    assertThat(progress.current()).isPresent();
    assertThat(progress.current().get().index()).isGreaterThan(0L).isLessThan(6L);
    assertThat(metrics.lagBytes()).isGreaterThan(0L);
    assertThat(metrics.lagSeconds()).isGreaterThan(0.0);

    // when - store recovers and upload retries
    failOnPutNumber.set(Integer.MAX_VALUE);
    final var recovered = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then - remaining chunks upload and lag drops to 0
    assertThat(recovered.position().index()).isEqualTo(6L);
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
  }

  @Test
  void shouldReturnUpToDateWhenTargetIsBelowUploadedIndex(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("progress")), dir, Options.DEFAULT);
    uploader.uploadUpTo(3L);

    // when
    final var result = uploader.uploadUpTo(2L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
  }

  @Test
  void shouldContinueContiguouslyAtExactCompactionBoundary(@TempDir final Path dir) {
    // given - upload 1..3 then compact strictly before 4 (exact boundary)
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("progress")), dir, Options.DEFAULT);
    uploader.uploadUpTo(3L);
    journal.compactBefore(4L);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(4L);

    // then
    assertThat(result.position().index()).isEqualTo(4L);
    assertThat(result.position().contiguous()).isTrue();
  }

  @Test
  void shouldResetUploadProgressWhenSwitchingToNewHistory(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var currentHistory =
        new AtomicReference<>(
            new HistorySupplier.HistoryInfo(
                CLUSTER_ID, TENANT_ID, java.util.UUID.randomUUID(), Instant.EPOCH));
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            () -> Optional.of(currentHistory.get()),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);
    uploader.uploadUpTo(3L);
    final var history2 =
        new HistorySupplier.HistoryInfo(
            CLUSTER_ID, TENANT_ID, java.util.UUID.randomUUID(), Instant.EPOCH);
    currentHistory.set(history2);

    // when
    final var switched = (UploadResult.Uploaded) uploader.uploadUpTo(5L);

    // then
    assertThat(switched.position().historyId()).isEqualTo(history2.historyId().toString());
    assertThat(progress.current()).contains(switched.position());
  }

  @Test
  void shouldDropOtherHistoryProgressOnSwitchWithNothingToUpload(@TempDir final Path dir) {
    // given - 1..5 uploaded in history 1; history 2 starts uploading after the journal's end
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var currentHistory =
        new AtomicReference<>(
            new HistorySupplier.HistoryInfo(
                CLUSTER_ID, TENANT_ID, UUID.randomUUID(), Instant.EPOCH));
    final var initialStart = new AtomicReference<>(InitialUploadStart.FROM_HEAD);
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    progress.clearAt(500L);
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            () -> Optional.of(currentHistory.get()),
            initialStart::get,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);
    uploader.uploadUpTo(5L);
    currentHistory.set(
        new HistorySupplier.HistoryInfo(CLUSTER_ID, TENANT_ID, UUID.randomUUID(), Instant.EPOCH));
    initialStart.set(new InitialUploadStart(6L, 0L));

    // when
    final var result = uploader.uploadUpTo(5L);

    // then - history 1's progress no longer caps compaction
    assertThat(result).isInstanceOf(UploadResult.UpToDate.class);
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldDropOtherHistoryProgressOnSwitchBeforeStoreLookupFails(@TempDir final Path dir) {
    // given - 1..3 uploaded in history 1, then the store becomes unreachable
    final var journal = new FakeJournal();
    for (long i = 1; i <= 3; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var storeDown = new AtomicBoolean(false);
    final var store =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (storeDown.get()) {
              throw new IllegalStateException("simulated store outage");
            }
            return super.list(prefix, startAfter, limit);
          }
        };
    final var currentHistory =
        new AtomicReference<>(
            new HistorySupplier.HistoryInfo(
                CLUSTER_ID, TENANT_ID, UUID.randomUUID(), Instant.EPOCH));
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            () -> Optional.of(currentHistory.get()),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);
    uploader.uploadUpTo(3L);
    currentHistory.set(
        new HistorySupplier.HistoryInfo(CLUSTER_ID, TENANT_ID, UUID.randomUUID(), Instant.EPOCH));
    storeDown.set(true);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L)).hasMessage("simulated store outage");
    assertThat(progress.current()).isEmpty();
  }

  @Test
  void shouldRestoreInterruptFlagAndUnlockWhenInterruptedWaitingForCompressionBudget(
      @TempDir final Path dir) throws Exception {
    // given - another compressor holds the only permit of the shared budget
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var permitHeld = new CountDownLatch(1);
    final var releasePermit = new CompletableFuture<Void>();
    try (final var otherCompressor = BackupCompressor.create(budget, () -> null, 1, "other-");
        final var compressor = BackupCompressor.create(budget, () -> null, 1, "uploader-")) {
      // release the permit before closing the compressors, which wait for their workers to exit
      try {
        final var holder =
            Thread.ofPlatform()
                .start(
                    () -> {
                      try {
                        otherCompressor.compress(
                            () -> {
                              permitHeld.countDown();
                              return awaitRelease(releasePermit);
                            });
                      } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                      }
                    });
        assertThat(permitHeld.await(5, TimeUnit.SECONDS)).isTrue();
        final var uploader =
            new LogUploader(
                PARTITION_ID,
                store,
                journal::openReader,
                FileUploadProgress.open(dir.resolve("progress")),
                ignored -> {},
                new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
                () -> 0L,
                compressor,
                dir.resolve("scratch"),
                new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
                Options.DEFAULT);

        // when - interrupt an upload blocked on the compression budget
        final var interruptedFlag = new AtomicBoolean(false);
        final var thrown = new AtomicReference<Throwable>();
        final var worker =
            Thread.ofPlatform()
                .start(
                    () -> {
                      try {
                        uploader.uploadUpTo(1L);
                      } catch (final Throwable t) {
                        thrown.set(t);
                        interruptedFlag.set(Thread.currentThread().isInterrupted());
                      }
                    });
        awaitCondition(
            () -> worker.getState() == Thread.State.WAITING, java.time.Duration.ofSeconds(5));
        worker.interrupt();
        worker.join(5_000L);
        releasePermit.complete(null);
        holder.join(5_000L);

        // then - interrupt flag preserved, InterruptedIOException surfaced, uploadLock released
        assertThat(interruptedFlag.get()).isTrue();
        assertThat(thrown.get()).isInstanceOf(UncheckedIOException.class);
        assertThat(thrown.get().getCause()).isInstanceOf(InterruptedIOException.class);
        assertThat(store.list("", null, 100))
            .extracting(StoredObject::key)
            .noneMatch(key -> key.endsWith(".seg"));
        final var nextResult = new AtomicReference<UploadResult>();
        final var otherThread =
            Thread.ofPlatform().start(() -> nextResult.set(uploader.uploadUpTo(1L)));
        otherThread.join(5_000L);
        assertThat(nextResult.get()).isInstanceOf(UploadResult.Uploaded.class);
      } finally {
        releasePermit.complete(null);
      }
    }
  }

  @Test
  void shouldStopWaitingForRunningUploadWhenInterrupted(@TempDir final Path dir) throws Exception {
    // given - a first upload blocks on its first store write
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    final var writeEntered = new CountDownLatch(1);
    final var releaseWrite = new CountDownLatch(1);
    final var blockingStore =
        wrappingStore(
            new InMemoryObjectStore(),
            new AtomicInteger(),
            () -> {
              writeEntered.countDown();
              try {
                releaseWrite.await(10, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    final var uploader =
        defaultUploader(
            blockingStore,
            journal,
            FileUploadProgress.open(dir.resolve("progress")),
            dir,
            Options.DEFAULT);
    final var firstResult = new AtomicReference<UploadResult>();
    final var first = Thread.ofPlatform().start(() -> firstResult.set(uploader.uploadUpTo(1L)));
    try {
      assertThat(writeEntered.await(5, TimeUnit.SECONDS)).isTrue();
      final var thrown = new AtomicReference<Throwable>();
      final var interruptedFlag = new AtomicBoolean(false);
      final var waiter =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      uploader.uploadUpTo(1L);
                    } catch (final Throwable t) {
                      thrown.set(t);
                      interruptedFlag.set(Thread.currentThread().isInterrupted());
                    }
                  });
      awaitCondition(
          () ->
              waiter.getState() == Thread.State.WAITING
                  || waiter.getState() == Thread.State.BLOCKED,
          java.time.Duration.ofSeconds(5));

      // when
      waiter.interrupt();
      waiter.join(5_000L);

      // then - the waiter left promptly while the first upload still runs
      assertThat(waiter.isAlive()).isFalse();
      assertThat(first.isAlive()).isTrue();
      assertThat(thrown.get()).isInstanceOf(UncheckedIOException.class);
      assertThat(thrown.get().getCause()).isInstanceOf(InterruptedIOException.class);
      assertThat(interruptedFlag.get()).isTrue();
    } finally {
      releaseWrite.countDown();
      first.join(5_000L);
    }
    assertThat(firstResult.get()).isInstanceOf(UploadResult.Uploaded.class);
  }

  /** Waits interruptibly and boundedly, so closing the compressor can always stop the task. */
  private static Void awaitRelease(final CompletableFuture<Void> release) throws IOException {
    try {
      return release.get(10, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while holding the compression permit");
    } catch (final ExecutionException | TimeoutException e) {
      throw new IOException(e);
    }
  }

  @Test
  void shouldDetectGapWhenTargetIsBelowJournalFirstIndex(@TempDir final Path dir) {
    // given - upload 1..3, compact away 4..6 (journal starts at 7)
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("progress")), dir, Options.DEFAULT);
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(6L))
        .isInstanceOf(UploadGapException.class)
        .satisfies(
            e -> {
              final var gap = (UploadGapException) e;
              assertThat(gap.expectedNextIndex()).isEqualTo(4L);
              assertThat(gap.journalFirstIndex()).isEqualTo(7L);
              assertThat(gap.storeLastIndex()).hasValue(3L);
            });
  }

  @Test
  void shouldDetectGapWhenJournalIsEmptyAfterSnapshotCompaction(@TempDir final Path dir) {
    // given - upload 1..3, then compact past all entries (journalFirstIndex = 11, empty)
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("progress")), dir, Options.DEFAULT);
    uploader.uploadUpTo(3L);
    journal.compactBefore(11L);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(Long.MAX_VALUE))
        .isInstanceOf(UploadGapException.class)
        .satisfies(
            e -> {
              final var gap = (UploadGapException) e;
              assertThat(gap.expectedNextIndex()).isEqualTo(4L);
              assertThat(gap.journalFirstIndex()).isEqualTo(11L);
            });
  }

  @Test
  void shouldFailWhenInitialCheckpointWasCompactedInStrictMode(@TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.compactBefore(7L);
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("strict-progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 3L,
            COMPRESSOR,
            dir.resolve("strict-scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(10L))
        .isInstanceOf(UploadGapException.class)
        .satisfies(
            e -> {
              final var gap = (UploadGapException) e;
              assertThat(gap.expectedNextIndex()).isEqualTo(3L);
              assertThat(gap.journalFirstIndex()).isEqualTo(7L);
              assertThat(gap.storeLastIndex()).isEmpty();
            });
  }

  @Test
  void shouldMarkNonContiguousWhenInitialCheckpointWasCompactedAndGapsAllowed(
      @TempDir final Path dir) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.compactBefore(7L);
    final var progress = FileUploadProgress.open(dir.resolve("lenient-progress"));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 3L,
            COMPRESSOR,
            dir.resolve("lenient-scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withAllowGaps(true));

    // when
    final var uploaded = (UploadResult.Uploaded) uploader.uploadUpTo(10L);

    // then
    assertThat(uploaded.position().index()).isEqualTo(10L);
    assertThat(uploaded.position().contiguous()).isFalse();
    assertThat(progress.current()).get().extracting(UploadedPosition::contiguous).isEqualTo(false);
  }

  @Test
  void shouldIgnoreCorruptOrMismatchedTailSegmentDuringStoreRecovery(@TempDir final Path dir)
      throws IOException {
    // given - upload valid 1..3, plant mismatched-footer key at 5 and truncated key at 6
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 6; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var historyId = history.current().orElseThrow().historyId();
    defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT)
        .uploadUpTo(3L);
    final String validSegKey =
        store.list(logId.segmentsPrefix(historyId), null, 100).getFirst().key();
    final byte[] validSegBytes = store.get(validSegKey).orElseThrow();
    store.put(BackupSegmentKey.random(logId, historyId, 5L).key(), validSegBytes);
    store.put(BackupSegmentKey.random(logId, historyId, 6L).key(), new byte[] {1, 2, 3, 4});
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p2")), dir, Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(6L);

    // then - resumed from 4 (ignoring corrupt/mismatched tails at 5 & 6)
    assertThat(result.position().index()).isEqualTo(6L);
    final var segsEndingAt6 =
        store.list(logId.segmentsPrefix(historyId), null, 100).stream()
            .filter(o -> BackupSegmentKey.parse(o.key()).lastIndex() == 6L && o.size() > 10)
            .toList();
    assertThat(segsEndingAt6).hasSize(1);
    final var footer =
        BackupSegmentFooter.decode(store.get(segsEndingAt6.getFirst().key()).orElseThrow());
    assertThat(footer.indices().first()).isEqualTo(4L);
    assertThat(footer.indices().last()).isEqualTo(6L);
  }

  @Test
  void shouldPreserveNonContiguousFlagAcrossStoreRecoveryAfterClearingLocalProgress(
      @TempDir final Path dir) {
    // given - upload 1..3, gap across 4..6, upload 7..10 with contiguous=false, clear local state
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 12; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        defaultUploader(store, journal, progress, dir, Options.DEFAULT.withAllowGaps(true));
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);
    final var afterGap = (UploadResult.Uploaded) uploader.uploadUpTo(10L);
    assertThat(afterGap.position().contiguous()).isFalse();
    progress.clearAt(1L);

    // when
    final var nextUpload = (UploadResult.Uploaded) uploader.uploadUpTo(12L);

    // then
    assertThat(nextUpload.position().index()).isEqualTo(12L);
    assertThat(nextUpload.position().contiguous()).isFalse();
    assertThat(progress.current()).get().extracting(UploadedPosition::contiguous).isEqualTo(false);
  }

  @Test
  void shouldMarkUploadsContiguousOnlyOnceConfirmedCheckpointSupersedesGap(
      @TempDir final Path dir) {
    // given - the first leader uploaded 1..3 and, after a gap, 7..10 non-contiguously
    final var store = new InMemoryObjectStore();
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    uploadAcrossGapUpTo10(store, progress, dir);
    // a new leader's journal still holds every entry, including those the gap skipped
    final var journal = new FakeJournal();
    for (long i = 1; i <= 12; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }

    // when - the latest confirmed checkpoint at 5 lies before the gap's end at 7
    final var beforeGapEnd =
        (UploadResult.Uploaded)
            uploaderWithCheckpoint(store, journal, progress, dir, 5L).uploadUpTo(11L);

    // then
    assertThat(beforeGapEnd.position().contiguous()).isFalse();
    assertThat(progress.current().orElseThrow().contiguous()).isFalse();

    // when - a newer leader's latest confirmed checkpoint at 8 lies after the gap
    final var afterGapEnd =
        (UploadResult.Uploaded)
            uploaderWithCheckpoint(store, journal, progress, dir, 8L).uploadUpTo(12L);

    // then
    assertThat(afterGapEnd.position().contiguous()).isTrue();
    assertThat(progress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldMarkRecoveredStoreTailContiguousOnlyOnceConfirmedCheckpointSupersedesGap(
      @TempDir final Path dir) {
    // given - uploads across a gap up to 10, then a leader without local progress takes over
    final var store = new InMemoryObjectStore();
    final var gapProgress = FileUploadProgress.open(dir.resolve("gap"));
    uploadAcrossGapUpTo10(store, gapProgress, dir);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 12; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var beforeGapEndProgress = FileUploadProgress.open(dir.resolve("before"));
    final var afterGapEndProgress = FileUploadProgress.open(dir.resolve("after"));

    // when - recovering the store tail with the latest confirmed checkpoint before / after the gap
    final var beforeGapEnd =
        uploaderWithCheckpoint(store, journal, beforeGapEndProgress, dir, 5L).uploadUpTo(10L);
    final var afterGapEnd =
        uploaderWithCheckpoint(store, journal, afterGapEndProgress, dir, 8L).uploadUpTo(10L);

    // then
    assertThat(beforeGapEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(beforeGapEndProgress.current().orElseThrow().contiguous()).isFalse();
    assertThat(afterGapEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(afterGapEndProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldKeepUploadsNonContiguousWhenConfirmedCheckpointEntryWasCompacted(
      @TempDir final Path dir) {
    // given - uploads across a gap ending at 7; the new leader's journal starts at 11, so the
    // checkpoint index it reports is the pre-head sentinel 10, not a retained checkpoint entry
    final var store = new InMemoryObjectStore();
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    uploadAcrossGapUpTo10(store, progress, dir);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 12; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.compactBefore(11L);

    // when
    final var result =
        (UploadResult.Uploaded)
            uploaderWithCheckpoint(store, journal, progress, dir, 10L).uploadUpTo(12L);

    // then
    assertThat(result.position().contiguous()).isFalse();
  }

  @Test
  void shouldLetNewerCheckpointSupersedeStaleNonContiguousProgressOverMarkerlessStoreTail(
      @TempDir final Path dir) {
    // given - uploads across a gap ending at 7 up to 10; a later leader with the confirmed
    // checkpoint at 8 uploaded 11..12 contiguously, but this replica missed that and still holds
    // non-contiguous progress at 10
    final var store = new InMemoryObjectStore();
    final var staleProgress = FileUploadProgress.open(dir.resolve("stale"));
    uploadAcrossGapUpTo10(store, staleProgress, dir);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 14; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var contiguousAgain =
        (UploadResult.Uploaded)
            uploaderWithCheckpoint(
                    store, journal, FileUploadProgress.open(dir.resolve("leader")), dir, 8L)
                .uploadUpTo(12L);
    assertThat(contiguousAgain.position().contiguous()).isTrue();
    final var checkpoint = new AtomicLong(8L);
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            staleProgress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            checkpoint::get,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withAllowGaps(true));

    // when - the checkpoint at 8 lies before the progress at 10 that bounds the gap
    final var beforeBound = (UploadResult.Uploaded) uploader.uploadUpTo(13L);

    // then
    assertThat(beforeBound.position().contiguous()).isFalse();

    // when - a newer checkpoint at 13 lies after it
    checkpoint.set(13L);
    final var afterBound = (UploadResult.Uploaded) uploader.uploadUpTo(14L);

    // then
    assertThat(afterBound.position().contiguous()).isTrue();
    assertThat(staleProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldLetNewerCheckpointSupersedeStaleNonContiguousProgressWhenRecoveringStoreTail(
      @TempDir final Path dir) {
    // given - like above, but compaction already removed the entries after the stale progress
    final var store = new InMemoryObjectStore();
    final var staleProgress = FileUploadProgress.open(dir.resolve("stale"));
    uploadAcrossGapUpTo10(store, staleProgress, dir);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 14; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    uploaderWithCheckpoint(store, journal, FileUploadProgress.open(dir.resolve("leader")), dir, 8L)
        .uploadUpTo(12L);
    journal.compactBefore(13L);

    // when - the retained checkpoint at 13 lies after the stale progress at 10
    final var result =
        (UploadResult.Uploaded)
            uploaderWithCheckpoint(store, journal, staleProgress, dir, 13L).uploadUpTo(14L);

    // then
    assertThat(result.position().contiguous()).isTrue();
  }

  @Test
  void shouldBoundGapOfNonContiguousMarkerWithoutIndexByItsSegment(@TempDir final Path dir)
      throws IOException {
    // given - the store tail 8..10 is marked non-contiguous without the index since which
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 12; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var segment = new ByteArrayOutputStream();
    try (final var writer =
        BackupSegmentWriter.open(
            segment,
            logId,
            historyId,
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                Map.of(LogUploader.METADATA_KEY_NON_CONTIGUOUS, new byte[Long.BYTES])))) {
      for (long i = 8; i <= 10; i++) {
        writer.append(journal.serializedRecord(i));
      }
      writer.finish();
    }
    store.put(BackupSegmentKey.random(logId, historyId, 10L).key(), segment.toByteArray());

    // when - recovering it with the latest confirmed checkpoint before / at its end
    final var beforeEndProgress = FileUploadProgress.open(dir.resolve("before"));
    final var beforeEnd =
        uploaderWithCheckpoint(store, journal, beforeEndProgress, dir, 9L).uploadUpTo(10L);
    final var atEndProgress = FileUploadProgress.open(dir.resolve("at"));
    final var atEnd =
        uploaderWithCheckpoint(store, journal, atEndProgress, dir, 10L).uploadUpTo(10L);

    // then
    assertThat(beforeEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(beforeEndProgress.current().orElseThrow().contiguous()).isFalse();
    assertThat(atEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(atEndProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldStartUploadsFromScratchAtUploadStartBeforeConfirmedCheckpoint(@TempDir final Path dir)
      throws IOException {
    // given - the journal holds 51..125, e.g. after a snapshot at 50; the latest confirmed
    // checkpoint is at 120, but uploads start right after the snapshot
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 51; i <= 125; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        uploaderWithInitialStart(
            store,
            journal,
            FileUploadProgress.open(dir.resolve("progress")),
            dir,
            new InitialUploadStart(51L, 120L),
            Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(125L);

    // then
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    assertThat(readAllEntries(store, new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID), historyId))
        .extracting(BackupSegmentEntry::index)
        .first()
        .isEqualTo(51L);
  }

  @Test
  void shouldSupersedeRecoveredGapWithConfirmedCheckpointRatherThanUploadStart(
      @TempDir final Path dir) {
    // given - uploads of 51..55 and, after compacting away 56..59, of 60..100 non-contiguously
    final var store = new InMemoryObjectStore();
    final var gapJournal = new FakeJournal();
    for (long i = 51; i <= 100; i++) {
      gapJournal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var gapUploader =
        defaultUploader(
            store,
            gapJournal,
            FileUploadProgress.open(dir.resolve("gap")),
            dir,
            Options.DEFAULT.withAllowGaps(true));
    gapUploader.uploadUpTo(55L);
    gapJournal.compactBefore(60L);
    final var afterGap = (UploadResult.Uploaded) gapUploader.uploadUpTo(100L);
    assertThat(afterGap.position().contiguous()).isFalse();
    // a new leader without local progress still holds 51..125 and the confirmed checkpoint at 120
    final var journal = new FakeJournal();
    for (long i = 51; i <= 125; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    final var uploader =
        uploaderWithInitialStart(
            store,
            journal,
            progress,
            dir,
            new InitialUploadStart(51L, 120L),
            Options.DEFAULT.withAllowGaps(true));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(125L);

    // then - the checkpoint at 120 lies after the gap's end at 60, the upload start at 51 does not
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
    assertThat(progress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldStartAtJournalHeadWithoutGapWhenOnlyEntriesBeforeRetainedCheckpointWereCompacted(
      @TempDir final Path dir) {
    // given - uploads should start at 51, but compaction already removed 51..59; the journal still
    // holds the confirmed checkpoint entry at 120
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 51; i <= 125; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.compactBefore(60L);
    final var uploader =
        uploaderWithInitialStart(
            store,
            journal,
            FileUploadProgress.open(dir.resolve("progress")),
            dir,
            new InitialUploadStart(51L, 120L),
            Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(125L);

    // then - the compacted entries precede the checkpoint, so they are no gap
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
  }

  private static LogUploader uploaderWithInitialStart(
      final ObjectStore store,
      final FakeJournal journal,
      final UploadProgress progress,
      final Path dir,
      final InitialUploadStart initialStart,
      final Options options) {
    return new LogUploader(
        PARTITION_ID,
        store,
        journal::openReader,
        progress,
        ignored -> {},
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
        () -> initialStart,
        COMPRESSOR,
        dir.resolve("scratch"),
        new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
        options);
  }

  /** Uploads 1..3 and, after compacting away 4..6, 7..10 with gaps allowed. */
  private static void uploadAcrossGapUpTo10(
      final ObjectStore store, final UploadProgress progress, final Path dir) {
    final var journal = new FakeJournal();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var uploader =
        defaultUploader(store, journal, progress, dir, Options.DEFAULT.withAllowGaps(true));
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);
    final var afterGap = (UploadResult.Uploaded) uploader.uploadUpTo(10L);
    assertThat(afterGap.position().contiguous()).isFalse();
  }

  private static LogUploader uploaderWithCheckpoint(
      final ObjectStore store,
      final FakeJournal journal,
      final UploadProgress progress,
      final Path dir,
      final long confirmedCheckpointIndex) {
    return new LogUploader(
        PARTITION_ID,
        store,
        journal::openReader,
        progress,
        ignored -> {},
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
        () -> confirmedCheckpointIndex,
        COMPRESSOR,
        dir.resolve("scratch"),
        new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
        Options.DEFAULT.withAllowGaps(true));
  }

  @Test
  void shouldLookBackBeyondSixteenRecordlessSegmentsToRecoverLastPosition(@TempDir final Path dir) {
    // given - 1 application segment followed by 20 recordless segments
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 777L, 1_000L);
    final var uploader1 =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT);
    uploader1.uploadUpTo(1L);
    for (long i = 2; i <= 21; i++) {
      journal.appendInitial(i);
      uploader1.uploadUpTo(i);
    }
    final var recoveredProgress = FileUploadProgress.open(dir.resolve("p2"));
    final var uploader2 = defaultUploader(store, journal, recoveredProgress, dir, Options.DEFAULT);

    // when
    final var result = uploader2.uploadUpTo(21L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(21L));
    assertThat(recoveredProgress.current()).isPresent();
    assertThat(recoveredProgress.current().get().index()).isEqualTo(21L);
    assertThat(recoveredProgress.current().get().position()).hasValue(777L);
  }

  @Test
  void shouldSkipCorruptOrForeignSegmentsWhenLookingBackForRecoveredPosition(
      @TempDir final Path dir) throws IOException {
    // given - App(1) at position 777 followed by recordless segments 2..4, plus segments with a
    // later position 999 that must not be trusted: one of partition 2 and one with corrupt metadata
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 777L, 1_000L);
    final var writer =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT);
    writer.uploadUpTo(1L);
    for (long i = 2; i <= 4; i++) {
      journal.appendInitial(i);
      writer.uploadUpTo(i);
    }
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var historyId =
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID).current().orElseThrow().historyId();
    final byte[] foreignSegment = singleSegment(PARTITION_ID + 1, 3L, 999L, dir.resolve("foreign"));
    store.put(BackupSegmentKey.random(logId, historyId, 3L).key(), foreignSegment);
    final byte[] corruptSegment = singleSegment(PARTITION_ID, 2L, 999L, dir.resolve("corrupt"));
    final int lastMetadataByte = corruptSegment.length - BackupSegmentFooter.LENGTH - 1;
    corruptSegment[lastMetadataByte] = (byte) ~corruptSegment[lastMetadataByte];
    store.put(BackupSegmentKey.random(logId, historyId, 2L).key(), corruptSegment);
    final var recoveredProgress = FileUploadProgress.open(dir.resolve("p2"));

    // when
    final var result =
        defaultUploader(store, journal, recoveredProgress, dir, Options.DEFAULT).uploadUpTo(4L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(4L));
    assertThat(recoveredProgress.current()).get().extracting(UploadedPosition::index).isEqualTo(4L);
    assertThat(recoveredProgress.current().orElseThrow().position()).hasValue(777L);
  }

  /** Uploads one application entry as a single segment of {@code partitionId} and returns it. */
  private static byte[] singleSegment(
      final int partitionId, final long index, final long position, final Path dir) {
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(index, position, index * 1_000L);
    new LogUploader(
            partitionId,
            store,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT)
        .uploadUpTo(index);
    final var segmentKey =
        store.list("", null, 100).stream()
            .map(StoredObject::key)
            .filter(key -> key.endsWith(".seg"))
            .findFirst()
            .orElseThrow();
    return store.get(segmentKey).orElseThrow();
  }

  @Test
  void shouldSplitTrailingNonApplicationEntriesIntoSeparateRecordlessSegment(
      @TempDir final Path dir) throws IOException {
    // given - [App(1), Initial(2), Initial(3)]
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 100L, 1_000L, 300);
    journal.appendInitial(2);
    journal.appendInitial(3);
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var historyId = history.current().orElseThrow().historyId();
    final var uploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("progress")), dir, Options.DEFAULT);

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then - [1] ends on App, [2..3] is a separate recordless segment
    assertThat(result.objectsWritten()).isEqualTo(2);
    assertThat(result.position().index()).isEqualTo(3L);
    assertThat(result.position().position()).hasValue(100L);
    final var segments = store.list(logId.segmentsPrefix(historyId), null, 100);
    assertThat(segments).hasSize(2);
    final var firstFooter =
        BackupSegmentFooter.decode(store.get(segments.get(0).key()).orElseThrow());
    final var secondFooter =
        BackupSegmentFooter.decode(store.get(segments.get(1).key()).orElseThrow());
    assertThat(firstFooter.indices().first()).isEqualTo(1L);
    assertThat(firstFooter.indices().last()).isEqualTo(1L);
    assertThat(firstFooter.positions()).isPresent();
    assertThat(secondFooter.indices().first()).isEqualTo(2L);
    assertThat(secondFooter.indices().last()).isEqualTo(3L);
    assertThat(secondFooter.positions()).isEmpty();
    final var decoded = readAllEntries(store, logId, historyId);
    assertThat(decoded).extracting(BackupSegmentEntry::index).containsExactly(1L, 2L, 3L);
  }

  @Test
  void shouldReportOldestPendingRecordAgeAndHeldBytesAcrossOutageCatchupAndRecordlessTail(
      @TempDir final Path dir) {
    // given - oldest pending record is 3600s behind current clock (1_000ms vs 3_601_000ms)
    final var store = new InMemoryObjectStore();
    final var failList = new AtomicBoolean(true);
    final var flakyStore =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (failList.get()) {
              throw new IllegalStateException("initial store outage");
            }
            return super.list(prefix, startAfter, limit);
          }
        };
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    journal.appendApplication(2, 20, 2_000L);
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(3_601_000L));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            flakyStore,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);

    // when - initial list fails
    assertThatThrownBy(() -> uploader.uploadUpTo(Long.MAX_VALUE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("initial store outage");

    // then - reports true 3600s backlog age and held bytes
    assertThat(metrics.lagBytes()).isGreaterThan(0L);
    assertThat(metrics.heldLogBytes()).isGreaterThan(0L);
    assertThat(metrics.lagSeconds()).isEqualTo(3_600.0);

    // when - store recovers and catches up on application entries
    failList.set(false);
    uploader.uploadUpTo(Long.MAX_VALUE);

    // then - both lag and held bytes drop to zero
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
    assertThat(metrics.heldLogBytes()).isZero();

    // when - trailing recordless entry is uploaded
    journal.appendInitial(3);
    uploader.uploadUpTo(Long.MAX_VALUE);

    // then - lag is 0 while heldLogBytes reflects trailing recordless entry behind position 20
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.heldLogBytes()).isEqualTo(journal.entrySize(3));
  }

  @Test
  void shouldNotCountRecordsPastTargetIndexAsLag(@TempDir final Path dir) {
    // given - records 4 and 5 are past the target index, e.g. not yet committed
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(3_601_000L));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);

    // when
    uploader.uploadUpTo(3L);

    // then
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
    assertThat(metrics.heldLogBytes()).isZero();
  }

  @Test
  void shouldNotCountRecordsPastTargetIndexAsLagWithReaderInheritingBytesUntilIndex(
      @TempDir final Path dir) {
    // given - records 4 and 5 are past the target index, e.g. not yet committed
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(3_601_000L));
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            () -> new DefaultBytesUntilIndexReader(journal.openReader()),
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);

    // when
    uploader.uploadUpTo(3L);

    // then
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
    assertThat(metrics.heldLogBytes()).isZero();
  }

  @Test
  void shouldCountRecordlessJournalHeadAsHeldOnceUploadedPositionWasCompacted(
      @TempDir final Path dir) {
    // given - [App(1), Initial(2), Initial(3)] uploaded, then the application entry is compacted
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L);
    journal.appendInitial(2);
    journal.appendInitial(3);
    final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            metrics,
            Options.DEFAULT);
    uploader.uploadUpTo(3L);
    journal.compactBefore(2L);

    // when
    uploader.uploadUpTo(3L);

    // then - both retained recordless entries are held by the uploaded position 10
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.heldLogBytes()).isEqualTo(journal.entrySize(2) + journal.entrySize(3));
  }

  @Test
  void shouldMeasureLagAFixedNumberOfTimesPerRunRegardlessOfUploadedObjects(
      @TempDir final Path dir) {
    // given - a backlog that is uploaded as many small objects
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 20; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L, 200);
    }
    final var lagMeasurements = new AtomicInteger();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            () ->
                new ForwardingJournalReader(journal.openReader()) {
                  @Override
                  public long bytesUntilEnd() {
                    lagMeasurements.incrementAndGet();
                    return super.bytesUntilEnd();
                  }

                  @Override
                  public long bytesUntilIndex(final long inclusiveEndIndex) {
                    lagMeasurements.incrementAndGet();
                    return super.bytesUntilIndex(inclusiveEndIndex);
                  }
                },
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 0L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withMaxObjectBytes(300));

    // when
    final var result = (UploadResult.Uploaded) uploader.uploadUpTo(Long.MAX_VALUE);

    // then - before store I/O, after resolving the start, and after uploading; at most two
    // measurements (lag and held bytes) each
    assertThat(result.objectsWritten()).isGreaterThanOrEqualTo(10);
    assertThat(lagMeasurements.get()).isLessThanOrEqualTo(6);
  }

  @Test
  void shouldResumeContiguouslyFromNewerConfirmedCheckpointWhenReEnabledOverStaleStoreTail(
      @TempDir final Path dir) {
    // given - upload 1..3, disable (clearing local progress), advance & compact to checkpoint 100
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 5; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    final var progress = FileUploadProgress.open(dir.resolve("progress"));
    defaultUploader(store, journal, progress, dir, Options.DEFAULT).uploadUpTo(3L);
    progress.clearAt(1L);
    for (long i = 100; i <= 102; i++) {
      journal.appendApplication(i, i * 10, i * 1_000L);
    }
    journal.compactBefore(100L);
    final var reEnabled =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            progress,
            ignored -> {},
            new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
            () -> 100L,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT);

    // when - re-enabled over stale tail, then local progress cleared again
    final var uploaded = (UploadResult.Uploaded) reEnabled.uploadUpTo(102L);
    progress.clearAt(2L);
    journal.appendApplication(103, 1030, 103_000L);
    final var next = (UploadResult.Uploaded) reEnabled.uploadUpTo(103L);

    // then - resumed cleanly at 100; the gap after 3 lies before the confirmed checkpoint, so the
    // uploads from it on stay contiguous across subsequent recovery
    assertThat(uploaded.position().index()).isEqualTo(102L);
    assertThat(uploaded.position().contiguous()).isTrue();
    assertThat(next.position().contiguous()).isTrue();
  }

  @Test
  void shouldFlushFramePerHeldEntryWhenDrainingTrailingNonAppEntries(@TempDir final Path dir)
      throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L, 40);
    for (long i = 2; i <= 10; i++) {
      journal.appendInitial(i);
    }
    journal.appendApplication(11, 110, 11_000L, 40);
    final var workerPrefix = "checked-" + UUID.randomUUID() + "-";
    final var compressor = singleWorkerCompressor(workerPrefix);
    final var permitHeldDuringRead = new AtomicBoolean(false);
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var historyId = history.current().orElseThrow().historyId();
    final var uploader =
        new LogUploader(
            PARTITION_ID,
            store,
            () -> {
              final var inner = journal.openReader();
              return new JournalReader() {
                @Override
                public long seek(final long index) {
                  return inner.seek(index);
                }

                @Override
                public long seekToFirst() {
                  return inner.seekToFirst();
                }

                @Override
                public long seekToLast() {
                  return inner.seekToLast();
                }

                @Override
                public long seekToAsqn(final long asqn) {
                  return inner.seekToAsqn(asqn);
                }

                @Override
                public long seekToAsqn(final long asqn, final long indexUpperBound) {
                  return inner.seekToAsqn(asqn, indexUpperBound);
                }

                @Override
                public long getNextIndex() {
                  return inner.getNextIndex();
                }

                @Override
                public long bytesUntilEnd() {
                  return inner.bytesUntilEnd();
                }

                @Override
                public boolean hasNext() {
                  return inner.hasNext();
                }

                @Override
                public JournalRecord next() {
                  if (isCompressorWorker(workerPrefix)) {
                    permitHeldDuringRead.set(true);
                  }
                  return inner.next();
                }

                @Override
                public void close() {
                  inner.close();
                }
              };
            },
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            history,
            () -> 0L,
            compressor,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT.withMaxObjectBytes(16 * 1024).withMaxFrameBytes(250));

    // when
    final UploadResult.Uploaded uploaded;
    try (compressor) {
      uploaded = (UploadResult.Uploaded) uploader.uploadUpTo(11L);
    }

    // then
    assertThat(uploaded.position().index()).isEqualTo(11L);
    assertThat(permitHeldDuringRead.get()).isFalse();
    final var decoded = readAllEntries(store, logId, historyId);
    assertThat(decoded)
        .extracting(BackupSegmentEntry::index)
        .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L);
  }

  @Test
  void shouldRecoverTailAndPositionAcrossMultipleListPages(@TempDir final Path dir) {
    // given - 1 app segment + 10 recordless segments + corrupt tail spanning 4 pages (pageSize=3)
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 555L, 1_000L);
    final var writerUploader =
        defaultUploader(
            store, journal, FileUploadProgress.open(dir.resolve("p1")), dir, Options.DEFAULT);
    writerUploader.uploadUpTo(1L);
    for (long i = 2; i <= 11; i++) {
      journal.appendInitial(i);
      writerUploader.uploadUpTo(i);
    }
    final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var historyId = history.current().orElseThrow().historyId();
    store.put(BackupSegmentKey.random(logId, historyId, 99L).key(), new byte[] {9, 9, 9});
    final var recoveredProgress = FileUploadProgress.open(dir.resolve("p2"));
    final var pagedUploader =
        new LogUploader(
            PARTITION_ID,
            store,
            journal::openReader,
            recoveredProgress,
            ignored -> {},
            history,
            () -> InitialUploadStart.FROM_HEAD,
            COMPRESSOR,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            Options.DEFAULT,
            3);

    // when
    final var result = pagedUploader.uploadUpTo(11L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(11L));
    assertThat(recoveredProgress.current()).isPresent();
    assertThat(recoveredProgress.current().get().index()).isEqualTo(11L);
    assertThat(recoveredProgress.current().get().position()).hasValue(555L);
  }

  private static BackupCompressor singleWorkerCompressor(final String workerPrefix) {
    return BackupCompressor.create(
        BackupCompressionBudget.withConcurrency(1), () -> null, 1, workerPrefix);
  }

  private static boolean isCompressorWorker(final String workerPrefix) {
    return Thread.currentThread().getName().startsWith(workerPrefix);
  }

  private static boolean compressorWorkerExists(final String workerPrefix) {
    return Thread.getAllStackTraces().keySet().stream()
        .anyMatch(thread -> thread.getName().startsWith(workerPrefix));
  }

  private static void awaitCondition(
      final java.util.function.BooleanSupplier condition, final java.time.Duration timeout) {
    final long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime())
          .as("Timed out waiting for condition after %s", timeout)
          .isLessThan(deadline);
      java.util.concurrent.locks.LockSupport.parkNanos(
          java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  /**
   * Delegates to {@code delegate}, running {@code interference} once right after {@code delegate}
   * first accepts an advance, e.g. a clear racing with the uploader reading the recorded progress.
   */
  private static UploadProgress interferingAfterFirstAdvance(
      final FileUploadProgress delegate, final Runnable interference) {
    final var interfered = new AtomicBoolean();
    return new UploadProgress() {
      @Override
      public Optional<UploadedPosition> current() {
        return delegate.current();
      }

      @Override
      public long clearedAtPosition() {
        return delegate.clearedAtPosition();
      }

      @Override
      public boolean advance(final UploadedPosition progress) {
        final boolean accepted = delegate.advance(progress);
        if (accepted && !interfered.getAndSet(true)) {
          interference.run();
        }
        return accepted;
      }

      @Override
      public void reset(final UploadedPosition progress) {
        delegate.reset(progress);
      }

      @Override
      public void clearAt(final long clearPosition) {
        delegate.clearAt(clearPosition);
      }

      @Override
      public void applyReplicated(final UploadedPosition progress, final long clearedAtPosition) {
        delegate.applyReplicated(progress, clearedAtPosition);
      }
    };
  }

  private static LogUploader defaultUploader(
      final ObjectStore store,
      final FakeJournal journal,
      final UploadProgress progress,
      final Path dir,
      final Options options) {
    return new LogUploader(
        PARTITION_ID,
        store,
        journal::openReader,
        progress,
        ignored -> {},
        new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID),
        () -> 0L,
        COMPRESSOR,
        dir.resolve("scratch"),
        new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
        options);
  }

  @Property(tries = 25)
  void shouldPreserveGapFreeLogAcrossArbitraryAppendsFailoversAndCompactions(
      @ForAll("steps") final List<Step> steps) throws IOException {
    // given
    final Path dir = Files.createTempDirectory("log-uploader-prop");
    try {
      final var store = new InMemoryObjectStore();
      final var journal = new FakeJournal();
      final var history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
      final var historyInfo = history.current().orElseThrow();
      final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
      final var progress = FileUploadProgress.open(dir.resolve("progress"));
      final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
      final var uploader =
          new LogUploader(
              PARTITION_ID,
              store,
              journal::openReader,
              progress,
              ignored -> {},
              history,
              () -> 0L,
              COMPRESSOR,
              dir.resolve("scratch"),
              metrics,
              Options.DEFAULT.withMaxObjectBytes(600).withMaxFrameBytes(300));
      long nextIndex = 1L;
      long nextPos = 10L;
      long clearPosition = 0L;
      final List<Long> expectedAppendedIndices = new ArrayList<>();

      // when
      for (final Step step : steps) {
        switch (step) {
          case Step.Append(final boolean isApp) -> {
            if (isApp) {
              journal.appendApplication(nextIndex, nextPos, nextIndex * 100L, 120);
              nextPos += 10L;
            } else {
              journal.appendInitial(nextIndex);
            }
            expectedAppendedIndices.add(nextIndex);
            nextIndex++;
          }
          case Step.Upload() -> uploader.uploadUpTo(Long.MAX_VALUE);
          case Step.CompactToUploaded() -> {
            final var uploaded = progress.current();
            if (uploaded.isPresent() && uploaded.get().index() < nextIndex - 1L) {
              journal.compactBefore(uploaded.get().index() + 1L);
            }
          }
          case Step.DropLocalProgress() -> progress.clearAt(++clearPosition);
        }
      }
      uploader.uploadUpTo(Long.MAX_VALUE);

      // then
      if (!expectedAppendedIndices.isEmpty()) {
        final var recovered = readAllEntries(store, logId, historyInfo.historyId());
        final var uniqueIndices =
            recovered.stream().map(BackupSegmentEntry::index).distinct().sorted().toList();
        assertThat(uniqueIndices).isEqualTo(expectedAppendedIndices);
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  @Provide
  Arbitrary<List<Step>> steps() {
    final Arbitrary<Step> appendApp = Arbitraries.just(new Step.Append(true));
    final Arbitrary<Step> appendNonApp = Arbitraries.just(new Step.Append(false));
    final Arbitrary<Step> upload = Arbitraries.just(new Step.Upload());
    final Arbitrary<Step> compact = Arbitraries.just(new Step.CompactToUploaded());
    final Arbitrary<Step> dropProgress = Arbitraries.just(new Step.DropLocalProgress());
    return Arbitraries.frequencyOf(
            Tuple.of(5, appendApp),
            Tuple.of(2, appendNonApp),
            Tuple.of(3, upload),
            Tuple.of(2, compact),
            Tuple.of(1, dropProgress))
        .list()
        .ofMinSize(1)
        .ofMaxSize(30);
  }

  private static List<BackupSegmentEntry> readAllEntries(
      final ObjectStore store, final LogId logId, final java.util.UUID historyId)
      throws IOException {
    final var objects = store.list(logId.segmentsPrefix(historyId), null, 1000);
    final var all = new ArrayList<BackupSegmentEntry>();
    for (final StoredObject obj : objects) {
      final var segment =
          BackupSegment.open(
              obj.size(),
              (offset, length) ->
                  store.getRange(obj.key(), offset, Math.toIntExact(length)).orElseThrow());
      try (final var cursor = segment.openEntriesFrom(0L)) {
        for (var view = cursor.next(); view != null; view = cursor.next()) {
          all.add(view.copy());
        }
      }
    }
    return all;
  }

  private static ObjectStore wrappingStore(
      final InMemoryObjectStore delegate,
      final AtomicInteger putCounter,
      final @Nullable Runnable beforePut) {
    return new ForwardingObjectStore(delegate) {
      @Override
      public void put(final String key, final byte[] content) {
        beforeWrite();
        super.put(key, content);
      }

      @Override
      public void putFile(final String key, final Path file) {
        beforeWrite();
        super.putFile(key, file);
      }

      // ForwardingObjectStore forwards putStagedFile directly, bypassing putFile above.
      @Override
      public void putStagedFile(final String key, final Path file) {
        beforeWrite();
        super.putStagedFile(key, file);
      }

      private void beforeWrite() {
        putCounter.incrementAndGet();
        if (beforePut != null) {
          beforePut.run();
        }
      }
    };
  }

  private static void deleteRecursive(final Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (final var walk = Files.walk(root)) {
      for (final Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  sealed interface Step {
    record Append(boolean application) implements Step {}

    record Upload() implements Step {}

    record CompactToUploaded() implements Step {}

    record DropLocalProgress() implements Step {}
  }

  /** Forwards every call to {@code delegate}, so tests override only the calls they observe. */
  private static class ForwardingJournalReader implements JournalReader {
    private final JournalReader delegate;

    ForwardingJournalReader(final JournalReader delegate) {
      this.delegate = delegate;
    }

    @Override
    public long seek(final long index) {
      return delegate.seek(index);
    }

    @Override
    public long seekToFirst() {
      return delegate.seekToFirst();
    }

    @Override
    public long seekToLast() {
      return delegate.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      return delegate.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return delegate.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return delegate.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return delegate.bytesUntilEnd();
    }

    @Override
    public long bytesUntilIndex(final long inclusiveEndIndex) {
      return delegate.bytesUntilIndex(inclusiveEndIndex);
    }

    @Override
    public boolean hasNext() {
      return delegate.hasNext();
    }

    @Override
    public JournalRecord next() {
      return delegate.next();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  /** Forwards every abstract call, so it inherits the default {@code bytesUntilIndex}. */
  private record DefaultBytesUntilIndexReader(JournalReader delegate) implements JournalReader {

    @Override
    public long seek(final long index) {
      return delegate.seek(index);
    }

    @Override
    public long seekToFirst() {
      return delegate.seekToFirst();
    }

    @Override
    public long seekToLast() {
      return delegate.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      return delegate.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return delegate.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return delegate.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return delegate.bytesUntilEnd();
    }

    @Override
    public boolean hasNext() {
      return delegate.hasNext();
    }

    @Override
    public JournalRecord next() {
      return delegate.next();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  /**
   * Models a reader whose segment compaction deleted right after it sought into it: seeking to a
   * compacted index still lands on it, but there is no next entry until it seeks to the head.
   */
  private static final class DeletedSegmentReader extends ForwardingJournalReader {
    private static final long NONE = -1L;
    private final FakeJournal journal;
    private long deletedIndex = NONE;

    DeletedSegmentReader(final FakeJournal journal) {
      super(journal.openReader());
      this.journal = journal;
    }

    @Override
    public long seek(final long index) {
      if (index < journal.firstIndex()) {
        deletedIndex = index;
        return index;
      }
      deletedIndex = NONE;
      return super.seek(index);
    }

    @Override
    public long seekToFirst() {
      deletedIndex = NONE;
      return super.seekToFirst();
    }

    @Override
    public long seekToLast() {
      deletedIndex = NONE;
      return super.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      deletedIndex = NONE;
      return super.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      deletedIndex = NONE;
      return super.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return deletedIndex != NONE ? deletedIndex : super.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return deletedIndex != NONE ? 0L : super.bytesUntilEnd();
    }

    @Override
    public long bytesUntilIndex(final long inclusiveEndIndex) {
      return deletedIndex != NONE ? 0L : super.bytesUntilIndex(inclusiveEndIndex);
    }

    @Override
    public boolean hasNext() {
      return deletedIndex == NONE && super.hasNext();
    }

    @Override
    public JournalRecord next() {
      if (deletedIndex != NONE) {
        throw new NoSuchElementException("Segment of index " + deletedIndex + " was deleted");
      }
      return super.next();
    }
  }

  /** Lightweight in-memory journal producing real SBE-encoded Raft/RecordData entries. */
  private static final class FakeJournal {
    private final TreeMap<Long, BackupSegmentEntry> entries = new TreeMap<>();
    private long firstIndex = 1L;

    void appendApplication(final long index, final long position, final long timestamp) {
      appendApplication(index, position, timestamp, 16);
    }

    void appendApplication(
        final long index, final long position, final long timestamp, final int valuePadding) {
      final byte[] rawRec = singleRawRecord(position, index, timestamp, valuePadding);
      final byte[] raftEntry = applicationEntry(position, position, rawRec);
      entries.put(index, BackupSegmentEntry.create(index, position, raftEntry));
    }

    void appendInitial(final long index) {
      entries.put(index, BackupSegmentEntry.create(index, -1L, initialEntry()));
    }

    void compactBefore(final long newFirstIndex) {
      entries.headMap(newFirstIndex, false).clear();
      firstIndex = Math.max(firstIndex, newFirstIndex);
    }

    int entrySize(final long index) {
      return entries.get(index).serializedRecord().capacity();
    }

    DirectBuffer serializedRecord(final long index) {
      return entries.get(index).serializedRecord();
    }

    long firstIndex() {
      return entries.isEmpty() ? firstIndex : entries.firstKey();
    }

    JournalReader openReader() {
      return new Reader();
    }

    private static byte[] singleRawRecord(
        final long position, final long key, final long timestamp, final int valuePadding) {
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
      LogEntryDescriptor.setKey(buffer, message, key);
      LogEntryDescriptor.setTimestamp(buffer, message, timestamp);
      final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
      LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
      final String val = "\"" + "x".repeat(Math.max(1, valuePadding)) + "\"";
      final var value =
          new VariableRecord()
              .setName(new UnsafeBuffer("v".getBytes(StandardCharsets.UTF_8)))
              .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(val)))
              .setScopeKey(key)
              .setProcessInstanceKey(key)
              .setProcessDefinitionKey(key)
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

    private static byte[] applicationEntry(
        final long lowestAsqn, final long highestAsqn, final byte[] applicationData) {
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
          .putApplicationData(applicationData, 0, applicationData.length);
      final int length = offset + header.encodedLength() + application.encodedLength();
      final byte[] bytes = new byte[length];
      buffer.getBytes(0, bytes);
      return bytes;
    }

    private static byte[] initialEntry() {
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

    private final class Reader implements JournalReader {
      private long nextIndex = entries.isEmpty() ? firstIndex : entries.firstKey();

      @Override
      public long seek(final long index) {
        if (entries.isEmpty()) {
          nextIndex = firstIndex;
          return nextIndex;
        }
        nextIndex = Math.max(entries.firstKey(), Math.min(index, entries.lastKey() + 1L));
        return nextIndex;
      }

      @Override
      public long seekToFirst() {
        nextIndex = entries.isEmpty() ? firstIndex : entries.firstKey();
        return nextIndex;
      }

      @Override
      public long seekToLast() {
        nextIndex = entries.isEmpty() ? firstIndex : entries.lastKey();
        return nextIndex;
      }

      @Override
      public long seekToAsqn(final long asqn) {
        long found = entries.isEmpty() ? firstIndex : entries.firstKey();
        for (final BackupSegmentEntry entry : entries.values()) {
          if (entry.asqn() >= 0L && entry.asqn() <= asqn) {
            found = entry.index();
          } else if (entry.asqn() > asqn) {
            break;
          }
        }
        nextIndex = found;
        return nextIndex;
      }

      @Override
      public long seekToAsqn(final long asqn, final long indexUpperBound) {
        throw new UnsupportedOperationException();
      }

      @Override
      public long getNextIndex() {
        return nextIndex;
      }

      @Override
      public long bytesUntilEnd() {
        return bytesUntilIndex(Long.MAX_VALUE);
      }

      @Override
      public long bytesUntilIndex(final long inclusiveEndIndex) {
        if (nextIndex > inclusiveEndIndex) {
          return 0L;
        }
        long bytes = 0L;
        for (final Map.Entry<Long, BackupSegmentEntry> e :
            entries.subMap(nextIndex, true, inclusiveEndIndex, true).entrySet()) {
          bytes += e.getValue().serializedRecord().capacity();
        }
        return bytes;
      }

      @Override
      public boolean hasNext() {
        return entries.containsKey(nextIndex);
      }

      @Override
      public JournalRecord next() {
        final BackupSegmentEntry entry = entries.get(nextIndex);
        if (entry == null) {
          throw new NoSuchElementException("No entry at index " + nextIndex);
        }
        nextIndex++;
        return new JournalRecord() {
          @Override
          public long index() {
            return entry.index();
          }

          @Override
          public long asqn() {
            return entry.asqn();
          }

          @Override
          public long checksum() {
            final var serialized = entry.serializedRecord();
            final var bytes = new byte[serialized.capacity()];
            serialized.getBytes(0, bytes);
            final var crc = new CRC32C();
            crc.update(bytes);
            return crc.getValue();
          }

          @Override
          public DirectBuffer data() {
            return entry.data();
          }

          @Override
          public DirectBuffer serializedRecord() {
            return entry.serializedRecord();
          }

          @Override
          public int size() {
            return entry.serializedRecord().capacity();
          }
        };
      }

      @Override
      public void close() {}
    }
  }
}

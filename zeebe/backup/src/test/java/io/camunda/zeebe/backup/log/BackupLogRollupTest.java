/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static io.camunda.zeebe.backup.log.TestBackupLog.entries;
import static io.camunda.zeebe.backup.log.TestBackupLog.put;
import static io.camunda.zeebe.backup.log.TestBackupLog.segment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys;
import io.camunda.zeebe.backup.log.BackupLogRollup.Input;
import io.camunda.zeebe.backup.log.BackupLogRollup.Limits;
import io.camunda.zeebe.backup.log.MarkerIndex.Marker;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryCursor;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.IndexRange;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BackupLogRollupTest {
  private static final Instant CUTOFF = Instant.EPOCH.plusSeconds(1);
  private static final Limits DEFAULT_LIMITS = new Limits(100, 1 << 20, 1 << 20, 1 << 20);
  @TempDir Path scratch;

  private final UUID history = UUID.randomUUID();
  private final Stretch stretch = new Stretch(history, 0, Long.MAX_VALUE);
  private final InMemoryObjectStore store =
      new InMemoryObjectStore(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
  private final BackupCompressor compressor =
      BackupCompressor.create(BackupCompressionBudget.withConcurrency(1), () -> null, 1, "rollup-");

  @AfterEach
  void close() {
    compressor.close();
    assertThat(scratch).isEmptyDirectory();
  }

  @Test
  void shouldWriteReadableFramesAndKeepGapMarker() throws IOException {
    // given
    final var first = TestBackupLog.entry(1, 1, 1, 2, BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES);
    final var second = TestBackupLog.entry(2, 2, 1, 2, 8);
    put(store, history, List.of(first));
    final var marker = ByteBuffer.allocate(Long.BYTES).putLong(1).array();
    final var options =
        BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
            Map.of(0x7001, marker, 0x7002, new byte[] {42}));
    store.put(
        new BackupSegmentKey(LOG_ID, history, 2, "000000000001").key(),
        segment(LOG_ID, history, List.of(second), options));
    put(store, history, List.of(second), "000000000000");
    put(store, history, List.of(second), "000000000002");

    // when
    assertThat(rollUp(store)).isOne();

    // then
    final var result = rollups().getFirst();
    assertThat(result.footer().indices()).isEqualTo(new IndexRange(1, 2));
    assertThat(result.metadata().unknown())
        .containsOnlyKeys(
            BackupSegmentMetadataKeys.NON_CONTIGUOUS, BackupSegmentMetadataKeys.MARKER_INDEX);
    assertThat(result.metadata().unknown().get(BackupSegmentMetadataKeys.NON_CONTIGUOUS))
        .isEqualTo(marker);
    final var markerIndex =
        ByteBuffer.wrap(result.metadata().unknown().get(BackupSegmentMetadataKeys.MARKER_INDEX))
            .order(ByteOrder.LITTLE_ENDIAN);
    assertThat(markerIndex.capacity()).isEqualTo(28);
    assertThat(markerIndex.getLong()).isEqualTo(1L);
    assertThat(markerIndex.getLong()).isEqualTo(2L);
    assertThat(markerIndex.getLong()).isZero();
    assertThat(markerIndex.getInt()).isZero();
    assertThat(streamMarkersWithoutInputs(1, 2, 0)).isEmpty();
    assertThat(result.metadata().frameIndex()).hasSize(2);
    assertThat(result.openFrame(0).readAll()).containsExactly(first);
    assertThat(result.openFrame(1).readAll()).containsExactly(second);
    assertThat(result.openEntriesFrom(1).readAll()).containsExactly(second);
  }

  @Test
  void shouldIndexDeduplicatedMarkersAndPreserveGapMarker() throws IOException {
    // given
    final var journal =
        List.of(
            TestBackupLog.entry(1, 1, 1, 1, 8),
            markerEntry(2, 2, 10, 1),
            markerEntry(3, 3, 20, 2),
            TestBackupLog.entry(4, 4, 1, 1, 8));
    put(store, history, journal.subList(0, 3));
    final var gap = ByteBuffer.allocate(Long.BYTES).putLong(2L).array();
    store.put(
        key(4),
        segment(
            LOG_ID,
            history,
            journal.subList(1, 4),
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                Map.of(BackupSegmentMetadataKeys.NON_CONTIGUOUS, gap))));

    // when
    assertThat(rollUp(store)).isOne();

    // then - deduplicated marker index + preserved gap marker answer with zero body reads
    final var rollup = rollups().getFirst();
    assertThat(rollup.metadata().unknown().get(BackupSegmentMetadataKeys.NON_CONTIGUOUS))
        .isEqualTo(gap);
    assertThat(streamMarkersWithoutInputs(1, 4, 0))
        .containsExactly(new Marker(2, 10, 1, 5_000, 3), new Marker(3, 20, 2, 5_000, 3));
  }

  @Test
  void shouldSampleMarkersAbove256InRollupAndFallBackToBodyScan() throws IOException {
    // given - each broker segment fits within 256 markers, while the merged rollup exceeds it
    final List<BackupSegmentEntry> journal = new ArrayList<>();
    for (int i = 1; i <= 300; i++) {
      journal.add(markerEntry(i, i + 1, i, i));
    }
    put(store, history, journal.subList(0, 150));
    final var gap = ByteBuffer.allocate(Long.BYTES).putLong(151L).array();
    store.put(
        key(300),
        segment(
            LOG_ID,
            history,
            journal.subList(150, 300),
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                Map.of(BackupSegmentMetadataKeys.NON_CONTIGUOUS, gap))));

    // when
    assertThat(rollUp(store)).isOne();

    // then - metadata records total count and representative subset; restore points still scan all
    final var rollup = rollups().getFirst();
    assertThat(rollup.metadata().unknown().get(BackupSegmentMetadataKeys.NON_CONTIGUOUS))
        .isEqualTo(gap);
    final var index =
        ByteBuffer.wrap(rollup.metadata().unknown().get(BackupSegmentMetadataKeys.MARKER_INDEX))
            .order(ByteOrder.LITTLE_ENDIAN);
    assertThat(index.getLong()).isEqualTo(1L);
    assertThat(index.getLong()).isEqualTo(300L);
    assertThat(index.getLong()).isEqualTo(300L);
    final int rowCount = index.getInt();
    assertThat(rowCount).isBetween(1, 256);
    assertThat(index.remaining()).isEqualTo(rowCount * 36);
    final var expected = new ArrayList<Marker>(300);
    for (int i = 1; i <= 300; i++) {
      expected.add(new Marker(i, i, i, 5_000, 3));
    }
    assertThat(streamMarkersWithoutInputs(1, 300, 1)).containsExactlyElementsOf(expected);
  }

  @Test
  void shouldOmitMarkerIndexInRollupWhenRecordCannotBeClassified() throws IOException {
    // given
    final var invalidCheckpoint =
        new CheckpointRecord()
            .setCheckpointType(CheckpointType.MARKER)
            .setCheckpointId(99)
            .setCheckpointPosition(2)
            .setCheckpointTimestamp(5_000)
            .setNumberOfPartitions(3)
            .setSnapshotId("x".repeat(64 * 1024));
    final var unclassifiable =
        TestBackupLog.recordEntry(
            2,
            3,
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.CHECKPOINT)
                .intent(CheckpointIntent.CREATED),
            invalidCheckpoint);
    put(store, history, List.of(markerEntry(1, 2, 10, 1), unclassifiable));
    final var gap = ByteBuffer.allocate(Long.BYTES).putLong(3L).array();
    store.put(
        key(3),
        segment(
            LOG_ID,
            history,
            List.of(markerEntry(3, 4, 30, 2)),
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                Map.of(BackupSegmentMetadataKeys.NON_CONTIGUOUS, gap))));

    // when
    assertThat(rollUp(store)).isOne();

    // then - rollup still publishes, preserves gap marker, omits index and scans cleanly
    final var rollup = rollups().getFirst();
    assertThat(rollup.metadata().unknown())
        .containsOnlyKeys(BackupSegmentMetadataKeys.NON_CONTIGUOUS);
    assertThat(rollup.metadata().unknown().get(BackupSegmentMetadataKeys.NON_CONTIGUOUS))
        .isEqualTo(gap);
    assertThat(streamMarkersWithoutInputs(1, 3, 1))
        .containsExactly(new Marker(1, 10, 1, 5_000, 3), new Marker(3, 30, 2, 5_000, 3));
  }

  @Test
  void shouldReplayEachEntryOnceFromMixOfBrokerSegmentsAndRollup() throws IOException {
    // given
    TestBackupLog.putRoot(store, history);
    final var journal = entries(1, 1, 4, 1);
    final var first = put(store, history, journal.subList(0, 2));
    put(store, history, journal.subList(2, 4), "ffffffffffff");
    final var rollup = new BackupSegmentKey(LOG_ID, history, 4, "000000000000").key();
    final List<String> reads = new ArrayList<>();
    final var mixed =
        new ForwardingObjectStore(store) {
          @Override
          public void putStagedFile(final String key, final Path file) {
            // Fix the random suffix so [1..4] sorts before [3..4].
            super.putStagedFile(rollup, file);
          }

          @Override
          public Optional<InputStream> openRange(
              final String key, final long offset, final long length) {
            reads.add(key);
            return super.openRange(key, offset, length);
          }
        };
    assertThat(rollUp(mixed)).isOne();
    reads.clear();

    // when
    final List<BackupSegmentEntry> restored = new ArrayList<>();
    new BackupLogView(mixed, Runnable::run)
        .streamIndexRange(LOG_ID, history, 1, 4, TestBackupLog.collectInto(restored));

    // then
    assertThat(reads).containsExactly(first, rollup);
    assertThat(restored).containsExactlyElementsOf(journal);
  }

  @Test
  void shouldOnlyMergeConsecutiveOldBrokerSegments() throws IOException {
    // given
    final var marked =
        BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(Map.of(0x7001, new byte[0]));
    store.put(key(1), segment(LOG_ID, history, entries(1, 1, 1, 1), marked));
    put(store, history, entries(2, 2, 1, 1));
    for (final var level : List.of(BackupSegmentLevel.ROLLUP, BackupSegmentLevel.of(42))) {
      store.put(
          key(3),
          segment(
              LOG_ID,
              history,
              entries(3, 3, 1, 1),
              BackupSegmentWriter.Options.DEFAULT.withLevel(level)));
    }
    put(store, history, entries(4, 4, 1, 1));
    store.put(key(5), segment(LOG_ID, history, entries(5, 5, 1, 1), marked));
    final var recent = put(store, history, entries(6, 6, 1, 1));
    put(store, history, entries(7, 7, 1, 1));
    put(store, history, entries(9, 9, 1, 1));

    // when
    assertThat(rollUp(withRecentCopy(recent))).isEqualTo(2);

    // then
    final var results = rollups();
    assertThat(results)
        .extracting(s -> s.footer().indices())
        .containsExactly(new IndexRange(1, 2), new IndexRange(3, 3), new IndexRange(4, 5));
    assertThat(results.getFirst().metadata().unknown())
        .containsOnlyKeys(BackupSegmentMetadataKeys.MARKER_INDEX);
    assertThat(results.getLast().metadata().unknown().get(0x7001))
        .isEqualTo(ByteBuffer.allocate(Long.BYTES).putLong(5).array());
  }

  @Test
  void shouldStayWithinForksAndTenant() throws IOException {
    // given
    final var parent = UUID.randomUUID();
    final var child = UUID.randomUUID();
    TestBackupLog.putRoot(store, parent);
    TestBackupLog.putFork(store, history, parent, 2);
    TestBackupLog.putFork(store, child, history, 5);
    final var middle = new BackupLogView(store).resolveLineage(LOG_ID, child, 9).stretches().get(1);
    put(store, history, entries(1, 1, 2, 7));
    put(store, history, entries(2, 2, 2, 7));
    put(store, history, entries(3, 3, 2, 1));
    put(store, history, entries(5, 5, 1, 1));
    put(store, history, entries(5, 5, 2, 7));
    put(store, child, entries(6, 6, 2, 3));
    final var tenant = new LogId(LOG_ID.clusterId(), LOG_ID.tenantId() + "2", 1);
    final var foreign = BackupSegmentKey.random(tenant, history, 5).key();
    store.put(
        foreign,
        segment(tenant, history, entries(4, 4, 2, 7), BackupSegmentWriter.Options.DEFAULT));
    final var prefix = LOG_ID.segmentsPrefix(history);
    store.put(prefix + "unrecognized.seg", new byte[0]);
    final var scoped =
        new ForwardingObjectStore(store) {
          @Override
          public List<StoredObject> list(
              final String requested, final @Nullable String after, final int limit) {
            assertThat(requested).isEqualTo(prefix);
            return super.list(requested, after, limit);
          }

          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            final var parsed = BackupSegmentKey.parse(key);
            assertThat(parsed.logId()).isEqualTo(LOG_ID);
            assertThat(parsed.lastIndex()).isBetween(3L, 5L);
            return super.getRange(key, offset, length);
          }
        };

    // when
    assertThat(new BackupLogRollup(scoped, compressor, scratch).rollUp(LOG_ID, middle, CUTOFF))
        .isOne();

    // then
    assertThat(rollups())
        .extracting(s -> s.footer().indices())
        .containsExactly(new IndexRange(3, 5));
    assertThat(store.size()).isEqualTo(12);
    assertThat(store.head(foreign)).isPresent();
  }

  @Test
  void shouldNotRollUpWhenSegmentWithSameEndCrossesFork() throws IOException {
    // given
    put(store, history, entries(3, 3, 1, 1));
    put(store, history, entries(4, 4, 1, 1));
    put(store, history, entries(2, 2, 3, 1));

    // when
    final int written =
        new BackupLogRollup(store, compressor, scratch)
            .rollUp(LOG_ID, new Stretch(history, 2, 4), CUTOFF);

    // then
    assertThat(written).isZero();
    assertThat(rollups()).isEmpty();
  }

  @Test
  void shouldWriteLongerRollupNextToExistingOne() throws IOException {
    // given
    final var journal = entries(1, 1, 4, 1);
    for (final var entry : journal) {
      put(store, history, List.of(entry));
    }
    final var gap = ByteBuffer.allocate(Long.BYTES).putLong(3).array();
    final var options =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(BackupSegmentLevel.ROLLUP)
            .withExtraMetadata(Map.of(0x7001, gap));
    final var existing = key(4);
    store.put(existing, segment(LOG_ID, history, journal.subList(2, 4), options));
    final var brokerOnly =
        new ForwardingObjectStore(store) {
          @Override
          public Optional<InputStream> openRange(
              final String key, final long offset, final long length) {
            assertThat(key).isNotEqualTo(existing);
            return super.openRange(key, offset, length);
          }
        };

    // when
    assertThat(rollUp(brokerOnly)).isOne();

    // then
    final var extended =
        rollups().stream()
            .filter(segment -> segment.footer().indices().first() == 1)
            .findFirst()
            .orElseThrow();
    assertThat(extended.openFrame(0).readAll()).containsExactlyElementsOf(journal);
    assertThat(extended.metadata().unknown().get(0x7001)).isEqualTo(gap);
    assertThat(rollUp(brokerOnly)).isZero();
  }

  @Test
  void shouldWaitForRecentSegmentWithSameEnd() throws IOException {
    // given
    put(store, history, entries(1, 1, 1, 1));
    put(store, history, entries(2, 2, 1, 1), "000000000000");
    final var recent = new BackupSegmentKey(LOG_ID, history, 2, "000000000001").key();
    store.put(
        recent,
        segment(
            LOG_ID,
            history,
            entries(1, 1, 2, 1),
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(Map.of(0x7001, new byte[0]))));

    // when / then
    assertThat(rollUp(withRecentCopy(recent))).isZero();
    assertThat(rollups()).isEmpty();
    assertThat(rollUp(store)).isOne();
    assertThat(rollups().getFirst().metadata().unknown())
        .containsOnlyKeys(
            BackupSegmentMetadataKeys.NON_CONTIGUOUS, BackupSegmentMetadataKeys.MARKER_INDEX);
  }

  @Test
  void shouldNotRollUpWhenSegmentWithSameEndHasUnknownLevel() throws IOException {
    // given
    put(store, history, entries(1, 1, 1, 1));
    put(store, history, entries(2, 2, 1, 1));
    final var unknown = BackupSegmentWriter.Options.DEFAULT.withLevel(BackupSegmentLevel.of(42));
    store.put(key(2), segment(LOG_ID, history, entries(2, 2, 1, 1), unknown));

    // when / then
    assertThat(rollUp(store)).isZero();
    assertThat(store.size()).isEqualTo(3);
  }

  @Test
  void shouldKeepTrailingSegmentsWithoutRecordsSeparate() throws IOException {
    // given
    final var nested = TestBackupLog.entry(2, -1, 0, 0, 0);
    put(
        store,
        history,
        List.of(TestBackupLog.entry(1, 1, 1, 1, 8), nested, TestBackupLog.entry(3, 2, 1, 1, 8)));
    put(store, history, List.of(nested));
    put(store, history, List.of(TestBackupLog.entry(4, -1, 0, 0, 0)));
    put(store, history, List.of(TestBackupLog.entry(5, -1, 0, 0, 0)));

    // when
    assertThat(rollUp(store)).isEqualTo(2);

    // then
    assertThat(rollups())
        .extracting(s -> s.footer().indices())
        .containsExactly(new IndexRange(1, 3), new IndexRange(4, 5));
    assertThat(
            new BackupLogView(store)
                .latestSegmentWithRecords(LOG_ID, history, 0)
                .orElseThrow()
                .footer()
                .indices()
                .last())
        .isEqualTo(3);
  }

  @Test
  void shouldEnforceLimits() throws IOException {
    // given
    final var entry = TestBackupLog.entry(1, 0, 1, 7, 8);
    final var bytes = segment(history, List.of(entry));
    for (int copy = 0; copy < 3; copy++) {
      store.put(key(1), bytes);
    }
    final long staged = 3 * BackupSegmentFooter.decode(bytes).bodyLength();
    final long decoded =
        5L * (BackupSegmentWriter.ENTRY_HEADER_LENGTH + entry.serializedRecord().capacity());

    // when / then
    assertThatThrownBy(() -> rollUp(new Limits(2, 1_000, staged, decoded)))
        .hasMessageContaining("Too many objects");
    assertThat(rollUp(new Limits(3, 1, staged, decoded))).isOne();
    store.delete(rollupKey());
    assertSkipped(new Limits(6, 1_000, staged - 1, decoded), "compressed bytes");
  }

  @Test
  void shouldCountRereadSegmentsTowardsDecodedLimit() throws IOException {
    // given - two small segments that overlap with a large one
    final var journal = entries(1, 1, 40, 1);
    put(store, history, journal);
    final var nested = journal.get(1);
    put(store, history, List.of(nested));
    put(store, history, List.of(nested));
    final long body =
        journal.stream()
            .mapToLong(
                entry ->
                    BackupSegmentWriter.ENTRY_HEADER_LENGTH + entry.serializedRecord().capacity())
            .sum();
    final long expected =
        3 * body
            + 2L * (BackupSegmentWriter.ENTRY_HEADER_LENGTH + nested.serializedRecord().capacity());

    // when / then
    assertThat(rollUp(new Limits(3, 1, 100_000, expected))).isOne();
    store.delete(rollupKey());
    assertSkipped(new Limits(6, 1_000, 100_000, expected - 1), "limit of decoded bytes");
  }

  @Test
  void shouldStartNewRollupOnceTargetSizeIsReached() throws IOException {
    // given
    long target = 0;
    for (int index = 1; index <= 4; index++) {
      final var object = segment(history, entries(index, index, 1, 1));
      store.put(key(index), object);
      if (index <= 2) {
        target += BackupSegmentFooter.decode(object).bodyLength();
      }
    }

    // when
    assertThat(rollUp(new Limits(4, target, 100_000, 100_000))).isEqualTo(2);

    // then
    assertThat(rollups())
        .extracting(s -> s.footer().indices())
        .containsExactly(new IndexRange(1, 2), new IndexRange(3, 4));
  }

  @Test
  void shouldNotSplitOverlappingSegments() throws IOException {
    // given
    long target = 0;
    for (int index = 1; index <= 4; index++) {
      final var object = segment(history, entries(index, index, 2, 1));
      store.put(key(index + 1), object);
      target += BackupSegmentFooter.decode(object).bodyLength();
    }
    put(store, history, entries(6, 6, 1, 1));

    // when
    assertThat(rollUp(new Limits(5, target, 100_000, 100_000))).isOne();

    // then
    assertThat(rollups().getFirst().footer().indices()).isEqualTo(new IndexRange(1, 5));
  }

  @Test
  void shouldSkipConflictingEntries() throws IOException {
    // given
    put(store, history, entries(1, 1, 5, 1));
    put(store, history, entries(2, 2, 1, 1));
    put(store, history, entries(3, 3, 2, 2));

    // when / then
    assertSkipped(DEFAULT_LIMITS, "at index 3");
  }

  @Test
  void shouldSkipConflictWithSegmentWithoutRecords() throws IOException {
    // given - only the last entry overlaps
    put(store, history, entries(1, 1, 2, 1));
    put(store, history, List.of(TestBackupLog.entry(2, -1, 0, 0, 0)));

    // when / then
    assertSkipped(DEFAULT_LIMITS, "at index 2");
  }

  @Test
  void shouldYieldAfterReachingFrameLimitAndResumeWithoutLosingEntries() throws Exception {
    // given - eight entries totaling 4 MiB with headers (less without), plus trailing entries
    TestBackupLog.putRoot(store, history);
    final List<BackupSegmentEntry> journal = new ArrayList<>(entries(1, 1, 7, 1));
    final int sevenBytes =
        journal.stream()
            .mapToInt(
                entry ->
                    BackupSegmentWriter.ENTRY_HEADER_LENGTH + entry.serializedRecord().capacity())
            .sum();
    final int probeLength = 4_190_000;
    final var probe = TestBackupLog.entry(8, 8, 1, 1, probeLength);
    final int probeBytes =
        BackupSegmentWriter.ENTRY_HEADER_LENGTH + probe.serializedRecord().capacity();
    final int delta = BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES - sevenBytes - probeBytes;
    journal.add(TestBackupLog.entry(8, 8, 1, 1, probeLength + delta));
    journal.add(TestBackupLog.entry(9, 9, 1, 1, 8));
    journal.add(TestBackupLog.entry(10, 10, 1, 1, 8));
    final int frameRawBytes =
        journal.subList(0, 8).stream().mapToInt(e -> e.serializedRecord().capacity()).sum();
    final int frameEncodedBytes = frameRawBytes + 8 * BackupSegmentWriter.ENTRY_HEADER_LENGTH;
    assertThat(frameRawBytes).isLessThan(BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES);
    assertThat(frameEncodedBytes).isEqualTo(BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES);

    final var first = put(store, history, journal.subList(0, 9));
    final var second = put(store, history, journal.subList(9, 10));

    final var budget = BackupCompressionBudget.withConcurrency(1);
    final List<String> events = Collections.synchronizedList(new ArrayList<>());
    final var contender = new AtomicReference<@Nullable Thread>();
    final var contenderFailure = new AtomicReference<@Nullable Throwable>();

    // when - spy the first segment's cursor (opened on this thread) to detect when turn 1 yields
    try (final var rollupCompressor =
            BackupCompressor.create(budget, () -> null, 1, "rollup-yield-");
        final var contenderCompressor =
            BackupCompressor.create(budget, () -> null, 1, "contender-");
        final var segments = mockStatic(BackupSegment.class, CALLS_REAL_METHODS)) {
      segments
          .when(
              () ->
                  BackupSegment.openEntries(any(InputStream.class), any(BackupSegmentFooter.class)))
          .thenAnswer(
              call -> {
                final var cursor = (BackupSegmentEntryCursor) call.callRealMethod();
                return new BackupSegmentEntryCursor() {
                  @Override
                  public @Nullable BackupSegmentEntryView next() throws IOException {
                    final var entry = cursor.next();
                    if (entry != null) {
                      events.add("read " + entry.index());
                      if (entry.index() == 1) {
                        final var thread =
                            Thread.ofPlatform()
                                .start(
                                    () -> {
                                      try {
                                        contenderCompressor.compress(() -> events.add("yielded"));
                                      } catch (final Throwable t) {
                                        contenderFailure.set(t);
                                      }
                                    });
                        contender.set(thread);
                        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        while (LockSupport.getBlocker(thread) == null) {
                          assertThat(System.nanoTime()).isLessThan(deadline);
                          Thread.onSpinWait();
                        }
                      }
                    }
                    return entry;
                  }

                  @Override
                  public void close() throws IOException {
                    cursor.close();
                  }
                };
              });
      assertThat(
              new BackupLogRollup(store, rollupCompressor, scratch).rollUp(LOG_ID, stretch, CUTOFF))
          .isOne();
    }
    final var contenderThread = Objects.requireNonNull(contender.get());
    contenderThread.join(TimeUnit.SECONDS.toMillis(5));
    assertThat(contenderThread.isAlive()).isFalse();
    assertThat(contenderFailure.get()).isNull();

    // then - yields right after entry 8 reaches 4 MiB, before reading entry 9
    assertThat(events)
        .containsExactly(
            "read 1", "read 2", "read 3", "read 4", "read 5", "read 6", "read 7", "read 8",
            "yielded", "read 9");
    final var rollup = rollups().getFirst();
    assertThat(rollup.metadata().frameIndex()).hasSize(2);
    assertThat(rollup.openFrame(0).readAll()).containsExactlyElementsOf(journal.subList(0, 8));
    assertThat(rollup.openFrame(1).readAll()).containsExactlyElementsOf(journal.subList(8, 10));

    store.delete(List.of(first, second));
    final List<BackupSegmentEntry> restored = new ArrayList<>();
    new BackupLogView(store, Runnable::run)
        .streamIndexRange(LOG_ID, history, 1, 10, TestBackupLog.collectInto(restored));
    assertThat(restored).containsExactlyElementsOf(journal);
  }

  @Test
  void shouldCloseEachSegmentBeforeOpeningTheNext() throws IOException {
    // given
    final var bodies = new ByteArrayOutputStream();
    final List<Input> run = new ArrayList<>();
    for (int index = 1; index <= 2; index++) {
      final var bytes = segment(history, entries(index, index, 1, 1));
      final var footer = BackupSegmentFooter.decode(bytes);
      bodies.write(bytes, 0, Math.toIntExact(footer.bodyLength()));
      run.add(new Input(key(index), footer));
    }
    final List<String> events = new ArrayList<>();

    // when
    try (final var segments = mockStatic(BackupSegment.class, CALLS_REAL_METHODS)) {
      segments
          .when(
              () ->
                  BackupSegment.openEntries(any(InputStream.class), any(BackupSegmentFooter.class)))
          .thenAnswer(
              call -> {
                final BackupSegmentFooter footer = call.getArgument(1);
                final long index = footer.indices().first();
                events.add("open " + index);
                final var cursor = (BackupSegmentEntryCursor) call.callRealMethod();
                return new BackupSegmentEntryCursor() {
                  @Override
                  public @Nullable BackupSegmentEntryView next() throws IOException {
                    return cursor.next();
                  }

                  @Override
                  public void close() throws IOException {
                    events.add("close " + index);
                    cursor.close();
                  }
                };
              });
      try (final var entries =
              new RollupEntries(
                  scratch, new ByteArrayInputStream(bodies.toByteArray()), run, Long.MAX_VALUE);
          final var writer =
              BackupSegmentWriter.open(new ByteArrayOutputStream(), LOG_ID, history)) {
        assertThat(entries.writeFrame(writer)).isNotNull();
      }
    }

    // then
    assertThat(events).containsExactly("open 1", "close 1", "open 2", "close 2");
  }

  @Test
  void shouldVerifyDuplicateSegments() throws IOException {
    // given
    put(store, history, entries(1, 1, 4, 1));
    final var duplicate = segment(history, entries(2, 2, 2, 1));
    store.put(key(3), TestBackupLog.withFooterTimestamp(duplicate, 77));

    // when / then
    assertSkipped(DEFAULT_LIMITS, "timestamp");
  }

  @Test
  void shouldSkipCorruptSegment() throws IOException {
    // given
    put(store, history, entries(1, 1, 2, 1));
    final var bytes = segment(history, entries(3, 3, 2, 1));
    bytes[0] ^= 1;
    store.put(key(4), bytes);

    // when / then
    assertSkipped(DEFAULT_LIMITS, "Corrupt");
  }

  @Test
  void shouldIgnoreInvalidSegmentAndSkipRollupWithSameEnd() throws IOException {
    // given
    put(store, history, entries(1, 1, 1, 1));
    put(store, history, entries(2, 2, 1, 1));
    final var other = new LogId("cluster", "other", 1);
    store.put(
        key(2), segment(other, history, entries(2, 2, 1, 1), BackupSegmentWriter.Options.DEFAULT));

    // when / then
    assertSkipped(DEFAULT_LIMITS, "Metadata belongs");
  }

  @Test
  void shouldFailOnStoreDiskAndShutdownErrors() throws IOException {
    // given
    put(store, history, entries(1, 1, 1, 1));
    put(store, history, entries(2, 2, 1, 1));
    final var unavailable =
        new ForwardingObjectStore(store) {
          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            throw new IllegalStateException("access denied");
          }
        };
    final var file = Files.createTempFile("rollup-", ".file");

    // when / then
    assertThatThrownBy(() -> rollUp(unavailable))
        .isInstanceOfSatisfying(
            BackupLogException.class, e -> assertThat(e.isStoreFailure()).isTrue());
    try {
      final var noDisk = new BackupLogRollup(store, compressor, file);
      assertThatThrownBy(() -> noDisk.rollUp(LOG_ID, stretch, CUTOFF))
          .isInstanceOf(FileAlreadyExistsException.class);
    } finally {
      Files.delete(file);
    }
    try {
      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> rollUp(store)).isInstanceOf(IOException.class);
    } finally {
      assertThat(Thread.interrupted()).isTrue();
    }
    compressor.close();
    assertThatThrownBy(() -> rollUp(store)).hasMessageContaining("closed");
    assertThat(store.size()).isEqualTo(2);
  }

  @Test
  void shouldSkipMissingPositions() throws IOException {
    // given
    put(store, history, entries(1, 1, 2, 1));
    put(store, history, entries(3, 4, 2, 1));

    // when / then
    assertSkipped(DEFAULT_LIMITS, "does not follow the previous segment");
  }

  @Test
  void shouldKeepInputsAndCleanUpOnFailure() throws IOException {
    // given
    final var first = put(store, history, entries(1, 1, 2, 1));
    final var second = put(store, history, entries(3, 3, 2, 1));
    final var missing =
        new ForwardingObjectStore(store) {
          @Override
          public Optional<InputStream> openRange(
              final String key, final long offset, final long length) {
            return key.equals(second) ? Optional.empty() : super.openRange(key, offset, length);
          }
        };
    final var unacknowledged =
        new ForwardingObjectStore(store) {
          @Override
          public void putStagedFile(final String key, final Path file) {
            super.putStagedFile(key, file);
            throw new IllegalStateException("lost response");
          }
        };

    // when
    assertThatThrownBy(() -> rollUp(missing)).isInstanceOf(IOException.class);
    assertThat(store.size()).isEqualTo(2);
    assertThat(scratch).isEmptyDirectory();
    assertThatThrownBy(() -> rollUp(unacknowledged)).hasMessage("lost response");
    assertThat(scratch).isEmptyDirectory();
    assertThat(rollUp(store)).isZero();

    // then
    assertThat(store.head(first)).isPresent();
    assertThat(store.head(second)).isPresent();
    assertThat(rollups())
        .hasSize(1)
        .allSatisfy(s -> assertThat(s.footer().indices()).isEqualTo(new IndexRange(1, 4)));
  }

  /**
   * Asserts that the stored segments are skipped, but that a rollup after them is still written.
   */
  private void assertSkipped(final Limits limits, final String reason) throws IOException {
    final var before = store.list("", null, 100);
    put(store, history, entries(101, 101, 1, 1));
    put(store, history, entries(102, 102, 1, 1));

    try (final var logs = LogCapturer.capturing(BackupLogRollup.class, Level.WARN)) {
      assertThat(rollUp(limits)).isOne();
      assertThat(logs.messagesAt(Level.WARN)).hasSize(1);
      assertThat(logs.containsInMessagesOrThrowables(reason)).isTrue();
    }

    assertThat(rollups())
        .extracting(s -> s.footer().indices())
        .containsExactly(new IndexRange(101, 102));
    assertThat(store.list("", null, 100)).containsAll(before).hasSize(before.size() + 3);
    assertThat(scratch).isEmptyDirectory();
    // retrying neither repeats the finished rollup nor writes the skipped one
    assertThat(rollUp(limits)).isZero();
  }

  private String rollupKey() throws IOException {
    for (final var object : store.list(LOG_ID.segmentsPrefix(history), null, 100)) {
      final var bytes = store.get(object.key()).orElseThrow();
      if (BackupSegmentFooter.decode(bytes).level().equals(BackupSegmentLevel.ROLLUP)) {
        return object.key();
      }
    }
    throw new AssertionError("Expected a rollup");
  }

  private ObjectStore withRecentCopy(final String recent) {
    return new ForwardingObjectStore(store) {
      @Override
      public List<StoredObject> list(
          final String prefix, final @Nullable String after, final int limit) {
        return super.list(prefix, after, Math.min(limit, 2)).stream()
            .map(o -> recent.equals(o.key()) ? new StoredObject(recent, o.size(), CUTOFF) : o)
            .toList();
      }
    };
  }

  private int rollUp(final Limits limits) throws IOException {
    return new BackupLogRollup(store, compressor, scratch, limits).rollUp(LOG_ID, stretch, CUTOFF);
  }

  private int rollUp(final ObjectStore source) throws IOException {
    return new BackupLogRollup(source, compressor, scratch).rollUp(LOG_ID, stretch, CUTOFF);
  }

  private static BackupSegmentEntry markerEntry(
      final long index, final long position, final long id, final long checkpointPosition) {
    return TestBackupLog.recordEntry(
        index,
        position,
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.CHECKPOINT)
            .intent(CheckpointIntent.CREATED),
        new CheckpointRecord()
            .setCheckpointType(CheckpointType.MARKER)
            .setCheckpointId(id)
            .setCheckpointPosition(checkpointPosition)
            .setCheckpointTimestamp(5_000)
            .setNumberOfPartitions(3));
  }

  private List<Marker> streamMarkersWithoutInputs(
      final long from, final long to, final int expectedBodyReads) throws IOException {
    final var isolated = new InMemoryObjectStore();
    for (final var rollup : rollups()) {
      final var key =
          new BackupSegmentKey(LOG_ID, history, rollup.footer().indices().last(), "000000000000")
              .key();
      isolated.put(key, store.get(findRollupKey(rollup)).orElseThrow());
    }
    final List<Integer> bodyReads = new ArrayList<>();
    final var counted =
        new ForwardingObjectStore(isolated) {
          @Override
          public Optional<InputStream> openRange(
              final String key, final long offset, final long length) {
            bodyReads.add(1);
            return super.openRange(key, offset, length);
          }
        };
    final List<Marker> markers = new ArrayList<>();
    new BackupLogView(counted).streamMarkers(LOG_ID, history, from, to, markers::add);
    assertThat(bodyReads).hasSize(expectedBodyReads);
    return markers;
  }

  private String findRollupKey(final BackupSegment target) throws IOException {
    for (final var object : store.list(LOG_ID.segmentsPrefix(history), null, 100)) {
      if (BackupSegmentKey.tryParse(object.key()).isEmpty()) {
        continue;
      }
      final var bytes = store.get(object.key()).orElseThrow();
      final var footer = BackupSegmentFooter.decode(bytes);
      if (footer.level().equals(BackupSegmentLevel.ROLLUP) && footer.equals(target.footer())) {
        return object.key();
      }
    }
    throw new AssertionError("Missing rollup key");
  }

  private String key(final long last) {
    return BackupSegmentKey.random(LOG_ID, history, last).key();
  }

  private List<BackupSegment> rollups() throws IOException {
    final List<BackupSegment> rollups = new ArrayList<>();
    for (final var object : store.list(LOG_ID.segmentsPrefix(history), null, 100)) {
      final var key = BackupSegmentKey.tryParse(object.key());
      if (key.isEmpty()) {
        continue;
      }
      final var opened =
          BackupSegment.open(
              object.size(),
              (offset, length) ->
                  store.getRange(object.key(), offset, Math.toIntExact(length)).orElseThrow());
      if (opened.footer().level().equals(BackupSegmentLevel.ROLLUP)) {
        opened.verifyIdentity(key.get(), LOG_ID);
        rollups.add(opened);
      }
    }
    return rollups;
  }
}

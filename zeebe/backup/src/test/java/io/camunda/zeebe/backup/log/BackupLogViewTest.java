/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static io.camunda.zeebe.backup.log.TestBackupLog.collectInto;
import static io.camunda.zeebe.backup.log.TestBackupLog.entries;
import static io.camunda.zeebe.backup.log.TestBackupLog.entry;
import static io.camunda.zeebe.backup.log.TestBackupLog.entryWithPositions;
import static io.camunda.zeebe.backup.log.TestBackupLog.put;
import static io.camunda.zeebe.backup.log.TestBackupLog.putFork;
import static io.camunda.zeebe.backup.log.TestBackupLog.putRoot;
import static io.camunda.zeebe.backup.log.TestBackupLog.putSnapshot;
import static io.camunda.zeebe.backup.log.TestBackupLog.segment;
import static io.camunda.zeebe.backup.segment.BackupSegmentLevel.BROKER;
import static io.camunda.zeebe.backup.segment.BackupSegmentLevel.ROLLUP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupLogViewTest {

  private static final UUID H0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final UUID H1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID H2 = UUID.fromString("01960000-0000-7000-8000-000000000002");

  private final InMemoryObjectStore memory = new InMemoryObjectStore();
  private final RecordingStore store = new RecordingStore(memory);
  private final List<Duration> sleeps = new CopyOnWriteArrayList<>();

  private BackupLogView view(final ObjectStore objectStore, final int pageSize) {
    return new BackupLogView(objectStore, pageSize, Thread::startVirtualThread, sleeps::add);
  }

  private BackupLogView view() {
    return view(store, 1_000);
  }

  private List<BackupSegmentEntry> streamRange(
      final BackupLogView view, final UUID historyId, final long fromIndex, final long toIndex) {
    final List<BackupSegmentEntry> streamed = new ArrayList<>();
    view.streamIndexRange(LOG_ID, historyId, fromIndex, toIndex, collectInto(streamed));
    return streamed;
  }

  /** Entries {@code [1, count]} with 8 KiB values, so a segment body spans many reads. */
  private static List<BackupSegmentEntry> largeLog(final int count) {
    return LongStream.rangeClosed(1, count).mapToObj(i -> entry(i, i, 1, 0, 8 * 1024)).toList();
  }

  private static List<Long> indices(final List<BackupSegmentEntry> entries) {
    return entries.stream().map(BackupSegmentEntry::index).toList();
  }

  private static void awaitQuietly(final CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static List<String> keys(final List<BackupLogView.UploadedSegment> segments) {
    return segments.stream().map(BackupLogView.UploadedSegment::key).toList();
  }

  @Nested
  final class Lineage {

    @Test
    void shouldResolveLineageAcrossRepeatedEmptyForks() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H1, 100);

      // when
      final var lineage = view().resolveLineage(LOG_ID, H2, 150);

      // then
      assertThat(lineage.stretches())
          .containsExactly(
              new Stretch(H0, 0, 100), new Stretch(H1, 100, 100), new Stretch(H2, 100, 150));
      assertThat(store.listCalls()).isZero();
    }

    @Test
    void shouldFailOnMissingManifest() {
      // given
      putFork(memory, H1, H0, 100);

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H1, 150))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(H1.toString())
          .hasMessageContaining("Missing history manifest for history " + H0);
    }

    @Test
    void shouldFailOnManifestOfAnotherPartition() {
      // given
      memory.put(
          LOG_ID.historyManifestKey(H0),
          HistoryManifest.root(H0, 2, TestBackupLog.HISTORY_CREATED_AT).toJson());

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H0, 150))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("partition 2");
    }

    @Test
    void shouldFailOnCorruptManifest() {
      // given
      memory.put(LOG_ID.historyManifestKey(H0), "{not json".getBytes());

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H0, 150))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Corrupt history manifest");
    }
  }

  @Nested
  final class SnapshotSelection {

    @Test
    void shouldAcceptChildSnapshotBeforeItsForkIndex() {
      // given - snapshot indices follow the uploaded log, so the child's snapshot lies before its
      // fork index; a later snapshot belongs to a history off the lineage
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H0, 100);
      putSnapshot(memory, "99-1-99-99", 99, 99, Optional.of(H1));
      putSnapshot(memory, "100-1-99-99", 100, 99, Optional.of(H2));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H1, 1_000);

      // then
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("99-1-99-99");
    }

    @Test
    void shouldAcceptSnapshotsAtForkIndexAcrossRepeatedEmptyForks() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H1, 100);
      putSnapshot(memory, "100-1-100-100", 100, 100, Optional.of(H1));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H2, 1_000);

      // then
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("100-1-100-100");
    }

    @Test
    void shouldCheckSnapshotOfHistoryContributingNoEntriesAgainstItsDescendantFork() {
      // given - H2 forks from H1 before H1's own fork index, so H1 contributes no entries to H2's
      // lineage; H1's snapshots taken before H2's fork index are still on it, unless they lie past
      // that fork index or hold state past H2's fork position
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H1, 50);
      putSnapshot(memory, "60-1-50-50", 60, 50, Optional.of(H1));
      putSnapshot(memory, "45-1-51-51", 45, 51, Optional.of(H1));
      putSnapshot(memory, "40-1-50-50", 40, 50, Optional.of(H1));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H2, 1_000);

      // then
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("40-1-50-50");
    }

    @Test
    void shouldRejectParentSnapshotPastForkIndex() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putSnapshot(memory, "101-1-101-101", 101, 101, Optional.of(H0));
      putSnapshot(memory, "100-1-100-100", 100, 100, Optional.of(H0));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H1, 1_000);

      // then
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("100-1-100-100");
    }

    @Test
    void shouldAcceptUntaggedSnapshotOnlyWithinRootStretch() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putSnapshot(memory, "150-1-150-150", 150, 150, Optional.empty());
      putSnapshot(memory, "90-1-90-90", 90, 90, Optional.empty());

      // when
      final var onFork = view().selectSnapshot(LOG_ID, H1, 1_000);
      final var onRoot = view().selectSnapshot(LOG_ID, H0, 1_000);

      // then
      assertThat(onFork).map(SnapshotManifest::snapshotId).contains("90-1-90-90");
      assertThat(onRoot).map(SnapshotManifest::snapshotId).contains("150-1-150-150");
    }

    @Test
    void shouldRejectAncestorSnapshotHoldingStatePastForkPosition() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100, 100);
      putSnapshot(memory, "90-1-150-150", 90, 150, Optional.of(H0));
      putSnapshot(memory, "85-1-150-150", 85, 150, Optional.empty());
      putSnapshot(memory, "80-1-100-100", 80, 100, Optional.empty());

      // when
      final var onFork = view().selectSnapshot(LOG_ID, H1, 1_000);
      final var onRoot = view().selectSnapshot(LOG_ID, H0, 1_000);

      // then
      assertThat(onFork).map(SnapshotManifest::snapshotId).contains("80-1-100-100");
      assertThat(onRoot).map(SnapshotManifest::snapshotId).contains("90-1-150-150");
    }

    @Test
    void shouldRejectSnapshotNotBeforeCheckpointPosition() {
      // given
      putRoot(memory, H0);
      putSnapshot(memory, "20-1-20-20", 20, 20, Optional.of(H0));
      putSnapshot(memory, "10-1-10-10", 10, 10, Optional.of(H0));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H0, 20);

      // then
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("10-1-10-10");
    }

    @Test
    void shouldReportCorruptSnapshotManifestOnceWithoutRetrying() {
      // given
      putRoot(memory, H0);
      final var manifestKey = LOG_ID.snapshotManifestKey("10-1-10-10");
      memory.put(manifestKey, "{not json".getBytes(StandardCharsets.UTF_8));
      final var manifestReads = new AtomicInteger();
      final var countingStore =
          new ForwardingObjectStore(store) {
            @Override
            public Optional<byte[]> get(final String key) {
              if (key.equals(manifestKey)) {
                manifestReads.incrementAndGet();
              }
              return super.get(key);
            }
          };

      // when / then
      assertThatThrownBy(() -> view(countingStore, 1_000).selectSnapshot(LOG_ID, H0, 20))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(manifestKey);
      assertThat(manifestReads).hasValue(1);
      assertThat(sleeps).isEmpty();
    }

    @Test
    void shouldJudgeNamedSnapshotsBySelectionRules() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      final var parentBeforeFork = manifest("90-1-90-90", 90, Optional.of(H0));
      final var parentPastFork = manifest("101-1-101-101", 101, Optional.of(H0));
      final var childBeforeFork = manifest("99-1-99-99", 99, Optional.of(H1));
      final var offLineage = manifest("98-1-98-98", 98, Optional.of(H2));
      final var untaggedOnFork = manifest("150-1-150-150", 150, Optional.empty());

      // when / then
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, parentBeforeFork, 1_000)).isTrue();
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, parentBeforeFork, 90)).isFalse();
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, parentPastFork, 1_000)).isFalse();
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, childBeforeFork, 1_000)).isTrue();
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, offLineage, 1_000)).isFalse();
      assertThat(view().isEligibleSnapshot(LOG_ID, H1, untaggedOnFork, 1_000)).isFalse();
      assertThat(view().isEligibleSnapshot(LOG_ID, H0, untaggedOnFork, 1_000)).isTrue();
    }

    private static SnapshotManifest manifest(
        final String snapshotId, final long index, final Optional<UUID> historyId) {
      return new SnapshotManifest(
          snapshotId, index, 1, index, index, index, index, historyId, Instant.EPOCH, List.of());
    }
  }

  @Nested
  final class Streaming {

    @Test
    void shouldNotStopOnTargetInParentSuffixDiscardedByFork() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 5);
      final var parent = entries(1, 1, 10, 0);
      final var child = entries(6, 6, 5, 1);
      put(memory, H0, parent, BROKER);
      put(memory, H1, child, BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when
      view().streamUntilPosition(LOG_ID, H1, 1, 8, collectInto(streamed));

      // then
      final var expected = new ArrayList<>(parent.subList(0, 5));
      expected.addAll(child.subList(0, 3));
      assertThat(streamed).containsExactlyElementsOf(expected);
    }

    @Test
    void shouldRejectRootWhoseFirstRecordIsNotAtPositionOne() {
      // given - the root's first entry holds no records, and its first record is at position 20
      putRoot(memory, H0);
      put(
          memory,
          H0,
          List.of(entry(1, -1, 0, 0, 8), entry(2, 20, 1, 0, 8), entry(3, 21, 1, 0, 8)),
          BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 3))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 2 starts at position 20 after position 0");
    }

    @ParameterizedTest
    @ValueSource(longs = {99, 101})
    void shouldRejectPositionGapRightAfterForkWhenNoRecordWasPassedOnBefore(final long fromIndex) {
      // given - the parent's entries 99 and 100 hold no records, so the fork continues after
      // position 98; the child skips positions 99 to 149 after two record-less entries
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100, 98);
      final var parent = new ArrayList<>(entries(1, 1, 98, 0));
      parent.add(entry(99, -1, 0, 0, 8));
      parent.add(entry(100, -1, 0, 0, 8));
      put(memory, H0, parent, BROKER);
      put(
          memory,
          H1,
          List.of(entry(101, -1, 0, 1, 8), entry(102, -1, 0, 1, 8), entry(103, 150, 1, 1, 8)),
          BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H1, fromIndex, 103))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 103 starts at position 150 after position 98");
    }

    @Test
    void shouldRejectParentRecordsEndingBeforeForkPosition() {
      // given - the parent's records passed on end at position 100, but the fork declares that it
      // continues after position 150
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100, 150);
      put(memory, H0, entries(1, 1, 100, 0), BROKER);
      put(memory, H1, entries(101, 101, 3, 1), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamIndexRange(LOG_ID, H1, 99, 103, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to end at its fork position 150, but they end at position 100");
      assertThat(indices(streamed)).containsExactly(99L, 100L);
    }

    @Test
    void shouldRejectForkPositionAfterRecordlessParentStartingAtPositionZero() {
      // given - the root holds no records, so its records end at position 0, but the fork declares
      // that it continues after position 10
      putRoot(memory, H0);
      putFork(memory, H1, H0, 1, 10);
      put(memory, H0, List.of(entry(1, -1, 0, 0, 8)), BROKER);
      put(memory, H1, List.of(entry(2, 11, 1, 1, 8)), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamIndexRange(LOG_ID, H1, 1, 2, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to end at its fork position 10, but they end at position 0");
      assertThat(indices(streamed)).containsExactly(1L);
    }

    @Test
    void shouldRejectPositionGapAfterRecordlessFirstEntryFollowingSkippedRecords() {
      // given - streaming starts at the record-less entry 10, whose object holds the records 1 to 9
      // before it; the next object continues at position 20 instead of 10
      putRoot(memory, H0);
      final var first = new ArrayList<>(entries(1, 1, 9, 0));
      first.add(entry(10, -1, 0, 0, 8));
      put(memory, H0, first, BROKER);
      put(memory, H0, List.of(entry(11, 20, 1, 0, 8)), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamIndexRange(LOG_ID, H0, 10, 11, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 11 starts at position 20 after position 9");
      assertThat(indices(streamed)).containsExactly(10L);
    }

    @ParameterizedTest
    @ValueSource(longs = {99, 101})
    void shouldStreamFromForkBoundaryContinuingAtForkPosition(final long fromIndex) {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100, 98);
      final var parent = new ArrayList<>(entries(1, 1, 98, 0));
      parent.add(entry(99, -1, 0, 0, 8));
      parent.add(entry(100, -1, 0, 0, 8));
      put(memory, H0, parent, BROKER);
      final var child =
          List.of(entry(101, -1, 0, 1, 8), entry(102, -1, 0, 1, 8), entry(103, 99, 1, 1, 8));
      put(memory, H1, child, BROKER);

      // when
      final var streamed = streamRange(view(), H1, fromIndex, 103);

      // then
      assertThat(streamed).endsWith(child.toArray(BackupSegmentEntry[]::new));
    }

    @Test
    void shouldStreamIndexRangeAcrossRepeatedEmptyForks() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H1, 100);
      final var root = entries(1, 1, 110, 0);
      final var abandoned = entries(101, 101, 5, 1);
      final var child = entries(101, 101, 50, 2);
      put(memory, H0, root, BROKER);
      put(memory, H1, abandoned, BROKER);
      put(memory, H2, child, BROKER);

      // when
      final var streamed = streamRange(view(), H2, 90, 120);

      // then
      final var expected = new ArrayList<>(root.subList(89, 100));
      expected.addAll(child.subList(0, 20));
      assertThat(streamed).containsExactlyElementsOf(expected);
    }

    @Test
    void shouldFailWhenTargetPositionIsNeverReached() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamUntilPosition(LOG_ID, H0, 1, 11, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("position 11")
          .hasMessageContaining("ends before index 11");
    }

    @Test
    void shouldRejectPositionGapBetweenEntriesOfSegment() {
      // given
      putRoot(memory, H0);
      final var key = put(memory, H0, List.of(entry(1, 1, 2, 0, 8), entry(2, 5, 1, 0, 8)), BROKER);

      // when / then
      assertThatThrownBy(() -> view().streamUntilPosition(LOG_ID, H0, 1, 3, entry -> {}))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key + " is corrupt")
          .rootCause()
          .hasMessageContaining("consecutive record positions at index 2, but got 5 after 2");
    }

    @Test
    void shouldRejectPositionGapInsideEntry() {
      // given
      putRoot(memory, H0);
      final var key = put(memory, H0, List.of(entryWithPositions(1, 1, 5)), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamUntilPosition(LOG_ID, H0, 1, 3, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key + " is corrupt")
          .rootCause()
          .hasMessageContaining("consecutive record positions at index 1, but got 5 after 1");
      assertThat(streamed).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    void shouldRejectEntryExtendingPastTargetPosition(final long untilPosition) {
      // given
      putRoot(memory, H0);
      put(memory, H0, List.of(entry(1, 1, 3, 0, 8)), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(
              () -> view().streamUntilPosition(LOG_ID, H0, 1, untilPosition, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Expected a record at position " + untilPosition)
          .hasMessageContaining("entry 1 holds positions 1 to 3");
      assertThat(streamed).isEmpty();
    }

    @Test
    void shouldStreamUntilTargetEndingEntry() {
      // given
      putRoot(memory, H0);
      final var log = List.of(entry(1, 1, 3, 0, 8), entry(2, 4, 2, 0, 8));
      put(memory, H0, log, BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when
      view().streamUntilPosition(LOG_ID, H0, 1, 3, collectInto(streamed));

      // then
      assertThat(streamed).containsExactly(log.getFirst());
    }

    @Test
    void shouldStreamFromValidObjectListedAfterInvalidOnesLikeSegmentsCovering() {
      // given - objects sorting before the valid one hold the same entries: one with a corrupt
      // footer, and one written for another partition
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key(),
          new byte[BackupSegmentFooter.LENGTH * 2]);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 10, "000000000001").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log, BROKER, 1024));
      final var valid = put(memory, H0, log, BROKER, "000000000002");

      // when
      final var streamed = streamRange(view(), H0, 1, 10);

      // then
      assertThat(view().segmentsCovering(LOG_ID, H0, 1, 10))
          .map(BackupLogViewTest::keys)
          .hasValue(List.of(valid));
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(valid);
    }

    @Test
    void shouldIgnoreStrayFilesUnderHistoryPrefix() {
      // given
      putRoot(memory, H0);
      final var prefix = LOG_ID.segmentsPrefix(H0);
      memory.put(prefix + "notes.seg", new byte[] {1, 2, 3});
      memory.put(prefix + "00000000000000000005-zzzzzzzzzzzz.seg", new byte[] {1});
      memory.put(prefix + "00000000000000000005-000000000000.seg.tmp", new byte[] {1});
      memory.put(
          new BackupSegmentKey(new LogId("cluster", "tenant", 2), H0, 5, "000000000000").key(),
          new byte[] {1});
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log, BROKER);

      // when
      final var streamed = streamRange(view(), H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
    }

    @Test
    void shouldStreamMultiFrameSegmentEntryByEntry() throws IOException {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 500, 0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 500, "000000000000").key();
      final var bytes = segment(LOG_ID, H0, log, BROKER, 1024);
      memory.put(key, bytes);
      final var frames =
          BackupSegment.open(
                  bytes.length,
                  (offset, length) -> memory.getRange(key, offset, (int) length).get())
              .metadata()
              .frameIndex()
              .size();
      final AtomicInteger count = new AtomicInteger();

      // when
      view()
          .streamIndexRange(
              LOG_ID,
              H0,
              1,
              500,
              entry -> assertThat(entry.index()).isEqualTo(count.incrementAndGet()));

      // then
      assertThat(frames).isGreaterThan(10);
      assertThat(count).hasValue(500);
    }
  }

  @Nested
  final class Pagination {

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldPreferRollupAmongSameLastIndexAcrossPages(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log, BROKER, "000000000000");
      put(memory, H0, log, BROKER, "000000000001");
      final var rollup = put(memory, H0, log, ROLLUP, "ffffffffffff");

      // when
      final var streamed = streamRange(view(store, pageSize), H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(rollup);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldFindReplacementBeyondNonCoveringSegments(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H0, log.subList(20, 30), BROKER, "000000000000");
      final var rollup = put(memory, H0, log, ROLLUP, "ffffffffffff");

      // when
      final var streamed = streamRange(view(store, pageSize), H0, 1, 30);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(rollup);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldStopReadingOnceTargetIsReached(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 50, 0);
      final List<String> keys = new ArrayList<>();
      for (int from = 0; from < 50; from += 10) {
        keys.add(put(memory, H0, log.subList(from, from + 10), BROKER));
      }
      final var view = view(store, pageSize);

      // when
      final var range = streamRange(view, H0, 1, 15);
      final var rangeOpened = store.openedRanges();
      store.reset();
      final List<BackupSegmentEntry> untilPosition = new ArrayList<>();
      view.streamUntilPosition(LOG_ID, H0, 1, 25, collectInto(untilPosition));

      // then
      assertThat(range).containsExactlyElementsOf(log.subList(0, 15));
      assertThat(rangeOpened).containsExactly(keys.get(0), keys.get(1));
      assertThat(untilPosition).containsExactlyElementsOf(log.subList(0, 25));
      assertThat(store.openedRanges()).containsExactly(keys.get(0), keys.get(1), keys.get(2));
      // with full pages, listing stops at the page holding the target's segment plus ties
      assertThat(store.listCalls()).isLessThanOrEqualTo(pageSize == 1_000 ? 1 : 4);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldReportFarTailGap(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 40, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 20), BROKER);
      final var next = put(memory, H0, log.subList(30, 40), BROKER);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(
              () ->
                  view(store, pageSize).streamIndexRange(LOG_ID, H0, 1, 40, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Missing entry 21 of history " + H0 + " on partition 1")
          .hasMessageContaining(next + " starts at index 31");
      assertThat(streamed).containsExactlyElementsOf(log.subList(0, 20));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldIgnoreFooterFailureOfLaterSegmentNotRead(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var corruptKey = new BackupSegmentKey(LOG_ID, H0, 20, "000000000000").key();
      final var corrupt = segment(LOG_ID, H0, log.subList(10, 20), BROKER, 1024);
      corrupt[corrupt.length - 60] ^= 0x01;
      memory.put(corruptKey, corrupt);
      final var view = view(store, pageSize);

      // when
      final var streamed = streamRange(view, H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log.subList(0, 10));
      assertThatThrownBy(() -> streamRange(view, H0, 1, 20))
          .isInstanceOfSatisfying(
              BackupLogException.class, e -> assertThat(e.isStoreFailure()).isFalse())
          .hasMessageContaining(corruptKey + " has a corrupt footer");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldListAgainWhenSegmentIsReplacedBeforeItsFooterIsRead(final int pageSize) {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var broker = put(memory, H0, log.subList(10, 20), BROKER, "000000000001");
      final AtomicReference<String> rollup = new AtomicReference<>();
      store.onFooterReadOf(
          broker,
          () -> {
            rollup.set(put(memory, H0, log.subList(10, 20), ROLLUP, "000000000000"));
            memory.delete(broker);
          });

      // when
      final var streamed = streamRange(view(store, pageSize), H0, 1, 20);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).endsWith(rollup.get());
    }

    @Test
    void shouldReportMissingTailWithoutLaterSegments() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 11))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Missing entry 11")
          .hasMessageContaining("no later segment exists");
    }
  }

  @Nested
  final class StoreFailures {

    @Test
    void shouldFetchFootersInBoundedParallelBatches() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 16, 0);
      for (final var entry : log) {
        put(memory, H0, List.of(entry), BROKER);
      }
      final var barrier = new CyclicBarrier(RetryingObjectReader.MAX_PARALLEL_FOOTER_FETCHES);
      final var inFlight = new AtomicInteger();
      final var maxInFlight = new AtomicInteger();
      store.onFooterRead(
          () -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
              barrier.await(10, TimeUnit.SECONDS);
            } catch (final Exception e) {
              throw new IllegalStateException(e);
            } finally {
              inFlight.decrementAndGet();
            }
          });

      // when
      final var streamed = streamRange(view(), H0, 1, 16);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(maxInFlight).hasValue(RetryingObjectReader.MAX_PARALLEL_FOOTER_FETCHES);
    }

    @Test
    void shouldRetryThrottledReads() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log, BROKER);
      final var failures = new AtomicInteger(2);
      store.onList(
          () -> {
            if (failures.getAndDecrement() > 0) {
              throw new IllegalStateException("Service: S3, Status Code: 503, SlowDown");
            }
          });
      final var footerFailures = new AtomicInteger(1);
      store.onFooterRead(
          () -> {
            if (footerFailures.getAndDecrement() > 0) {
              throw new UncheckedIOException(new IOException("connection reset"));
            }
          });

      // when
      final var streamed = streamRange(view(), H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(sleeps).hasSize(3);
    }

    @Test
    void shouldRetryUnavailableReportedWithoutStatusCodeOrIoCause() {
      // given - GCS reports a 503 as StorageException(503, "Unavailable") without an IOException
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log, BROKER);
      final var failures = new AtomicInteger(2);
      store.onList(
          () -> {
            if (failures.getAndDecrement() > 0) {
              throw new StorageException(503, "Unavailable");
            }
          });

      // when
      final var streamed = streamRange(view(), H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(sleeps).hasSize(2);
    }

    @Test
    void shouldCoverRangeWithoutReadingFootersOfObjectsEndingAfterIt() {
      // given - the footer read of the object after the range hangs, and footers are read on the
      // calling thread, so reading it ahead would block
      final var log = entries(1, 1, 20, 0);
      final var first = put(memory, H0, log.subList(0, 10), BROKER);
      final var later = put(memory, H0, log.subList(10, 20), BROKER);
      final var releaseLater = new CountDownLatch(1);
      store.onFooterReadOf(later, () -> awaitQuietly(releaseLater));

      try {
        // when
        final var covering =
            CompletableFuture.supplyAsync(
                () ->
                    new BackupLogView(store, 1_000, Runnable::run, sleeps::add)
                        .segmentsCovering(LOG_ID, H0, 1, 10));

        // then
        assertThat(covering)
            .succeedsWithin(Duration.ofSeconds(5))
            .satisfies(
                result -> assertThat(result).map(BackupLogViewTest::keys).hasValue(List.of(first)));
      } finally {
        releaseLater.countDown();
      }
    }

    @Test
    @Timeout(value = 30, threadMode = ThreadMode.SEPARATE_THREAD)
    void shouldReachTargetPositionWithoutReadingFootersAheadWithOnePermit() {
      // given - reading the footer of the object after the target would hang while it holds the
      // only store permit
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var later = put(memory, H0, log.subList(10, 20), BROKER);
      final var laterReads = new AtomicInteger();
      final var releaseLater = new CountDownLatch(1);
      store.onFooterReadOf(
          later,
          () -> {
            laterReads.incrementAndGet();
            awaitQuietly(releaseLater);
          });
      final var limited = new ConcurrencyLimitingObjectStore(store, new Semaphore(1));
      final List<BackupSegmentEntry> streamed = new CopyOnWriteArrayList<>();

      try {
        // when
        final var stream =
            CompletableFuture.runAsync(
                () ->
                    view(limited, 1_000)
                        .streamUntilPosition(LOG_ID, H0, 1, 10, collectInto(streamed)));

        // then
        assertThat(stream).succeedsWithin(Duration.ofSeconds(5));
        assertThat(laterReads).hasValue(0);
        assertThat(streamed).containsExactlyElementsOf(log.subList(0, 10));
      } finally {
        releaseLater.countDown();
      }
    }

    @Test
    @Timeout(value = 30, threadMode = ThreadMode.SEPARATE_THREAD)
    void shouldReachTargetPositionInAncestorWithoutReadingFootersAheadWithOnePermit() {
      // given - the target lies in the first object of the parent, whose stretch ends at the fork
      // index; reading the footer of the parent's later object would hang while it holds the only
      // store permit
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var later = put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H1, entries(21, 21, 10, 1), BROKER);
      final var laterReads = new AtomicInteger();
      final var releaseLater = new CountDownLatch(1);
      store.onFooterReadOf(
          later,
          () -> {
            laterReads.incrementAndGet();
            awaitQuietly(releaseLater);
          });
      final var limited = new ConcurrencyLimitingObjectStore(store, new Semaphore(1));
      final List<BackupSegmentEntry> streamed = new CopyOnWriteArrayList<>();

      try {
        // when
        final var stream =
            CompletableFuture.runAsync(
                () ->
                    view(limited, 1_000)
                        .streamUntilPosition(LOG_ID, H1, 1, 10, collectInto(streamed)));

        // then
        assertThat(stream).succeedsWithin(Duration.ofSeconds(5));
        assertThat(laterReads).hasValue(0);
        assertThat(streamed).containsExactlyElementsOf(log.subList(0, 10));
      } finally {
        releaseLater.countDown();
      }
    }

    @Test
    void shouldNotReadFootersAheadForAbandonedStream() {
      // given - the first footer is read on the calling thread, while reads ahead stay queued
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H0, log.subList(20, 30), BROKER);
      final var submitted = new AtomicInteger();
      final List<Runnable> queued = new ArrayList<>();
      final Executor firstDirectly =
          task -> {
            if (submitted.getAndIncrement() == 0) {
              task.run();
            } else {
              queued.add(task);
            }
          };
      final var view = new BackupLogView(store, 1_000, firstDirectly, sleeps::add);

      // when - the consumer fails on the first entry, abandoning the stream
      assertThatThrownBy(
              () ->
                  view.streamIndexRange(
                      LOG_ID,
                      H0,
                      1,
                      30,
                      entry -> {
                        throw new IllegalStateException("consumer failed");
                      }))
          .isInstanceOf(IllegalStateException.class);

      // then - the reads ahead never reach the store when the executor runs them late
      final var lateFooterReads = new AtomicInteger();
      store.onFooterRead(lateFooterReads::incrementAndGet);
      assertThat(queued).hasSize(2);
      queued.forEach(Runnable::run);
      assertThat(lateFooterReads).hasValue(0);
    }

    @Test
    void shouldRetrySocketReadTimeouts() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log, BROKER);
      final var failures = new AtomicInteger(1);
      store.onFooterRead(
          () -> {
            if (failures.getAndDecrement() > 0) {
              throw new UncheckedIOException(new SocketTimeoutException("Read timed out"));
            }
          });

      // when
      final var streamed = streamRange(view(), H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(sleeps).hasSize(1);
    }

    @Test
    void shouldReadSegmentAgainAfterMidStreamFailurePassingEachEntryOnce() {
      // given
      putRoot(memory, H0);
      final var log = largeLog(41);
      final var key = put(memory, H0, log, BROKER);
      store.failAfterBytes(key, 120 * 1024, 1);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();
      final AtomicInteger passedBeforeFailure = new AtomicInteger(-1);
      store.onFailure(() -> passedBeforeFailure.set(streamed.size()));

      // when
      view().streamIndexRange(LOG_ID, H0, 1, 41, collectInto(streamed));

      // then
      assertThat(passedBeforeFailure.get()).isPositive().isLessThan(41);
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(key, key);
      assertThat(sleeps).hasSize(1);
    }

    @Test
    void shouldGiveUpAfterRepeatedMidStreamFailures() {
      // given
      putRoot(memory, H0);
      final var key = put(memory, H0, largeLog(41), BROKER);
      store.failAfterBytes(key, 120 * 1024, Integer.MAX_VALUE);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 41))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(
              "after %d attempts".formatted(BackupLogView.MAX_ATTEMPTS_PER_OBJECT))
          .hasMessageContaining(key);
      assertThat(store.openedRanges()).hasSize(BackupLogView.MAX_ATTEMPTS_PER_OBJECT);
    }

    @Test
    void shouldPropagateConsumerFailureWithoutRetrying() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      final var failure = new UncheckedIOException(new IOException("consumer failed"));

      // when / then
      assertThatThrownBy(
              () ->
                  view()
                      .streamIndexRange(
                          LOG_ID,
                          H0,
                          1,
                          10,
                          entry -> {
                            throw failure;
                          }))
          .isSameAs(failure);
      assertThat(store.openedRanges()).hasSize(1);
      assertThat(sleeps).isEmpty();
    }

    @Test
    void shouldGiveUpAfterRepeatedThrottling() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      store.onList(
          () -> {
            throw new IllegalStateException("429 Too Many Requests");
          });

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOfSatisfying(
              BackupLogException.class, e -> assertThat(e.isStoreFailure()).isTrue())
          .hasMessageContaining("after 5 attempt(s)");
      assertThat(store.listCalls()).isEqualTo(RetryingObjectReader.MAX_ATTEMPTS);
    }

    @Test
    void shouldNotRetryInterruptedReads() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      store.onList(
          () -> {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException("interrupted"));
          });

      // when / then
      try {
        assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
            .isInstanceOf(BackupLogException.class)
            .hasMessageContaining("after 1 attempt(s)");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
      assertThat(store.listCalls()).isOne();
      assertThat(sleeps).isEmpty();
    }

    @Test
    void shouldNotRetryNonTransientFailures() {
      // given
      putRoot(memory, H0);
      store.onList(
          () -> {
            throw new IllegalArgumentException("access denied");
          });

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasRootCauseMessage("access denied");
      assertThat(sleeps).isEmpty();
    }
  }

  @Nested
  final class Integrity {

    @Test
    void shouldVerifyWholeSegmentAfterEarlyTarget() throws IOException {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 200, 0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 200, "000000000000").key();
      final var bytes = segment(LOG_ID, H0, log, BROKER, 1024);
      final long bodyLength = BackupSegmentFooter.decode(bytes).bodyLength();
      bytes[(int) bodyLength - 10] ^= 0x5A;
      memory.put(key, bytes);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamUntilPosition(LOG_ID, H0, 1, 2, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key);
      assertThat(streamed).containsExactlyElementsOf(log.subList(0, 2));
    }

    @Test
    void shouldRejectChangedMetadataWithIntactFooter() throws IOException {
      // given
      putRoot(memory, H0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key();
      final var bytes = segment(LOG_ID, H0, entries(1, 1, 10, 0), BROKER, 1024);
      final long bodyLength = BackupSegmentFooter.decode(bytes).bodyLength();
      bytes[(int) bodyLength + 2] ^= 0x01;
      memory.put(key, bytes);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key)
          .rootCause()
          .hasMessageContaining("Metadata CRC32C mismatch");
      assertThat(store.openedRanges()).isEmpty();
    }

    @Test
    void shouldReadSegmentWhoseFrameIndexExceedsOneMebibyte() throws IOException {
      // given - one frame per entry, as written with the smallest frame size, so the frame index of
      // 70,000 entries alone takes more than 1 MiB
      putRoot(memory, H0);
      final int count = 70_000;
      final var log =
          LongStream.rangeClosed(1, count).mapToObj(i -> entry(i, -1, 0, 0, 0)).toList();
      final var key = new BackupSegmentKey(LOG_ID, H0, count, "000000000000").key();
      final var bytes = segment(LOG_ID, H0, log, BROKER, 1);
      memory.put(key, bytes);
      final long metadataLength =
          bytes.length
              - BackupSegmentFooter.decode(bytes).bodyLength()
              - BackupSegmentFooter.LENGTH;
      final AtomicInteger streamed = new AtomicInteger();

      // when
      view().streamIndexRange(LOG_ID, H0, 1, count, entry -> streamed.incrementAndGet());

      // then
      assertThat(metadataLength).isGreaterThan(1024 * 1024);
      assertThat(streamed).hasValue(count);
    }

    @Test
    void shouldRejectOversizedMetadataBeforeFetchingIt() {
      // given
      putRoot(memory, H0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 40, "000000000000").key();
      final var log =
          LongStream.rangeClosed(1, 40).mapToObj(i -> entry(i, i, 1, 0, 64 * 1024)).toList();
      final var bytes =
          TestBackupLog.withFooterBodyLength(segment(LOG_ID, H0, log, BROKER, 1024 * 1024), 1);
      assertThat((long) bytes.length).isGreaterThan(RetryingObjectReader.maxMetadataBytes(1) + 80);
      memory.put(key, bytes);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 40))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key)
          .hasMessageContaining("bytes of metadata");
      assertThat((long) store.largestRange())
          .isLessThanOrEqualTo(RetryingObjectReader.maxMetadataBytes(1));
    }

    @Test
    void shouldRejectSegmentOfAnotherPartitionUnderExpectedKey() {
      // given
      putRoot(memory, H0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key();
      final var otherPartition = new LogId("cluster", "tenant", 2);
      memory.put(key, segment(otherPartition, H0, entries(1, 1, 10, 0), BROKER, 1024));

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("belongs to " + otherPartition);
      assertThat(store.openedRanges()).isEmpty();
    }

    @Test
    void shouldRejectFooterDisagreeingWithBody() throws IOException {
      // given
      putRoot(memory, H0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key();
      final var bytes = segment(LOG_ID, H0, entries(1, 1, 10, 0), BROKER, 1024);
      final var footer = BackupSegmentFooter.decode(bytes);
      memory.put(
          key,
          TestBackupLog.withFooterTimestamp(
              bytes, footer.latestRecordTimestamp().orElseThrow() + 1));

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key)
          .rootCause()
          .hasMessageContaining("as its footer declares");
    }

    @Test
    void shouldRejectAsqnOtherThanFirstRecordPosition() {
      // given
      putRoot(memory, H0);
      final var valid = entry(1, 1, 2, 0, 8);
      final var data = new byte[valid.data().capacity()];
      valid.data().getBytes(0, data);
      put(memory, H0, List.of(BackupSegmentEntry.create(1, 2, data)), BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 1))
          .isInstanceOf(BackupLogException.class)
          .rootCause()
          .hasMessageContaining("Expected ASQN 1");
    }

    @Test
    void shouldRejectPositionsDecreasingAcrossSegments() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 5, 0), BROKER);
      put(memory, H0, entries(6, 3, 5, 0), BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 6 starts at position 3 after position 5");
    }

    @Test
    void shouldRejectPositionGapAcrossSegments() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 5, 0), BROKER);
      put(memory, H0, List.of(entry(6, -1, 0, 0, 8)), BROKER);
      put(memory, H0, entries(7, 7, 5, 0), BROKER);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 11))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("consecutive record positions")
          .hasMessageContaining("entry 7 starts at position 7 after position 5");
    }
  }

  @Nested
  final class RollupFallback {

    private static final int VALUE_LENGTH = 8 * 1024;

    /** 41 entries; broker segments hold the first 40, so the wider rollup is not preferred. */
    private List<BackupSegmentEntry> largeEntries(final long seed) {
      return LongStream.rangeClosed(1, 41)
          .mapToObj(index -> entry(index, index, 1, seed, VALUE_LENGTH))
          .toList();
    }

    @Test
    @Timeout(value = 30, threadMode = ThreadMode.SEPARATE_THREAD)
    void shouldFallBackToRollupWhenBrokerSegmentIsGoneWithOnePermit() {
      // given
      putRoot(memory, H0);
      final var log = largeEntries(0);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      final var rollup = put(memory, H0, log, ROLLUP, "000000000001");
      store.deleteOnOpen(broker);
      final var limited = new ConcurrencyLimitingObjectStore(store, new Semaphore(1));
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when
      view(limited, 1_000).streamIndexRange(LOG_ID, H0, 1, 41, collectInto(streamed));

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(broker, rollup);
    }

    @Test
    @Timeout(value = 30, threadMode = ThreadMode.SEPARATE_THREAD)
    void shouldContinueFromRollupMatchingEntriesPassedBeforeMidStreamDeletion() {
      // given
      putRoot(memory, H0);
      final var log = largeEntries(0);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      put(memory, H0, log, ROLLUP, "000000000001");
      store.deleteAfterBytes(broker, 120 * 1024);
      final var limited = new ConcurrencyLimitingObjectStore(store, new Semaphore(1));
      final List<BackupSegmentEntry> streamed = new ArrayList<>();
      final AtomicInteger passedBeforeDeletion = new AtomicInteger(-1);
      store.onDeletion(() -> passedBeforeDeletion.set(streamed.size()));

      // when
      view(limited, 1_000).streamIndexRange(LOG_ID, H0, 1, 41, collectInto(streamed));

      // then
      assertThat(passedBeforeDeletion.get()).isPositive().isLessThan(40);
      assertThat(streamed).containsExactlyElementsOf(log);
    }

    @Test
    void shouldContinueFromRollupCoveringEveryEntryPassedBeforeDeletion() {
      // given
      putRoot(memory, H0);
      final var log = largeLog(50);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      store.deleteAfterBytes(broker, 120 * 1024);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();
      final AtomicInteger passedBeforeDeletion = new AtomicInteger(-1);
      final AtomicReference<String> rollup = new AtomicReference<>();
      store.onDeletion(
          () -> {
            passedBeforeDeletion.set(streamed.size());
            put(memory, H0, log.subList(0, 10), ROLLUP, "000000000001");
            rollup.set(put(memory, H0, log, ROLLUP, "000000000002"));
          });

      // when
      view().streamIndexRange(LOG_ID, H0, 1, 50, collectInto(streamed));

      // then
      assertThat(passedBeforeDeletion.get()).isGreaterThan(10).isLessThan(40);
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(broker, rollup.get());
    }

    @Test
    void shouldRejectRollupDisagreeingWithEntriesPassedBeforeDeletion() {
      // given
      putRoot(memory, H0);
      final var log = largeEntries(0);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      put(memory, H0, largeEntries(1), ROLLUP, "000000000001");
      store.deleteAfterBytes(broker, 120 * 1024);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when / then
      assertThatThrownBy(() -> view().streamIndexRange(LOG_ID, H0, 1, 41, collectInto(streamed)))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("holds different entries [1, ");
      assertThat(streamed).isNotEmpty().allSatisfy(entry -> assertThat(log).contains(entry));
    }

    @Test
    void shouldFallBackToValidRollupListedAfterInvalidOnes() {
      // given - objects sorting before the valid rollup hold the same entries: one with a corrupt
      // footer, and one written for another partition
      putRoot(memory, H0);
      final var log = largeEntries(0);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 41, "000000000001").key(),
          new byte[BackupSegmentFooter.LENGTH * 2]);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 41, "000000000002").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log, ROLLUP, 1024 * 1024));
      final var rollup = put(memory, H0, log, ROLLUP, "000000000003");
      store.deleteOnOpen(broker);
      final List<BackupSegmentEntry> streamed = new ArrayList<>();

      // when
      view().streamIndexRange(LOG_ID, H0, 1, 41, collectInto(streamed));

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.openedRanges()).containsExactly(broker, rollup);
    }

    @Test
    void shouldFailWhenNoRollupReplacesDeletedSegment() {
      // given
      putRoot(memory, H0);
      final var log = largeEntries(0);
      final var broker = put(memory, H0, log.subList(0, 40), BROKER, "000000000000");
      put(memory, H0, log.subList(0, 40), BROKER, "000000000001");
      store.deleteOnOpen(broker);

      // when / then
      assertThatThrownBy(() -> streamRange(view(), H0, 1, 41))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(broker + " was deleted while it was read, and no rollup covers");
    }
  }

  @Nested
  final class StreamStartTowardPosition {

    @Test
    void shouldStartAtNewestSegmentStartingAtOrBeforePosition() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 70, 0);
      put(memory, H0, log.subList(0, 20), BROKER);
      put(memory, H0, log.subList(20, 40), BROKER);
      put(memory, H0, log.subList(40, 70), BROKER);

      // when / then
      assertThat(view().streamStartTowardPosition(LOG_ID, H0, 25, 50)).isEqualTo(21L);
      assertThat(view().streamStartTowardPosition(LOG_ID, H0, 45, 50)).isEqualTo(41L);
      assertThat(view().streamStartTowardPosition(LOG_ID, H0, 5, 50)).isEqualTo(1L);
    }

    @Test
    void shouldFollowLineageIntoParentHistory() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      final var parent = entries(1, 1, 30, 0);
      put(memory, H0, parent.subList(0, 10), BROKER);
      put(memory, H0, parent.subList(10, 30), BROKER);
      put(memory, H1, entries(21, 21, 20, 1), BROKER);

      // when
      final var start = view().streamStartTowardPosition(LOG_ID, H1, 15, 35);

      // then
      assertThat(start).isEqualTo(11L);
    }

    @Test
    void shouldFailWhenEntryBetweenPositionAndMaxIndexIsMissing() {
      // given - the segment holding entries 21 to 40 is gone
      putRoot(memory, H0);
      final var log = entries(1, 1, 70, 0);
      put(memory, H0, log.subList(0, 20), BROKER);
      put(memory, H0, log.subList(40, 70), BROKER);

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 25, 50))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(
              "to hold every entry from position 25 through index 50, but entry 40 is missing");
    }

    @Test
    void shouldStartForkedHistoryWithinItsOwnStretch() {
      // given - H1, forked at index 20, uploaded one segment holding entries 11 to 40
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      put(memory, H1, entries(11, 11, 30, 1), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 25, 35);

      // then
      assertThat(start).isEqualTo(21);
    }

    @Test
    void shouldWalkIntoParentForPositionBeforeForkHeldByChildSegment() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      put(memory, H0, entries(1, 1, 30, 0), BROKER);
      put(memory, H1, entries(11, 11, 30, 1), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 15, 35);

      // then
      assertThat(start).isEqualTo(1);
    }

    @Test
    void shouldNotReadObjectsEndingAfterTheObjectHoldingMaxIndex() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 70, 0);
      put(memory, H0, log.subList(0, 20), BROKER);
      put(memory, H0, log.subList(20, 40), BROKER);
      put(memory, H0, log.subList(40, 70), BROKER);
      final var laterReads = corruptObjectsEndingAt(80, 90, 100);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 50);

      // then
      assertThat(start).isEqualTo(21);
      assertThat(laterReads).isEmpty();
    }

    @Test
    void shouldReportMissingEntryDespiteInvalidObjectsEndingLater() {
      // given - uploads started at index 41, and objects ending later are corrupt
      putRoot(memory, H0);
      put(memory, H0, entries(41, 41, 30, 0), BROKER);
      put(memory, H0, entries(71, 71, 10, 0), BROKER);
      corruptObjectsEndingAt(90, 100);

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 25, 50))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 40 is missing");
    }

    @Test
    void shouldReachBackThroughRollupHoldingObjectsFoundOnLaterSteps() {
      // given - rollups [61, 70] and [1, 70] replaced every broker object but [51, 60]
      putRoot(memory, H0);
      final var log = entries(1, 1, 70, 0);
      put(memory, H0, log.subList(60, 70), ROLLUP, "000000000000");
      put(memory, H0, log, ROLLUP, "000000000001");
      put(memory, H0, log.subList(50, 60), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 70);

      // then
      assertThat(start).isEqualTo(1);
    }

    @Test
    void shouldFindRollupListedAfterSurvivingObjectEndingAfterMaxIndex() {
      // given - rollup [1, 70] replaced every broker object but [51, 60]
      putRoot(memory, H0);
      final var log = entries(1, 1, 80, 0);
      put(memory, H0, log.subList(50, 60), BROKER);
      put(memory, H0, log.subList(0, 70), ROLLUP);
      put(memory, H0, log.subList(70, 80), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 50);

      // then
      assertThat(start).isEqualTo(1);
    }

    @Test
    void shouldFindRollupEndingAfterObjectFoundForMaxIndex() {
      // given - rollup [1, 70] replaced every broker object but [51, 60]
      putRoot(memory, H0);
      final var log = entries(1, 1, 80, 0);
      put(memory, H0, log.subList(50, 60), BROKER);
      put(memory, H0, log.subList(0, 70), ROLLUP);
      put(memory, H0, log.subList(70, 80), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 55);

      // then
      assertThat(start).isEqualTo(1);
    }

    @Test
    void shouldFindRollupEndingAfterLaterObjectsThanTheOneHoldingMaxIndex() {
      // given - rollup [1, 90] replaced every broker object but [51, 60] and [61, 80]
      putRoot(memory, H0);
      final var log = entries(1, 1, 90, 0);
      put(memory, H0, log.subList(50, 60), BROKER);
      put(memory, H0, log.subList(60, 80), BROKER);
      put(memory, H0, log, ROLLUP);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 55);

      // then
      assertThat(start).isEqualTo(1);
    }

    @Test
    void shouldWalkBackManyObjectsInLogarithmicallyManyListings() {
      // given - 256 objects of one entry each, each entry holding the record at its index
      putRoot(memory, H0);
      final var log = entries(1, 1, 256, 0);
      for (int index = 0; index < log.size(); index++) {
        put(memory, H0, log.subList(index, index + 1), BROKER);
      }

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 1, 256);

      // then - windows [256, 256], [255, 255], [253, 254], ..., [1, 128] are listed once each
      assertThat(start).isEqualTo(1);
      assertThat(store.listCalls()).isLessThanOrEqualTo(10);
    }

    @Test
    void shouldStartAtRecordlessObjectFollowedByRecordsFromPosition() {
      // given - after a snapshot at index 29, uploads started with a configuration entry
      putRoot(memory, H0);
      put(memory, H0, List.of(entry(30, -1, 0, 0, 8)), BROKER);
      put(memory, H0, entries(31, 36, 10, 0), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 36, 30);

      // then
      assertThat(start).isEqualTo(30);
    }

    @Test
    void shouldWalkBackFromRecordlessObjectFollowedByRecordsAfterPosition() {
      // given
      putRoot(memory, H0);
      put(memory, H0, List.of(entry(30, -1, 0, 0, 8)), BROKER);
      put(memory, H0, entries(31, 36, 10, 0), BROKER);

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 35, 30))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 29 is missing");
    }

    @Test
    void shouldWalkBackFromRecordlessObjectWhenNextRecordsMayPrecedeIt() {
      // given - a rollup holds the record-less entry 30 and records before and after it
      putRoot(memory, H0);
      final List<BackupSegmentEntry> log = new ArrayList<>(entries(25, 20, 5, 0));
      log.add(entry(30, -1, 0, 0, 8));
      log.addAll(entries(31, 25, 10, 0));
      put(memory, H0, log, ROLLUP);
      put(memory, H0, List.of(log.get(5)), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 22, 30);

      // then
      assertThat(start).isEqualTo(25);
    }

    @Test
    void shouldStartAtRecordlessObjectFollowedByForkFromPosition() {
      // given - H1 forked at index 30 and position 35 after record-less entries 29 and 30 of H0
      putRoot(memory, H0);
      putFork(memory, H1, H0, 30, 35);
      put(memory, H0, List.of(entry(29, -1, 0, 0, 8), entry(30, -1, 0, 0, 8)), BROKER);
      put(memory, H0, entries(31, 100, 10, 0), BROKER);
      put(memory, H1, entries(31, 36, 10, 1), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 36, 29);

      // then
      assertThat(start).isEqualTo(29);
    }

    @Test
    void shouldFailNamingInvalidObjectNoValidOneReplacesInWalkedWindow() {
      // given - only an object of another log holds entries 21 to 30, so a later window stops
      putRoot(memory, H0);
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        if (from == 20) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 30, "000000000000").key(),
              segment(new LogId("cluster", "tenant", 2), H0, log.subList(20, 30), BROKER, 1024));
        } else {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 15, 80))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 30 is missing; ignored an invalid segment");
    }

    @Test
    void shouldWalkBackThroughInvalidObjectReplacedByRollup() {
      // given - an object of another log holds entries 21 to 30, and a rollup holds them too
      putRoot(memory, H0);
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        if (from == 20) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 30, "000000000000").key(),
              segment(new LogId("cluster", "tenant", 2), H0, log.subList(20, 30), BROKER, 1024));
        } else {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }
      put(memory, H0, log.subList(10, 40), ROLLUP);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 15, 80);

      // then
      assertThat(start).isEqualTo(11);
    }

    @Test
    void shouldStartForkAtObjectWhoseRecordsAllPrecedeTheFork() {
      // given - H1 forked at index and position 20; its first object holds the records 11 to 20
      // and configuration entries 21 to 25, and the objects of H0 were deleted
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      final List<BackupSegmentEntry> first = new ArrayList<>(entries(11, 11, 10, 0));
      for (long index = 21; index <= 25; index++) {
        first.add(entry(index, -1, 0, 1, 8));
      }
      put(memory, H1, first, BROKER);
      put(memory, H1, entries(26, 21, 5, 1), BROKER);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 21, 21);

      // then
      assertThat(start).isEqualTo(21);
    }

    @Test
    void shouldStartForkAtRecordlessObjectFollowedByObjectHoldingTheFork() {
      // given - H1 forked at index and position 20; after its configuration entries 21 to 25, a
      // rollup holding entries 11 to 30 holds its first records, and the objects of H0 were deleted
      putRoot(memory, H0);
      putFork(memory, H1, H0, 20);
      final List<BackupSegmentEntry> log = new ArrayList<>(entries(11, 11, 10, 0));
      for (long index = 21; index <= 25; index++) {
        log.add(entry(index, -1, 0, 1, 8));
      }
      log.addAll(entries(26, 21, 5, 1));
      put(memory, H1, log.subList(10, 15), BROKER);
      put(memory, H1, log, ROLLUP);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 21, 21);

      // then
      assertThat(start).isEqualTo(21);
    }

    /** Stores objects with corrupt footers and returns the keys whose footer is read later. */
    private List<String> corruptObjectsEndingAt(final long... lastIndices) {
      final List<String> read = new CopyOnWriteArrayList<>();
      for (final long lastIndex : lastIndices) {
        final var key = new BackupSegmentKey(LOG_ID, H0, lastIndex, "000000000000").key();
        memory.put(key, new byte[100]);
        store.onFooterReadOf(key, () -> read.add(key));
      }
      return read;
    }

    @Test
    void shouldStartAtLogStartWhenItStartsAfterPosition() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 41, 30, 0), BROKER);

      // when
      final var start = view().streamStartTowardPosition(LOG_ID, H0, 25, 20);

      // then
      assertThat(start).isEqualTo(1L);
    }

    @Test
    void shouldFailWhenLogDoesNotHoldMaxIndex() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(41, 41, 30, 0), BROKER);

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 25, 30))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to hold index 30, but it is missing");
    }
  }

  @Nested
  final class LatestCoveredPosition {

    @Test
    void shouldReturnTheSegmentHoldingTheLatestRecord() {
      // given - an entry without records follows the latest record
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var latestKey = put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H0, List.of(entry(21, -1, 0, 0, 8)), BROKER);

      // when
      final var latest = view().latestSegmentWithRecords(LOG_ID, H0, 0);

      // then
      assertThat(latest)
          .hasValueSatisfying(
              segment -> {
                assertThat(segment.key()).isEqualTo(latestKey);
                assertThat(segment.footer().indices().last()).isEqualTo(20);
                assertThat(segment.footer().positions().orElseThrow().last()).isEqualTo(20);
              });
    }

    @Test
    void shouldStartListingAtIndexHint() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H0, log.subList(20, 30), BROKER);

      // when
      final var latest = view().latestCoveredPosition(LOG_ID, H0, 25);

      // then
      assertThat(latest).hasValue(30);
      assertThat(store.listCursors())
          .containsExactly(new BackupSegmentKey(LOG_ID, H0, 24, "ffffffffffff").key());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldSkipRecordlessTailSpanningPages(final int pageSize) {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      for (long index = 11; index <= 15; index++) {
        put(memory, H0, List.of(entry(index, -1, 0, 0, 8)), BROKER);
      }

      // when
      final var latest = view(store, pageSize).latestCoveredPosition(LOG_ID, H0, 12);

      // then
      assertThat(latest).hasValue(10);
    }

    @Test
    void shouldNotMissSegmentWhenEarlierSegmentIsInsertedWhileListing() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 20), BROKER);
      put(memory, H0, List.of(entry(21, -1, 0, 0, 8)), BROKER);
      put(memory, H0, List.of(entry(22, -1, 0, 0, 8)), BROKER);
      final var lists = new AtomicInteger();
      store.onList(
          () -> {
            if (lists.incrementAndGet() == 2) {
              put(memory, H0, log.subList(0, 5), BROKER);
            }
          });

      // when
      final var latest = view(store, 2).latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(20);
    }

    @Test
    void shouldListHistoryOnceProbingOneFooterPerPage() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 40, 0);
      for (int from = 0; from < 40; from += 2) {
        put(memory, H0, log.subList(from, from + 2), BROKER);
      }
      final var footerReads = new AtomicInteger();
      store.onFooterRead(footerReads::incrementAndGet);

      // when
      final var latest = view(store, 2).latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(40);
      assertThat(store.listCalls()).isEqualTo(11);
      assertThat(footerReads).hasValue(10);
    }

    @Test
    void shouldIgnoreCorruptFooterOnEarlierPageWhenLaterSegmentHoldsRecords() {
      // given
      putRoot(memory, H0);
      memory.put(new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key(), new byte[100]);
      put(memory, H0, entries(11, 11, 10, 0), BROKER);

      // when
      final var latest = view(store, 1).latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(20);
    }

    @Test
    void shouldFailOnCorruptFooterOnEarlierPageWhenNoLaterSegmentHoldsRecords() {
      // given
      putRoot(memory, H0);
      final var corrupt = new BackupSegmentKey(LOG_ID, H0, 10, "000000000000").key();
      memory.put(corrupt, new byte[100]);
      put(memory, H0, List.of(entry(11, -1, 0, 0, 8)), BROKER);

      // when / then
      assertThatThrownBy(() -> view(store, 1).latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(corrupt + " has a corrupt footer");
    }

    @Test
    void shouldListAgainWhenLatestSegmentIsReplacedByRollupBeforeItsFooterIsRead() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER, "000000000000");
      final var broker = put(memory, H0, log.subList(10, 30), BROKER, "000000000000");
      store.onFooterReadOf(
          broker,
          () -> {
            put(memory, H0, log, ROLLUP, "000000000001");
            memory.delete(broker);
          });

      // when
      final var latest = view().latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(30);
      assertThat(store.listCalls()).isEqualTo(2);
    }

    @Test
    void shouldFailWhenLatestSegmentKeepsVanishingBeforeItsFooterIsRead() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER, "000000000000");
      final var lists = new AtomicInteger();
      final List<String> vanishing = new CopyOnWriteArrayList<>();
      store.onList(
          () -> {
            final var key =
                put(
                    memory,
                    H0,
                    log.subList(10, 30),
                    BROKER,
                    "%012d".formatted(lists.incrementAndGet()));
            vanishing.add(key);
            store.onFooterReadOf(key, () -> memory.delete(key));
          });

      // when / then
      assertThatThrownBy(() -> view().latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(
              "after %d attempts".formatted(BackupLogView.MAX_ATTEMPTS_PER_OBJECT))
          .hasMessageContaining(vanishing.getLast() + " was deleted");
      assertThat(vanishing).hasSize(BackupLogView.MAX_ATTEMPTS_PER_OBJECT);
    }

    @Test
    void shouldFallBackToFullListingWhenHintOvershoots() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 30, 0), BROKER);

      // when
      final var latest = view().latestCoveredPosition(LOG_ID, H0, 100);

      // then
      assertThat(latest).hasValue(30);
    }

    @Test
    void shouldReturnEmptyWithoutSegments() {
      // when
      final var latest = view().latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).isEmpty();
    }

    @Test
    void shouldRejectTailSegmentOfAnotherPartition() {
      // given
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      final var key = new BackupSegmentKey(LOG_ID, H0, 20, "000000000000").key();
      memory.put(
          key,
          segment(new LogId("cluster", "tenant", 2), H0, entries(11, 11, 10, 0), BROKER, 1024));

      // when / then
      assertThatThrownBy(() -> view().latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(key)
          .hasMessageContaining("belongs to");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldReadLatestPositionFromValidSiblingOfInvalidNewerSegments(final int pageSize)
        throws IOException {
      // given - lexically later objects ending at the same index as a valid rollup: one with
      // corrupt metadata whose intact footer claims later positions, and one with a corrupt footer
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(memory, H0, log.subList(0, 10), BROKER, "000000000000");
      put(memory, H0, log, ROLLUP, "000000000000");
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 20, "000000000001").key(),
          SegmentsCovering.withCorruptMetadata(
              segment(LOG_ID, H0, entries(11, 21, 10, 0), BROKER, 1024)));
      memory.put(new BackupSegmentKey(LOG_ID, H0, 20, "000000000002").key(), new byte[100]);

      // when
      final var latest = view(store, pageSize).latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(20);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldFailOnInvalidNewestSegmentsWithoutValidSegmentReachingTheirIndex(final int pageSize)
        throws IOException {
      // given - no valid object ends at index 20: one has corrupt metadata, one a corrupt footer
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER, "000000000000");
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 20, "000000000001").key(),
          SegmentsCovering.withCorruptMetadata(
              segment(LOG_ID, H0, entries(11, 11, 10, 0), BROKER, 1024)));
      final var corrupt = new BackupSegmentKey(LOG_ID, H0, 20, "000000000002").key();
      memory.put(corrupt, new byte[100]);

      // when / then
      assertThatThrownBy(() -> view(store, pageSize).latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(corrupt + " has a corrupt footer");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldReadLatestPositionBeforeRecordlessSiblingOfInvalidSegment(final int pageSize) {
      // given - a valid object without records holds every entry the corrupt one may hold
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 10, 0), BROKER, "000000000000");
      put(memory, H0, recordless(11, 20), BROKER, "000000000000");
      memory.put(new BackupSegmentKey(LOG_ID, H0, 20, "000000000001").key(), new byte[100]);

      // when
      final var latest = view(store, pageSize).latestCoveredPosition(LOG_ID, H0, 0);

      // then
      assertThat(latest).hasValue(10);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldFailOnInvalidSegmentWhenGapPrecedesItsRecordlessSibling(final int pageSize) {
      // given - index 10, which the corrupt object may hold with records, was never uploaded
      putRoot(memory, H0);
      put(memory, H0, entries(1, 1, 9, 0), BROKER, "000000000000");
      put(memory, H0, recordless(11, 20), BROKER, "000000000000");
      final var corrupt = new BackupSegmentKey(LOG_ID, H0, 20, "000000000001").key();
      memory.put(corrupt, new byte[100]);

      // when / then
      assertThatThrownBy(() -> view(store, pageSize).latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining(corrupt + " has a corrupt footer");
    }

    private static List<BackupSegmentEntry> recordless(final long fromIndex, final long toIndex) {
      return LongStream.rangeClosed(fromIndex, toIndex)
          .mapToObj(index -> entry(index, -1, 0, 0, 8))
          .toList();
    }
  }

  @Nested
  final class SegmentsCovering {

    @Test
    void shouldReturnObjectsHoldingEachIndexInOrderListingFromTheFirstIndex() {
      // given
      final var log = entries(1, 1, 40, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      final var second = put(memory, H0, log.subList(10, 25), BROKER);
      final var third = put(memory, H0, log.subList(25, 40), BROKER);

      // when
      final var covering = view().segmentsCovering(LOG_ID, H0, 15, 30);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).hasValue(List.of(second, third));
      assertThat(store.listCursors())
          .containsExactly(new BackupSegmentKey(LOG_ID, H0, 14, "ffffffffffff").key());
    }

    @Test
    void shouldCoverRangeThroughLaterEndingRollupThatStartsEarlier() {
      // given - the object ending first after the range start begins inside the range, but a
      // rollup ending later holds all of it
      final var log = entries(1, 1, 150, 0);
      put(memory, H0, log.subList(50, 100), BROKER);
      final var rollup = put(memory, H0, log, ROLLUP);

      // when
      final var covering = view().segmentsCovering(LOG_ID, H0, 41, 90);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).hasValue(List.of(rollup));
    }

    @Test
    void shouldReturnEmptyWhenAnIndexIsHeldByNoObject() {
      // given - entries 51 to 55 were never uploaded
      final var log = entries(1, 1, 120, 0);
      put(memory, H0, log.subList(0, 50), BROKER);
      final var afterGap = put(memory, H0, log.subList(55, 120), BROKER);

      // when / then
      assertThat(view().segmentsCovering(LOG_ID, H0, 40, 110)).isEmpty();
      assertThat(view().segmentsCovering(LOG_ID, H0, 56, 110))
          .map(BackupLogViewTest::keys)
          .hasValue(List.of(afterGap));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldSkipInvalidObjectsAndCoverRangeFromValidOne(final int pageSize) {
      // given - objects under keys ending at the same index sort around a valid one: one with a
      // corrupt footer, one too short for a footer, one written for another history, and one
      // ending at another index than its key
      final var log = entries(41, 41, 80, 0);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000000").key(),
          new byte[BackupSegmentFooter.LENGTH * 2]);
      memory.put(new BackupSegmentKey(LOG_ID, H0, 120, "000000000001").key(), new byte[10]);
      final var valid = put(memory, H0, log, BROKER, "000000000002");
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000003").key(),
          segment(LOG_ID, H1, log, BROKER, 1024));
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000004").key(),
          segment(LOG_ID, H0, entries(41, 41, 90, 0), BROKER, 1024));

      // when
      final var covering = view(store, pageSize).segmentsCovering(LOG_ID, H0, 41, 110);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).hasValue(List.of(valid));
    }

    @Test
    void shouldNotCoverRangeHeldOnlyByObjectsNotMatchingTheirKey() {
      // given
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000000").key(),
          segment(LOG_ID, H1, entries(41, 41, 80, 0), BROKER, 1024));
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000001").key(),
          segment(LOG_ID, H0, entries(41, 41, 90, 0), BROKER, 1024));

      // when / then
      assertThat(view().segmentsCovering(LOG_ID, H0, 41, 110)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 1_000})
    void shouldSkipObjectsOfAnotherLogOrWithCorruptMetadataForValidOne(final int pageSize)
        throws IOException {
      // given - objects with valid footers sort before a valid one: one written for another
      // partition, and one whose metadata block is corrupt
      final var log = entries(41, 41, 80, 0);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000000").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log, BROKER, 1024));
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000001").key(),
          withCorruptMetadata(segment(LOG_ID, H0, log, BROKER, 1024)));
      final var valid = put(memory, H0, log, BROKER, "000000000002");

      // when
      final var covering = view(store, pageSize).segmentsCovering(LOG_ID, H0, 41, 110);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).hasValue(List.of(valid));
    }

    @Test
    void shouldNotCoverRangeHeldOnlyByObjectsOfAnotherLogOrWithCorruptMetadata()
        throws IOException {
      // given
      final var log = entries(41, 41, 80, 0);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000000").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log, BROKER, 1024));
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 120, "000000000001").key(),
          withCorruptMetadata(segment(LOG_ID, H0, log, BROKER, 1024)));

      // when / then
      assertThat(view().segmentsCovering(LOG_ID, H0, 41, 110)).isEmpty();
    }

    /** Flips a byte of the metadata block, which only its CRC in the footer detects. */
    private static byte[] withCorruptMetadata(final byte[] segment) throws IOException {
      final var bytes = segment.clone();
      final long bodyLength = BackupSegmentFooter.decode(bytes).bodyLength();
      bytes[(int) bodyLength + 1] ^= 0x7f;
      return bytes;
    }

    @Test
    void shouldListAgainWhenObjectVanishesBeforeItsMetadataIsRead() {
      // given - a rollup replaces the broker object after its footer was read, but before it is
      // opened
      final var log = entries(1, 1, 10, 0);
      final var broker = put(memory, H0, log, BROKER, "000000000001");
      final var brokerReads = new AtomicInteger();
      final AtomicReference<String> rollup = new AtomicReference<>();
      final var replacingStore =
          new ForwardingObjectStore(store) {
            @Override
            public Optional<byte[]> getRange(
                final String key, final long offset, final int length) {
              if (key.equals(broker) && brokerReads.incrementAndGet() == 2) {
                rollup.set(TestBackupLog.put(memory, H0, log, ROLLUP, "000000000000"));
                memory.delete(broker);
              }
              return super.getRange(key, offset, length);
            }
          };

      // when
      final var covering = view(replacingStore, 1_000).segmentsCovering(LOG_ID, H0, 1, 10);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).hasValue(List.of(rollup.get()));
    }

    @Test
    void shouldFailRatherThanSkipObjectWhoseMetadataTheStoreKeepsFailingToRead() {
      // given - footers are read, but reading anything else keeps failing
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      final var failingStore =
          new ForwardingObjectStore(store) {
            @Override
            public Optional<byte[]> getRange(
                final String key, final long offset, final int length) {
              if (length != BackupSegmentFooter.LENGTH) {
                throw new UncheckedIOException(new IOException("connection reset"));
              }
              return super.getRange(key, offset, length);
            }
          };

      // when / then
      assertThatThrownBy(() -> view(failingStore, 1_000).segmentsCovering(LOG_ID, H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("after %d attempt(s)".formatted(RetryingObjectReader.MAX_ATTEMPTS));
    }

    @Test
    void shouldFailRatherThanSkipObjectWhoseFooterTheStoreKeepsFailingToRead() {
      // given
      put(memory, H0, entries(1, 1, 10, 0), BROKER);
      store.onFooterRead(
          () -> {
            throw new UncheckedIOException(new IOException("connection reset"));
          });

      // when / then
      assertThatThrownBy(() -> view().segmentsCovering(LOG_ID, H0, 1, 10))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("after %d attempt(s)".formatted(RetryingObjectReader.MAX_ATTEMPTS));
    }
  }

  @Nested
  final class SegmentsCoveringBackTo {

    @Test
    void shouldCoverBackToObjectHoldingPositionInLogarithmicallyManyListings() {
      // given - eight objects of ten entries, each entry holding the record at its index
      final var log = entries(1, 1, 80, 0);
      final List<String> keys = new ArrayList<>();
      for (int from = 0; from < 80; from += 10) {
        keys.add(put(memory, H0, log.subList(from, from + 10), BROKER));
      }

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 80, 15);

      // then - windows [80, 80], [61, 70], [41, 60], [1, 40] are listed once each
      assertThat(covering).map(BackupLogView.UploadedSegment::key).isEqualTo(keys.subList(1, 8));
      assertThat(store.listCalls()).isEqualTo(4);
    }

    @Test
    void shouldCoverBackToFirstIndexWhenNoObjectHoldsPosition() {
      // given
      final var log = entries(1, 101, 30, 0);
      final var first = put(memory, H0, log.subList(0, 10), BROKER);
      final var second = put(memory, H0, log.subList(10, 30), BROKER);

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 30, 100);

      // then
      assertThat(covering).map(BackupLogView.UploadedSegment::key).containsExactly(first, second);
    }

    @Test
    void shouldStopRightAfterGap() {
      // given - entries 11 to 15 were never uploaded, and an object of another log holds them
      final var log = entries(1, 1, 40, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 15, "000000000000").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log.subList(10, 15), BROKER, 1024));
      final var afterGap = put(memory, H0, log.subList(15, 20), BROKER);
      final var last = put(memory, H0, log.subList(20, 40), BROKER);

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 40, 1);

      // then - windows [40, 40] and [1, 20], continued after the gap, are listed, but no earlier
      // one
      assertThat(covering).map(BackupLogView.UploadedSegment::key).containsExactly(afterGap, last);
      assertThat(store.listCalls()).isEqualTo(3);
    }

    @Test
    void shouldContinueAfterGapFromValidObjectStartingFirst() {
      // given - entries 61 to 65 are held only by an object of another log, which holds entries 1
      // to 70 and is listed before a valid object holding entries 66 to 70
      final var log = entries(1, 1, 80, 0);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 70, "000000000000").key(),
          segment(new LogId("cluster", "tenant", 2), H0, log.subList(0, 70), BROKER, 1024));
      final var afterGap = put(memory, H0, log.subList(65, 70), BROKER, "000000000001");
      final var last = put(memory, H0, log.subList(70, 80), BROKER);

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 80, 1);

      // then
      assertThat(covering).map(BackupLogView.UploadedSegment::key).containsExactly(afterGap, last);
    }

    @Test
    void shouldSkipEveryGapOfWindowWithOneMoreListing() {
      // given - singleton objects at the even indices 2 to 512 leave 256 gaps before an object
      // holding the entries 513 to 1024
      String lastSingleton = "";
      for (long index = 2; index <= 512; index += 2) {
        lastSingleton = put(memory, H0, List.of(entry(index, index, 1, 0, 8)), BROKER);
      }
      final var last = put(memory, H0, entries(513, 513, 512, 0), BROKER);
      final AtomicInteger footerReads = new AtomicInteger();
      store.onFooterRead(footerReads::incrementAndGet);

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 1_024, 1);

      // then - window [1024, 1024] is listed once, and window [1, 512] once to examine every object
      // after its first gap and once more from the start of its last run, rather than once per gap
      assertThat(covering)
          .map(BackupLogView.UploadedSegment::key)
          .containsExactly(lastSingleton, last);
      assertThat(store.listCalls()).isEqualTo(3);
      assertThat(footerReads).hasValueLessThanOrEqualTo(2 * 257);
    }

    @Test
    void shouldReturnNothingWhenNoObjectHoldsTheIndex() {
      // given
      put(memory, H0, entries(1, 1, 10, 0), BROKER);

      // when / then
      assertThat(view().segmentsCoveringBackTo(LOG_ID, H0, 11, 1)).isEmpty();
    }
  }

  @Nested
  final class HasContiguousCoverageBackTo {

    @Test
    void shouldCoverBackToObjectHoldingPositionInLogarithmicallyManyListings() {
      // given - eight objects of ten entries, each entry holding the record at its index
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        put(memory, H0, log.subList(from, from + 10), BROKER);
      }

      // when
      final boolean covered = view().hasContiguousCoverageBackTo(LOG_ID, H0, 80, 15);

      // then - windows [80, 80], [61, 70], [41, 60], [1, 40] are listed once each
      assertThat(covered).isTrue();
      assertThat(store.listCalls()).isEqualTo(4);
    }

    @Test
    void shouldNotCoverPastMissingObject() {
      // given - entries 21 to 30 were never uploaded
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        if (from != 20) {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 80, 15)).isFalse();
    }

    @Test
    void shouldNotCoverWhenLogStartsAfterPosition() {
      // given
      final var log = entries(1, 101, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 30), BROKER);

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 30, 100)).isFalse();
    }

    @Test
    void shouldFailWhenNoValidObjectReplacesInvalidOneAtGap() {
      // given - only an object of another log holds entries 21 to 30
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        if (from == 20) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 30, "000000000000").key(),
              segment(new LogId("cluster", "tenant", 2), H0, log.subList(20, 30), BROKER, 1024));
        } else {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }

      // when / then
      assertThatThrownBy(() -> view().hasContiguousCoverageBackTo(LOG_ID, H0, 80, 15))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 30 is missing; ignored an invalid segment")
          .hasCauseInstanceOf(BackupLogException.class);
    }

    @Test
    void shouldCoverThroughInvalidObjectReplacedByRollup() {
      // given - an object of another log holds entries 21 to 30, and a rollup holds them too
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        if (from == 20) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 30, "000000000000").key(),
              segment(new LogId("cluster", "tenant", 2), H0, log.subList(20, 30), BROKER, 1024));
        } else {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }
      put(memory, H0, log.subList(10, 40), ROLLUP);

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 80, 15)).isTrue();
    }

    @Test
    void shouldNotCoverWhenNoObjectHoldsTheIndex() {
      // given
      put(memory, H0, entries(1, 1, 10, 0), BROKER);

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 11, 1)).isFalse();
    }
  }

  @Nested
  final class ContiguousPositionFrom {

    @Test
    void shouldReachTheLastRecordBeforeTheFirstGapAfterTheAnchor() {
      // given - entries 31 to 40 were never uploaded
      putEveryTenEntriesExcept(60, 30);

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 15, 60);

      // then
      assertThat(position).hasValue(30);
    }

    @Test
    void shouldReachTheMaxIndexWithoutAGap() {
      // given
      putEveryTenEntriesExcept(60);

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 15, 60);

      // then
      assertThat(position).hasValue(60);
    }

    @Test
    void shouldPassAGapBeforeTheAnchor() {
      // given - entries 11 to 20 and 41 to 50 were never uploaded
      putEveryTenEntriesExcept(60, 10, 40);

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 25, 60);

      // then - the run holding the anchor ends at the second gap
      assertThat(position).hasValue(40);
    }

    @Test
    void shouldNotReachPastAnAnchorRightBeforeAGap() {
      // given - entries 21 to 30 were never uploaded
      putEveryTenEntriesExcept(60, 20);

      // when / then
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 20, 60)).isEmpty();
    }

    @Test
    void shouldNotReachPastAnAnchorTheLogStartsAfter() {
      // given - the log starts with the record after the anchor at position 100
      final var log = entries(101, 101, 30, 0);
      put(memory, H0, log.subList(0, 10), BROKER);
      put(memory, H0, log.subList(10, 30), BROKER);

      // when / then
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 100, 130)).isEmpty();
    }

    @Test
    void shouldFailWhenNoValidObjectReplacesInvalidOneAtGap() {
      // given - only an object of another log holds entries 31 to 40
      final var log = entries(1, 1, 60, 0);
      for (int from = 0; from < 60; from += 10) {
        if (from == 30) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 40, "000000000000").key(),
              segment(new LogId("cluster", "tenant", 2), H0, log.subList(30, 40), BROKER, 1024));
        } else {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }

      // when / then
      assertThatThrownBy(() -> view().contiguousPositionFrom(LOG_ID, H0, 1, 15, 60))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 31 is missing; ignored an invalid segment");
    }

    /**
     * Uploads objects of ten entries each, holding the record at their index, up to {@code
     * lastIndex}, except the ones starting after the given indices.
     */
    private void putEveryTenEntriesExcept(final int lastIndex, final int... missingAfter) {
      final var log = entries(1, 1, lastIndex, 0);
      for (int from = 0; from < lastIndex; from += 10) {
        final int start = from;
        if (Arrays.stream(missingAfter).noneMatch(missing -> missing == start)) {
          put(memory, H0, log.subList(from, from + 10), BROKER);
        }
      }
    }
  }

  /** Mimics GCS's {@code StorageException}, whose message for a 503 is just its reason. */
  private static final class StorageException extends RuntimeException {
    private final int code;

    private StorageException(final int code, final String message) {
      super(message);
      this.code = code;
    }

    int getCode() {
      return code;
    }
  }

  /** Records and intercepts calls to the wrapped store. */
  private static final class RecordingStore extends ForwardingObjectStore {

    private final InMemoryObjectStore memory;
    private final List<String> openedRanges = new CopyOnWriteArrayList<>();
    private final List<@Nullable String> listCursors = new CopyOnWriteArrayList<>();
    private final Set<String> deleteOnOpen = ConcurrentHashMap.newKeySet();
    private final List<String> deleteAfterBytes = new CopyOnWriteArrayList<>();
    private volatile long deleteAfterByteCount;
    private final Map<String, AtomicInteger> failuresAfterBytes = new ConcurrentHashMap<>();
    private volatile long failAfterByteCount;
    private final Map<String, Runnable> onFooterReadOf = new ConcurrentHashMap<>();
    private final AtomicInteger largestRange = new AtomicInteger();
    private volatile Runnable onList = () -> {};
    private volatile Runnable onFooterRead = () -> {};
    private volatile Runnable onDeletion = () -> {};
    private volatile Runnable onFailure = () -> {};

    private RecordingStore(final InMemoryObjectStore memory) {
      super(memory);
      this.memory = memory;
    }

    List<String> openedRanges() {
      return List.copyOf(openedRanges);
    }

    List<@Nullable String> listCursors() {
      return Collections.unmodifiableList(new ArrayList<>(listCursors));
    }

    int listCalls() {
      return listCursors.size();
    }

    void reset() {
      openedRanges.clear();
      listCursors.clear();
    }

    void onList(final Runnable hook) {
      onList = hook;
    }

    void onFooterRead(final Runnable hook) {
      onFooterRead = hook;
    }

    void onDeletion(final Runnable hook) {
      onDeletion = hook;
    }

    void deleteOnOpen(final String key) {
      deleteOnOpen.add(key);
    }

    void deleteAfterBytes(final String key, final long bytes) {
      deleteAfterBytes.add(key);
      deleteAfterByteCount = bytes;
    }

    /** Fails the next {@code times} body reads of {@code key} after {@code bytes}, keeping it. */
    void failAfterBytes(final String key, final long bytes, final int times) {
      failuresAfterBytes.put(key, new AtomicInteger(times));
      failAfterByteCount = bytes;
    }

    void onFailure(final Runnable hook) {
      onFailure = hook;
    }

    /** Runs {@code hook} once, right before the footer of {@code key} is read. */
    void onFooterReadOf(final String key, final Runnable hook) {
      onFooterReadOf.put(key, hook);
    }

    int largestRange() {
      return largestRange.get();
    }

    @Override
    public List<StoredObject> list(
        final String prefix, final @Nullable String startAfter, final int limit) {
      listCursors.add(startAfter);
      onList.run();
      return super.list(prefix, startAfter, limit);
    }

    @Override
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      largestRange.accumulateAndGet(length, Math::max);
      if (length == 79) {
        onFooterRead.run();
        final var hook = onFooterReadOf.remove(key);
        if (hook != null) {
          hook.run();
        }
      }
      return super.getRange(key, offset, length);
    }

    @Override
    public Optional<InputStream> openRange(final String key, final long offset, final long length) {
      openedRanges.add(key);
      if (deleteOnOpen.remove(key)) {
        delete(key);
      }
      final var stream = super.openRange(key, offset, length);
      if (stream.isEmpty()) {
        return stream;
      }
      final var failures = failuresAfterBytes.get(key);
      if (failures != null && failures.getAndDecrement() > 0) {
        return Optional.of(failingAfter(stream.get(), failAfterByteCount));
      }
      if (!deleteAfterBytes.remove(key)) {
        return stream;
      }
      return Optional.of(deletingAfter(stream.get(), key, deleteAfterByteCount));
    }

    private InputStream failingAfter(final InputStream in, final long limit) {
      return new FilterInputStream(in) {
        private long delivered;

        @Override
        public int read(final byte[] buffer, final int offset, final int length)
            throws IOException {
          if (delivered >= limit) {
            onFailure.run();
            throw new IOException("Connection reset");
          }
          final int read = super.read(buffer, offset, (int) Math.min(length, limit - delivered));
          delivered += Math.max(0, read);
          return read;
        }
      };
    }

    @Override
    public void delete(final String key) {
      onDeletion.run();
      memory.delete(key);
    }

    private InputStream deletingAfter(final InputStream in, final String key, final long limit) {
      return new FilterInputStream(in) {
        private long delivered;

        @Override
        public int read(final byte[] buffer, final int offset, final int length)
            throws IOException {
          if (delivered >= limit) {
            delete(key);
            throw new IOException("The specified key does not exist: " + key);
          }
          final int read = super.read(buffer, offset, (int) Math.min(length, limit - delivered));
          delivered += Math.max(0, read);
          return read;
        }
      };
    }
  }
}

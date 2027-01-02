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
import static io.camunda.zeebe.backup.log.TestBackupLog.put;
import static io.camunda.zeebe.backup.log.TestBackupLog.putFork;
import static io.camunda.zeebe.backup.log.TestBackupLog.putRoot;
import static io.camunda.zeebe.backup.log.TestBackupLog.putSnapshot;
import static io.camunda.zeebe.backup.log.TestBackupLog.segment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupLogViewTest {

  private static final UUID H0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final UUID H1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID H2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
  private static final String FIRST = "000000000000";
  private static final String LAST = "ffffffffffff";

  private final InMemoryObjectStore memory = new InMemoryObjectStore();
  private final RecordingStore store = new RecordingStore(memory);
  private final List<Duration> sleeps = new CopyOnWriteArrayList<>();

  @Test
  void shouldNameInvalidSegmentWhenMarkerCoverageIsMissing() {
    // given
    final var key = putCorrupt(H0, 20, FIRST);

    // when / then
    assertThatThrownBy(() -> view().streamMarkers(LOG_ID, H0, 11, 20, ignored -> {}))
        .isInstanceOf(BackupLogException.class)
        .hasMessageContaining("index 11")
        .hasMessageContaining("history %s on partition %d", H0, LOG_ID.partitionId())
        .hasCauseInstanceOf(BackupLogException.class)
        .hasMessageContaining(key);
  }

  @Test
  void shouldReleaseOversizedEntryBeforeScanningTheNextForMarkers() {
    // given
    final var scanner = MarkerIndex.scan(ignored -> {});
    final var oversized = entry(1, 1, 1, 0, 4 * 1024 * 1024);
    final var bytes = oversized.data().byteArray();

    // when
    scanner.accept(oversized);

    // then - neither the reader nor the metadata decoder may retain the backing array
    assertThat(scanner)
        .usingRecursiveAssertion()
        .ignoringFieldsOfTypes(byte[].class)
        .allFieldsSatisfy(
            field -> !(field instanceof DirectBuffer buffer) || buffer.byteArray() != bytes);
  }

  private BackupLogView view() {
    return view(Thread::startVirtualThread);
  }

  private BackupLogView view(final Executor tailExecutor) {
    return view(tailExecutor, 2);
  }

  private BackupLogView view(final Executor tailExecutor, final int listPageSize) {
    return new BackupLogView(store, listPageSize, tailExecutor, sleeps::add);
  }

  private List<BackupSegmentEntry> streamRange(
      final UUID historyId, final long fromIndex, final long toIndex) {
    final List<BackupSegmentEntry> streamed = new ArrayList<>();
    view().streamIndexRange(LOG_ID, historyId, fromIndex, toIndex, collectInto(streamed));
    return streamed;
  }

  private List<BackupSegmentEntry> streamUntil(
      final UUID historyId, final long fromIndex, final long position) {
    final List<BackupSegmentEntry> streamed = new ArrayList<>();
    view().streamUntilPosition(LOG_ID, historyId, fromIndex, position, collectInto(streamed));
    return streamed;
  }

  private static List<Long> indices(final List<BackupSegmentEntry> entries) {
    return entries.stream().map(BackupSegmentEntry::index).toList();
  }

  private static List<String> keys(final List<UploadedSegment> segments) {
    return segments.stream().map(UploadedSegment::key).toList();
  }

  private static List<BackupSegmentEntry> recordless(final long fromIndex, final long toIndex) {
    return LongStream.rangeClosed(fromIndex, toIndex)
        .mapToObj(index -> entry(index, -1, 0, 0, 8))
        .toList();
  }

  private void putSiblings(final int count) {
    final var sibling = segment(H0, entries(5, 5, 1, 0));
    for (int i = 0; i < count; i++) {
      memory.put(new BackupSegmentKey(LOG_ID, H0, 5, "%012x".formatted(i)).key(), sibling);
    }
  }

  private String putCorrupt(final UUID historyId, final long lastIndex, final String rand) {
    final var key = new BackupSegmentKey(LOG_ID, historyId, lastIndex, rand).key();
    memory.put(key, new byte[256]);
    return key;
  }

  /**
   * Stores entries 1 to 80 of H0 in objects of ten entries each, except that entries 21 to 30 are
   * only held by an object of another log under H0's key, and returns the entries.
   */
  private List<BackupSegmentEntry> putEveryTenEntriesWithForeignObjectFor21To30() {
    final var log = entries(1, 1, 80, 0);
    for (int from = 0; from < 80; from += 10) {
      if (from == 20) {
        memory.put(
            new BackupSegmentKey(LOG_ID, H0, 30, FIRST).key(),
            segment(
                new LogId("cluster", "tenant", 2),
                H0,
                log.subList(20, 30),
                BackupSegmentWriter.Options.DEFAULT));
      } else {
        put(memory, H0, log.subList(from, from + 10));
      }
    }
    return log;
  }

  @Nested
  final class Snapshots {

    @Test
    void shouldSelectNewestSnapshotBeforeCheckpointOnLineage() {
      // given - snapshots follow the uploaded log, so H1's snapshot lies before its fork index,
      // while H2's snapshot belongs to a sibling fork off the lineage
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putFork(memory, H2, H0, 100);
      putSnapshot(memory, "99-1-99-99", 99, 99, Optional.of(H1));
      putSnapshot(memory, "100-1-99-99", 100, 99, Optional.of(H2));
      putSnapshot(memory, "200-1-150-150", 200, 150, Optional.of(H1));

      // when
      final var selected = view().selectSnapshot(LOG_ID, H1, 150);

      // then - 200 does not precede the checkpoint position
      assertThat(selected).map(SnapshotManifest::snapshotId).contains("99-1-99-99");
    }

    @Test
    void shouldRejectAncestorSnapshotsPastForkIndexOrForkPosition() {
      // given
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100, 100);
      putSnapshot(memory, "101-1-101-101", 101, 101, Optional.of(H0));
      putSnapshot(memory, "90-1-150-150", 90, 150, Optional.of(H0));
      putSnapshot(memory, "80-1-100-100", 80, 100, Optional.of(H0));

      // when
      final var onFork = view().selectSnapshot(LOG_ID, H1, 1_000);
      final var onRoot = view().selectSnapshot(LOG_ID, H0, 1_000);

      // then
      assertThat(onFork).map(SnapshotManifest::snapshotId).contains("80-1-100-100");
      assertThat(onRoot).map(SnapshotManifest::snapshotId).contains("101-1-101-101");
    }

    @Test
    void shouldAcceptUntaggedSnapshotOnlyWithinRootStretch() throws IOException {
      // given - an untagged snapshot cannot prove which fork it was taken on
      putRoot(memory, H0);
      putFork(memory, H1, H0, 100);
      putSnapshot(memory, "150-1-150-150", 150, 150, Optional.empty());
      putSnapshot(memory, "90-1-90-90", 90, 90, Optional.empty());

      // when
      final var onFork = view().snapshotsOnLineage(LOG_ID, H1);
      final var onRoot = view().snapshotsOnLineage(LOG_ID, H0);

      // then
      final var untaggedPastFork = memory.get(LOG_ID.snapshotManifestKey("150-1-150-150"));
      final var manifest = SnapshotManifest.fromJson(untaggedPastFork.orElseThrow());
      assertThat(onFork.test(manifest)).isFalse();
      assertThat(onRoot.test(manifest)).isTrue();
    }

    @Test
    void shouldBoundOversizedHistoryManifestRead() {
      // given
      final String key = LOG_ID.historyManifestKey(H0);
      memory.put(key, new byte[ManifestCodec.MAX_JSON_BYTES + 2]);

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H0, 200))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Corrupt history manifest " + key)
          .hasRootCauseMessage(
              "HistoryManifest exceeds maximum size: " + (ManifestCodec.MAX_JSON_BYTES + 1));
    }

    @Test
    void shouldFailOnMissingHistoryManifest() {
      // given
      putFork(memory, H1, H0, 100);

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H1, 200))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Missing history manifest for history " + H0);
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
    void shouldStreamIndexRangeAcrossSegments() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      put(store, H0, log.subList(0, 10));
      put(store, H0, log.subList(10, 20));
      put(store, H0, log.subList(20, 30));

      // when
      final var streamed = streamRange(H0, 5, 25);

      // then
      assertThat(streamed).containsExactlyElementsOf(log.subList(4, 25));
    }

    @Test
    void shouldStreamAcrossForkIgnoringParentEntriesPastForkIndex() {
      // given - H0 uploaded entries past the fork index that H1 abandoned
      putRoot(memory, H0);
      putFork(memory, H1, H0, 10, 10);
      final var parent = entries(1, 1, 15, 0);
      final var child = entries(11, 11, 10, 1);
      put(store, H0, parent);
      put(store, H1, child);

      // when
      final var streamed = streamRange(H1, 1, 20);

      // then
      assertThat(streamed)
          .containsExactlyElementsOf(
              Stream.concat(parent.subList(0, 10).stream(), child.stream()).toList());
    }

    @Test
    void shouldRejectRecordsBeforeForkEndingBeforeForkPosition() {
      // given - the fork claims to continue after position 12, but its parent ends at 10
      putRoot(memory, H0);
      putFork(memory, H1, H0, 10, 12);
      put(store, H0, entries(1, 1, 10, 0));
      put(store, H1, entries(11, 13, 5, 1));

      // when / then
      assertThatThrownBy(() -> streamRange(H1, 1, 15))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to end at its fork position 12, but they end at position 10");
    }

    @Test
    void shouldStreamUntilEntryEndingAtTargetPosition() {
      // given - entry 3 holds positions 3 to 5
      putRoot(memory, H0);
      put(
          store,
          H0,
          List.of(
              entry(1, 1, 1, 0, 8),
              entry(2, 2, 1, 0, 8),
              entry(3, 3, 3, 0, 8),
              entry(4, 6, 1, 0, 8)));

      // when
      final var streamed = streamUntil(H0, 1, 5);

      // then
      assertThat(indices(streamed)).containsExactly(1L, 2L, 3L);
      assertThatThrownBy(() -> streamUntil(H0, 1, 4))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to end an entry");
      assertThatThrownBy(() -> streamUntil(H0, 1, 7))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("the log ends before index 5");
    }

    @Test
    void shouldFailOnMissingEntryNamingNextSegmentAndIgnoredInvalidOne() {
      // given - entries 11 to 20 are only held by a corrupt object
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      putCorrupt(H0, 20, FIRST);
      final var next = put(store, H0, entries(21, 21, 10, 0));

      // when / then
      assertThatThrownBy(() -> streamRange(H0, 1, 30))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Missing entry 11")
          .hasMessageContaining("the next segment %s starts at index 21".formatted(next))
          .hasMessageContaining("ignored an invalid segment");
    }

    @Test
    void shouldStreamFromValidSiblingOfInvalidObjects() {
      // given - siblings ending at 10 sort before the valid one: one is corrupt, one names another
      // log, and one has a footer not matching its key
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      putCorrupt(H0, 10, FIRST);
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 10, "000000000001").key(),
          TestBackupLog.segment(
              new LogId("cluster", "tenant", 2), H0, log, BackupSegmentWriter.Options.DEFAULT));
      memory.put(
          new BackupSegmentKey(LOG_ID, H0, 10, "000000000002").key(),
          TestBackupLog.segment(H0, log.subList(0, 9)));
      put(store, H0, log, LAST);

      // when
      final var streamed = streamRange(H0, 1, 10);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
    }

    @Test
    void shouldRejectPositionGapBetweenSegments() {
      // given
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      put(store, H0, entries(11, 12, 10, 0));

      // when / then
      assertThatThrownBy(() -> streamRange(H0, 1, 20))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 11 starts at position 12 after position 10");
    }

    @Test
    void shouldRejectFooterDisagreeingWithBody() {
      // given - the footer's latest record timestamp differs from the body's records
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 10, FIRST).key();
      memory.put(key, TestBackupLog.withFooterTimestamp(TestBackupLog.segment(H0, log), 1));

      // when / then
      assertThatThrownBy(() -> streamRange(H0, 1, 10))
          .isInstanceOfSatisfying(
              BackupLogException.class, e -> assertThat(e.isStoreFailure()).isFalse())
          .hasMessageContaining("Segment %s is corrupt".formatted(key));
    }

    @Test
    void shouldReadSegmentAgainAfterTransientFailurePassingEachEntryOnce() {
      // given - one frame per entry, and the first body read fails half way through
      putRoot(memory, H0);
      final var log = LongStream.rangeClosed(1, 20).mapToObj(i -> entry(i, i, 1, 0, 1024)).toList();
      final var key = new BackupSegmentKey(LOG_ID, H0, 20, FIRST).key();
      final var options = BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1024);
      memory.put(key, TestBackupLog.segment(LOG_ID, H0, log, options));
      store.failBodyReadsAfterBytes(key, 1, memory.head(key).orElseThrow().size() / 2);

      // when
      final var streamed = streamRange(H0, 1, 20);

      // then
      assertThat(streamed).containsExactlyElementsOf(log);
      assertThat(store.bodyReads(key)).isEqualTo(2);
      assertThat(sleeps).hasSize(1);
    }

    @Test
    void shouldPropagateConsumerFailureWithoutRetrying() {
      // given
      putRoot(memory, H0);
      final var key = put(store, H0, entries(1, 1, 10, 0));
      final var failure = new IllegalStateException("consumer failed");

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
      assertThat(store.bodyReads(key)).isEqualTo(1);
    }
  }

  @Nested
  final class StreamStartTowardPosition {

    @Test
    void shouldStartAtNewestSegmentStartingAtOrBeforePosition() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 70, 0);
      put(memory, H0, log.subList(0, 20));
      put(memory, H0, log.subList(20, 40));
      put(memory, H0, log.subList(40, 70));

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
      put(memory, H0, parent.subList(0, 10));
      put(memory, H0, parent.subList(10, 30));
      put(memory, H1, entries(21, 21, 20, 1));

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
      put(memory, H0, log.subList(0, 20));
      put(memory, H0, log.subList(40, 70));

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
      put(memory, H1, entries(11, 11, 30, 1));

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
      put(memory, H0, entries(1, 1, 30, 0));
      put(memory, H1, entries(11, 11, 30, 1));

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
      put(memory, H0, log.subList(0, 20));
      put(memory, H0, log.subList(20, 40));
      put(memory, H0, log.subList(40, 70));
      final var later =
          List.of(putCorrupt(H0, 80, FIRST), putCorrupt(H0, 90, FIRST), putCorrupt(H0, 100, FIRST));

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 25, 50);

      // then
      assertThat(start).isEqualTo(21);
      assertThat(store.getRangesByKey()).doesNotContainKeys(later.toArray(String[]::new));
    }

    @Test
    void shouldReportMissingEntryDespiteInvalidObjectsEndingLater() {
      // given - uploads started at index 41, and objects ending later are corrupt
      putRoot(memory, H0);
      put(memory, H0, entries(41, 41, 30, 0));
      put(memory, H0, entries(71, 71, 10, 0));
      putCorrupt(H0, 90, FIRST);
      putCorrupt(H0, 100, FIRST);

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
      put(memory, H0, log.subList(60, 70), "000000000000");
      put(memory, H0, log, "000000000001");
      put(memory, H0, log.subList(50, 60));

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
      put(memory, H0, log.subList(50, 60));
      put(memory, H0, log.subList(0, 70));
      put(memory, H0, log.subList(70, 80));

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
      put(memory, H0, log.subList(50, 60));
      put(memory, H0, log.subList(0, 70));
      put(memory, H0, log.subList(70, 80));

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
      put(memory, H0, log.subList(50, 60));
      put(memory, H0, log.subList(60, 80));
      put(memory, H0, log);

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
        put(memory, H0, log.subList(index, index + 1));
      }

      // when
      final long start =
          view(Thread::startVirtualThread, BackupLogView.DEFAULT_LIST_PAGE_SIZE)
              .streamStartTowardPosition(LOG_ID, H0, 1, 256);

      // then - windows [256, 256], [255, 255], [253, 254], ..., [1, 128] are listed once each
      assertThat(start).isEqualTo(1);
      assertThat(store.listCalls()).isLessThanOrEqualTo(10);
    }

    @Test
    void shouldStartAtRecordlessObjectFollowedByRecordsFromPosition() {
      // given - after a snapshot at index 29, uploads started with a configuration entry
      putRoot(memory, H0);
      put(memory, H0, List.of(entry(30, -1, 0, 0, 8)));
      put(memory, H0, entries(31, 36, 10, 0));

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H0, 36, 30);

      // then
      assertThat(start).isEqualTo(30);
    }

    @Test
    void shouldWalkBackFromRecordlessObjectFollowedByRecordsAfterPosition() {
      // given
      putRoot(memory, H0);
      put(memory, H0, List.of(entry(30, -1, 0, 0, 8)));
      put(memory, H0, entries(31, 36, 10, 0));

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
      put(memory, H0, log);
      put(memory, H0, List.of(log.get(5)));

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
      put(memory, H0, List.of(entry(29, -1, 0, 0, 8), entry(30, -1, 0, 0, 8)));
      put(memory, H0, entries(31, 100, 10, 0));
      put(memory, H1, entries(31, 36, 10, 1));

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 36, 29);

      // then
      assertThat(start).isEqualTo(29);
    }

    @Test
    void shouldFailNamingInvalidObjectNoValidOneReplacesInWalkedWindow() {
      // given - only an object of another log holds entries 21 to 30, so a later window stops
      putRoot(memory, H0);
      putEveryTenEntriesWithForeignObjectFor21To30();

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 15, 80))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 30 is missing; ignored an invalid segment");
    }

    @Test
    void shouldWalkBackThroughInvalidObjectReplacedByRollup() {
      // given - an object of another log holds entries 21 to 30, and a rollup holds them too
      putRoot(memory, H0);
      final var log = putEveryTenEntriesWithForeignObjectFor21To30();
      put(memory, H0, log.subList(10, 40));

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
      put(memory, H1, first);
      put(memory, H1, entries(26, 21, 5, 1));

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
      put(memory, H1, log.subList(10, 15));
      put(memory, H1, log);

      // when
      final long start = view().streamStartTowardPosition(LOG_ID, H1, 21, 21);

      // then
      assertThat(start).isEqualTo(21);
    }

    @Test
    void shouldStartAtLogStartWhenItStartsAfterPosition() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(1, 41, 30, 0));

      // when
      final var start = view().streamStartTowardPosition(LOG_ID, H0, 25, 20);

      // then
      assertThat(start).isEqualTo(1L);
    }

    @Test
    void shouldFailWhenLogDoesNotHoldMaxIndex() {
      // given
      putRoot(memory, H0);
      put(memory, H0, entries(41, 41, 30, 0));

      // when / then
      assertThatThrownBy(() -> view().streamStartTowardPosition(LOG_ID, H0, 25, 30))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("to hold index 30, but it is missing");
    }
  }

  @Nested
  final class HasContiguousCoverageBackTo {

    @Test
    void shouldCoverBackToObjectHoldingPositionInLogarithmicallyManyListings() {
      // given - eight objects of ten entries, each entry holding the record at its index
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        put(memory, H0, log.subList(from, from + 10));
      }

      // when
      final boolean covered =
          view(Thread::startVirtualThread, BackupLogView.DEFAULT_LIST_PAGE_SIZE)
              .hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 15);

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
          put(memory, H0, log.subList(from, from + 10));
        }
      }

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 15)).isFalse();
    }

    @Test
    void shouldNotCoverWhenLogStartsAfterPosition() {
      // given
      final var log = entries(1, 101, 30, 0);
      put(memory, H0, log.subList(0, 10));
      put(memory, H0, log.subList(10, 30));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 30, 100)).isFalse();
    }

    @Test
    void shouldFailWhenNoValidObjectReplacesInvalidOneAtGap() {
      // given - only an object of another log holds entries 21 to 30
      putEveryTenEntriesWithForeignObjectFor21To30();

      // when / then
      assertThatThrownBy(() -> view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 15))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("but entry 30 is missing; ignored an invalid segment")
          .hasCauseInstanceOf(BackupLogException.class);
    }

    @Test
    void shouldCoverThroughInvalidObjectReplacedByRollup() {
      // given - an object of another log holds entries 21 to 30, and a rollup holds them too
      final var log = putEveryTenEntriesWithForeignObjectFor21To30();
      put(memory, H0, log.subList(10, 40));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 15)).isTrue();
    }

    @Test
    void shouldNotCoverWhenNoObjectHoldsTheIndex() {
      // given
      put(memory, H0, entries(1, 1, 10, 0));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 11, 1)).isFalse();
    }

    @Test
    void shouldNotCoverPastRecordPositionsMissingBetweenWindows() {
      // given - every entry is uploaded, but the records of entries 101 to 150 start at position
      // 111, so positions 101 to 110 are missing
      put(memory, H0, entries(1, 1, 100, 0));
      put(memory, H0, entries(101, 111, 50, 0));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 150, 50)).isFalse();
    }

    @Test
    void shouldReportOnlyTheInvalidObjectAtTheLastGapOfAWindow() {
      // given - two gaps in [1, 40], separated by a valid segment
      final var earlier = putCorrupt(H0, 10, FIRST);
      put(memory, H0, entries(11, 11, 10, 0));
      final var later = putCorrupt(H0, 30, FIRST);
      put(memory, H0, entries(31, 31, 10, 0));
      put(memory, H0, entries(41, 41, 40, 0));

      // when / then
      assertThatThrownBy(() -> view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 5))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 30 is missing")
          .hasMessageContaining(later)
          .hasMessageNotContaining(earlier);
    }

    @Test
    void shouldDropAnUncachedErrorBeforeTheLastGap() {
      // given - the corrupt sibling sorts after the full cache and expires at index 6
      putSiblings(SegmentListing.MAX_CACHED_PROBES);
      putCorrupt(H0, 5, LAST);
      put(memory, H0, entries(31, 31, 10, 0));
      put(memory, H0, entries(41, 41, 40, 0));

      // when / then - the gap before index 31 is not corruption
      assertThat(view(Runnable::run, 1_000).hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 5))
          .isFalse();
    }

    @Test
    void shouldRediscoverALaterUncachedErrorWhenTheFirstExpires() {
      // given
      putSiblings(SegmentListing.MAX_CACHED_PROBES);
      final var earlier = putCorrupt(H0, 5, LAST);
      final var later = putCorrupt(H0, 30, FIRST);
      put(memory, H0, entries(31, 31, 10, 0));
      put(memory, H0, entries(41, 41, 40, 0));

      // when / then
      assertThatThrownBy(
              () -> view(Runnable::run, 1_000).hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 5))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("entry 30 is missing")
          .hasMessageContaining(later)
          .hasMessageNotContaining(earlier);
      assertThat(store.getRangesByKey().get(later)).isEqualTo(2);
    }

    @Test
    void shouldNotCoverPastRecordPositionsMissingWithinAWindow() {
      // given - the records of entries 11 to 20 start at position 21, so positions 11 to 20 are
      // missing; the walk lists entries 1 to 20 in one window
      put(memory, H0, entries(1, 1, 10, 0));
      put(memory, H0, entries(11, 21, 10, 0));
      put(memory, H0, entries(21, 31, 60, 0));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 80, 5)).isFalse();
    }

    @Test
    void shouldCoverThroughObjectsWithoutRecordsBetweenConsecutivePositions() {
      // given - entries 101 to 110 hold no records, and the records continue at position 101
      put(memory, H0, entries(1, 1, 100, 0));
      put(memory, H0, recordless(101, 110));
      put(memory, H0, entries(111, 101, 40, 0));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 150, 50)).isTrue();
    }

    @Test
    void shouldNotWalkBelowFromIndex() {
      // given - eight objects of ten entries; the one holding position 15 is below fromIndex
      final var log = entries(1, 1, 80, 0);
      final List<String> keys = new ArrayList<>();
      for (int from = 0; from < 80; from += 10) {
        keys.add(put(memory, H0, log.subList(from, from + 10)));
      }

      // when
      final boolean covered = view().hasContiguousCoverageBackTo(LOG_ID, H0, 41, 80, 15);

      // then - objects ending before fromIndex were neither listed nor read
      assertThat(covered).isFalse();
      assertThat(store.getRangesByKey())
          .doesNotContainKeys(keys.subList(0, 4).toArray(String[]::new));
      assertThat(store.listCursors())
          .allSatisfy(
              cursor ->
                  assertThat(cursor)
                      .isGreaterThanOrEqualTo(SegmentListing.startAfter(LOG_ID, H0, 41)));
    }

    @Test
    void shouldCoverBackToObjectHoldingPositionAtOrAfterFromIndex() {
      // given
      final var log = entries(1, 1, 80, 0);
      for (int from = 0; from < 80; from += 10) {
        put(memory, H0, log.subList(from, from + 10));
      }

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 41, 80, 45)).isTrue();
    }

    @Test
    void shouldRejectFromIndexOutsideOfIndexRange() {
      // when / then
      assertThatThrownBy(() -> view().hasContiguousCoverageBackTo(LOG_ID, H0, 0, 10, 1))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> view().hasContiguousCoverageBackTo(LOG_ID, H0, 11, 10, 1))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  final class Coverage {

    @Test
    void shouldCoverRangeWithObjectsOfLowestLastIndex() {
      // given - a wider object [1, 30] overlaps [11, 20] and [21, 30]
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      final var first = put(store, H0, log.subList(0, 10));
      final var wide = put(store, H0, log.subList(0, 30), FIRST);
      final var second = put(store, H0, log.subList(10, 20));
      put(store, H0, log.subList(20, 30), LAST);

      // when
      final var covering = view().segmentsCovering(LOG_ID, H0, 5, 30);
      final var fromSecond = view().segmentsCovering(LOG_ID, H0, 15, 25);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).contains(List.of(first, second, wide));
      assertThat(fromSecond).map(BackupLogViewTest::keys).contains(List.of(second, wide));
      assertThat(keys(view().segmentsCovering(LOG_ID, H0, 21, 30).orElseThrow()))
          .containsExactly(wide);
    }

    @Test
    void shouldCoverRangeFromValidSiblingOfInvalidObject() {
      // given
      putRoot(memory, H0);
      putCorrupt(H0, 10, FIRST);
      final var valid = put(store, H0, entries(1, 1, 10, 0), LAST);

      // when
      final var covering = view().segmentsCovering(LOG_ID, H0, 1, 10);

      // then
      assertThat(covering).map(BackupLogViewTest::keys).contains(List.of(valid));
    }

    @Test
    void shouldNotCoverRangeWithGap() {
      // given
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      putCorrupt(H0, 20, FIRST);
      put(store, H0, entries(21, 21, 10, 0));

      // when / then
      assertThat(view().segmentsCovering(LOG_ID, H0, 1, 30)).isEmpty();
      assertThat(view().segmentsCovering(LOG_ID, H0, 21, 30)).isPresent();
    }

    @Test
    void shouldFailRatherThanSkipObjectTheStoreKeepsFailingToRead() {
      // given
      putRoot(memory, H0);
      final var key = put(store, H0, entries(1, 1, 10, 0));
      store.failGetRanges(key, Integer.MAX_VALUE);

      // when / then
      assertThatThrownBy(() -> view().segmentsCovering(LOG_ID, H0, 1, 10))
          .isInstanceOfSatisfying(
              BackupLogException.class, e -> assertThat(e.isStoreFailure()).isTrue())
          .hasMessageContaining("after %d attempt(s)".formatted(RetryingObjectReader.MAX_ATTEMPTS));
      assertThat(sleeps).hasSize(RetryingObjectReader.MAX_ATTEMPTS - 1);
    }

    @Test
    void shouldCoverBackToObjectHoldingPosition() {
      // given
      putRoot(memory, H0);
      final List<String> keys = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        keys.add(put(store, H0, entries(1 + i * 10, 1 + i * 10, 10, 0)));
      }

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 80, 25);
      final var fromStart = view().segmentsCoveringBackTo(LOG_ID, H0, 80, 0);

      // then
      assertThat(keys(covering)).containsExactlyElementsOf(keys.subList(2, 8));
      assertThat(keys(fromStart)).containsExactlyElementsOf(keys);
    }

    @Test
    void shouldProbeAGappedWindowOnceAndResumeAtTheEarliestStart() {
      // given - [1, 40] has several gaps and a rollup starting before an earlier key
      put(store, H0, entries(5, 5, 1, 0));
      put(store, H0, entries(15, 15, 1, 0));
      put(store, H0, entries(35, 35, 1, 0));
      final var rollup = put(store, H0, entries(31, 31, 10, 0), FIRST);
      put(store, H0, entries(31, 31, 10, 0), LAST);
      final var last = put(store, H0, entries(41, 41, 40, 0));

      // when
      final var covering = view(Runnable::run, 10).segmentsCoveringBackTo(LOG_ID, H0, 80, 1);

      // then - the last object is also examined for a possible bridge in the second window
      assertThat(keys(covering)).containsExactly(rollup, last);
      assertThat(store.listCalls()).isEqualTo(2);
      assertThat(store.getRangesByKey()).containsEntry(last, 2).containsEntry(rollup, 1);
    }

    @Test
    void shouldCoverBackOnlyToGapAfterSkippingEarlierGaps() {
      // given - gaps after 10 and after 30
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      put(store, H0, entries(21, 21, 10, 0));
      final var afterGap = put(store, H0, entries(41, 41, 10, 0));
      final var last = put(store, H0, entries(51, 51, 30, 0));

      // when
      final var covering = view().segmentsCoveringBackTo(LOG_ID, H0, 80, 1);

      // then
      assertThat(keys(covering)).containsExactly(afterGap, last);
      assertThat(view().segmentsCoveringBackTo(LOG_ID, H0, 90, 1)).isEmpty();
    }
  }

  @Nested
  final class LatestPosition {

    @Test
    void shouldReturnTheSegmentHoldingTheLatestRecord() {
      // given - an entry without records follows the latest record
      putRoot(memory, H0);
      final var log = entries(1, 1, 20, 0);
      put(store, H0, log.subList(0, 10));
      final var latestKey = put(store, H0, log.subList(10, 20));
      put(store, H0, List.of(entry(21, -1, 0, 0, 8)));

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
    void shouldReadLatestPositionIgnoringInvalidSiblingInEitherOrder() {
      // given
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      putCorrupt(H0, 20, FIRST);
      put(store, H0, entries(11, 11, 10, 0), "000000000001");
      put(store, H0, entries(21, 21, 10, 0), "000000000001");
      putCorrupt(H0, 30, LAST);

      // when / then
      assertThat(view().latestCoveredPosition(LOG_ID, H0, 0)).hasValue(30);
    }

    @Test
    void shouldFailOnInvalidSegmentEndingAfterLatestRecords() {
      // given
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      putCorrupt(H0, 20, FIRST);

      // when / then
      assertThatThrownBy(() -> view().latestCoveredPosition(LOG_ID, H0, 0))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("is corrupt");
    }

    @Test
    void shouldStartListingAtHintAndFallBackToWholeHistory() {
      // given - only a record-less entry follows the hint
      putRoot(memory, H0);
      put(store, H0, entries(1, 1, 10, 0));
      put(store, H0, List.of(entry(11, -1, 0, 0, 0)));

      // when
      final var latest = view().latestCoveredPosition(LOG_ID, H0, 11);

      // then
      assertThat(latest).hasValue(10);
      assertThat(store.listCursors().getFirst())
          .isEqualTo(SegmentListing.startAfter(LOG_ID, H0, 11));
      assertThat(view().latestCoveredPosition(LOG_ID, H1, 0)).isEqualTo(OptionalLong.empty());
    }
  }

  @Nested
  final class TailProbes {

    @Test
    void shouldReadEachSegmentTailOnceWhenProbingAndStreaming() {
      // given
      putRoot(memory, H0);
      final var log = entries(1, 1, 30, 0);
      final var keys =
          List.of(
              put(store, H0, log.subList(0, 10)),
              put(store, H0, log.subList(10, 20)),
              put(store, H0, log.subList(20, 30)));

      // when
      view().segmentsCovering(LOG_ID, H0, 1, 30);
      final var afterCovering = store.getRangesByKey();
      streamRange(H0, 1, 30);

      // then - one getRange each for covering, and one more each for streaming
      assertThat(afterCovering)
          .containsOnlyKeys(keys)
          .allSatisfy((key, n) -> assertThat(n).isOne());
      assertThat(store.getRangesByKey()).allSatisfy((key, n) -> assertThat(n).isEqualTo(2));
      assertThat(keys).allSatisfy(key -> assertThat(store.bodyReads(key)).isOne());
    }

    @Test
    void shouldFetchMetadataSeparatelyOnlyWhenItExceedsTheTailWindow() {
      // given - 20 KiB of extra metadata do not fit into the 16 KiB tail window
      putRoot(memory, H0);
      final var log = entries(1, 1, 10, 0);
      final var key = new BackupSegmentKey(LOG_ID, H0, 10, FIRST).key();
      final var options =
          BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(Map.of(3, new byte[20 * 1024]));
      memory.put(key, TestBackupLog.segment(LOG_ID, H0, log, options));

      // when
      final var covering = view().segmentsCovering(LOG_ID, H0, 1, 10);

      // then
      assertThat(covering).isPresent();
      assertThat(store.getRangesByKey()).containsEntry(key, 2);
    }

    @Test
    void shouldProbeCoveringSegmentsConcurrently() throws Exception {
      // given - every tail read waits until four of them run at once
      putRoot(memory, H0);
      for (int i = 0; i < 8; i++) {
        put(store, H0, entries(1 + i * 10, 1 + i * 10, 10, 0));
      }
      final var concurrentReads = new CountDownLatch(4);
      store.beforeGetRange(
          () -> {
            concurrentReads.countDown();
            awaitOrFail(concurrentReads);
          });

      // when
      final Optional<List<UploadedSegment>> covering;
      try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        covering = view(executor).segmentsCovering(LOG_ID, H0, 1, 80);
      }

      // then
      assertThat(covering).map(List::size).contains(8);
    }

    @Test
    @Timeout(30)
    void shouldProbeOnCallingThreadWhenExecutorNeverRunsProbes() {
      // given
      putRoot(memory, H0);
      for (int i = 0; i < 12; i++) {
        put(store, H0, entries(1 + i * 10, 1 + i * 10, 10, 0));
      }

      // when
      final var covering = view(task -> {}).segmentsCovering(LOG_ID, H0, 1, 120);

      // then
      assertThat(covering).map(List::size).contains(12);
    }

    @Test
    void shouldCancelRunningProbesWhenInterrupted() throws Exception {
      // given - tail reads block until interrupted
      putRoot(memory, H0);
      for (int i = 0; i < 4; i++) {
        put(store, H0, entries(1 + i * 10, 1 + i * 10, 10, 0));
      }
      final var interruptedReads = new CountDownLatch(4);
      final var blocked = new CountDownLatch(4);
      store.beforeGetRange(
          () -> {
            blocked.countDown();
            try {
              new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
              interruptedReads.countDown();
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
          });
      final var failure = new AtomicReference<Throwable>();
      final var caller =
          Thread.startVirtualThread(
              () -> {
                try {
                  view().segmentsCovering(LOG_ID, H0, 1, 40);
                } catch (final RuntimeException e) {
                  failure.set(e);
                }
              });
      assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();

      // when
      caller.interrupt();
      caller.join();

      // then
      assertThat(failure.get()).isInstanceOf(BackupLogException.class);
      assertThat(interruptedReads.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private static void awaitOrFail(final CountDownLatch latch) {
      try {
        if (!latch.await(10, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Expected tail reads to run concurrently");
        }
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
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
    void shouldProbeEachObjectOnlyOnceAcrossGapsBeforeTheAnchor() {
      // given
      putEveryTenEntriesExcept(100, 10, 30, 50);

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 65, 100);

      // then - seven objects in four pages
      assertThat(position).hasValue(100);
      assertThat(store.listCalls()).isEqualTo(4);
      assertThat(store.getRangesByKey().values()).hasSize(7).containsOnly(1);
    }

    @Test
    void shouldNotRelistWhenTheEarliestUncachedStartProvesAGap() {
      // given - the run ends at the anchor, before the first uncached segment
      putSiblings(SegmentListing.MAX_CACHED_PROBES);
      final var later = put(memory, H0, entries(15, 15, 1, 0));

      // when
      final var position = view(Runnable::run, 1_000).contiguousPositionFrom(LOG_ID, H0, 1, 5, 15);

      // then
      assertThat(position).isEmpty();
      assertThat(store.getRangesByKey().get(later)).isEqualTo(1);
    }

    @Test
    void shouldRelistWhenOnlyAnUncachedRollupCanContinueTheRun() {
      // given - siblings fill the cache; the rollup starts before the last cached object
      putSiblings(SegmentListing.MAX_CACHED_PROBES - 1);
      put(memory, H0, entries(15, 15, 1, 0));
      final var rollup = put(memory, H0, entries(6, 6, 15, 0));

      // when
      final var position = view(Runnable::run, 1_000).contiguousPositionFrom(LOG_ID, H0, 1, 5, 20);

      // then
      assertThat(position).hasValue(20);
      assertThat(store.getRangesByKey().get(rollup)).isEqualTo(2);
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
      put(memory, H0, log.subList(0, 10));
      put(memory, H0, log.subList(10, 30));

      // when / then
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 100, 130)).isEmpty();
    }

    @Test
    void shouldReachTheLastRecordBeforeMissingRecordPositionsAfterTheAnchor() {
      // given - the records of entries 101 to 150 start at position 111
      put(memory, H0, entries(1, 1, 100, 0));
      put(memory, H0, entries(101, 111, 50, 0));

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 50, 150);

      // then
      assertThat(position).hasValue(100);
    }

    @Test
    void shouldPassMissingRecordPositionsBeforeTheAnchor() {
      // given - the records of entries 11 to 60 start at position 21
      put(memory, H0, entries(1, 1, 10, 0));
      put(memory, H0, entries(11, 21, 50, 0));

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 30, 60);

      // then
      assertThat(position).hasValue(70);
    }

    @Test
    void shouldNotReachPastAnAnchorWhoseRecordPositionIsMissing() {
      // given - the records of entries 11 to 60 start at position 41, past the anchor at 30
      put(memory, H0, entries(1, 1, 10, 0));
      put(memory, H0, entries(11, 41, 50, 0));

      // when / then
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 30, 60)).isEmpty();
    }

    @Test
    void shouldReachPastObjectsWithoutRecordsBetweenConsecutivePositions() {
      // given - entries 101 to 110 hold no records, and the records continue at position 101
      put(memory, H0, entries(1, 1, 100, 0));
      put(memory, H0, recordless(101, 110));
      put(memory, H0, entries(111, 101, 40, 0));

      // when
      final var position = view().contiguousPositionFrom(LOG_ID, H0, 1, 50, 150);

      // then
      assertThat(position).hasValue(140);
    }

    @Test
    void shouldFailWhenNoValidObjectReplacesInvalidOneAtGap() {
      // given - only an object of another log holds entries 31 to 40
      final var log = entries(1, 1, 60, 0);
      for (int from = 0; from < 60; from += 10) {
        if (from == 30) {
          memory.put(
              new BackupSegmentKey(LOG_ID, H0, 40, "000000000000").key(),
              TestBackupLog.segment(
                  new LogId("cluster", "tenant", 2),
                  H0,
                  log.subList(30, 40),
                  BackupSegmentWriter.Options.DEFAULT));
        } else {
          put(memory, H0, log.subList(from, from + 10));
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
          put(memory, H0, log.subList(from, from + 10));
        }
      }
    }
  }

  /**
   * Both contiguity walks through objects that hold some of the same entries. They read footers
   * only, however the objects overlap.
   */
  @Nested
  final class OverlappingObjects {

    @BeforeEach
    void setUp() {
      putRoot(memory, H0);
    }

    @AfterEach
    void shouldHaveReadNoBody() {
      assertThat(store.partialReads()).isZero();
      assertThat(store.bodyReads()).isZero();
    }

    @Test
    void shouldContinueThroughUploadsResumedFromAnOlderIndex() {
      // given - after a failover, entries 3 and 4 were uploaded again together with entry 5
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log.subList(0, 2));
      put(memory, H0, log.subList(2, 4));
      put(memory, H0, log.subList(2, 5));
      put(memory, H0, log.subList(5, 10));

      // when / then
      assertReaches(2, 10, 10);
    }

    @Test
    void shouldContinueThroughRollupMixedWithObjectsItReplaces() {
      // given - some objects a rollup of [1, 90] replaced are still listed, and an object resumed
      // from an older index overlaps the rollup's end
      final var log = entries(1, 1, 120, 0);
      put(memory, H0, log.subList(50, 60));
      put(memory, H0, log.subList(60, 80));
      put(memory, H0, log.subList(0, 90));
      put(memory, H0, log.subList(85, 100));
      put(memory, H0, log.subList(100, 120));

      // when / then - for each position, the walks start in and pass different objects
      for (final long position : List.of(1L, 55L, 79L, 88L, 95L)) {
        assertReaches(position, 120, 120);
      }
    }

    @Test
    void shouldContinueWhenAnEarlierWindowEndsWithAnObjectHoldingLaterOnes() {
      // given - the walk back finds [9, 10] and [7, 8] before the rollup, which holds [7, 8] too
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log.subList(6, 8));
      put(memory, H0, log.subList(0, 9));
      put(memory, H0, log.subList(8, 10));

      // when / then
      assertReaches(2, 10, 10);
    }

    @Test
    void shouldNotNeedTheBodyOfAnObjectHoldingAllOfTheOneBefore() {
      // given - only the body of [7, 8] is damaged, which streaming does not read, as it reads the
      // rollup instead
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log.subList(6, 7));
      final var damaged = put(memory, H0, log.subList(6, 8));
      final var bytes = memory.get(damaged).orElseThrow();
      bytes[20] ^= 0x01;
      memory.put(damaged, bytes);
      put(memory, H0, log.subList(8, 10), FIRST);
      put(memory, H0, log, LAST);

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, 10, 7)).isTrue();
      final List<BackupSegmentEntry> streamed = new ArrayList<>();
      new BackupLogView(memory).streamIndexRange(LOG_ID, H0, 1, 10, collectInto(streamed));
      assertThat(streamed).containsExactlyElementsOf(log);
    }

    @Test
    void shouldStopAtAMissingEntryAfterAnOverlap() {
      // given - entry 6 was never uploaded
      final var log = entries(1, 1, 10, 0);
      put(memory, H0, log.subList(0, 4));
      put(memory, H0, log.subList(2, 5));
      put(memory, H0, log.subList(6, 10));

      // when / then
      assertStopsAt(2, 10, 5);
    }

    @ParameterizedTest(name = "position {0} after {1} recordless entries both objects hold")
    @CsvSource({"7, 0", "5, 0", "7, 1", "5, 1"})
    void shouldStopWherePositionsDoNotContinueAfterAnOverlap(
        final int position, final int recordless) {
      // given - every entry is uploaded, but position 6 is skipped, or position 5 repeated
      final var log = new ArrayList<>(entries(1, 1, 5, 0));
      log.addAll(recordless(6, 5 + recordless));
      final int next = log.size() + 1;
      put(memory, H0, log.subList(0, 4));
      put(memory, H0, log.subList(2, log.size()));
      if (recordless > 0) {
        put(memory, H0, recordless(6, 5 + recordless));
      }
      put(memory, H0, entries(next, position, 5, 0));

      // when / then
      assertStopsAt(2, next + 4, 5);
    }

    @Test
    void shouldStopAtAnOverlappingObjectEndingBeforeThePositionReached() {
      // given - the footers tell that the objects contradict each other
      put(memory, H0, entries(1, 1, 4, 0));
      put(memory, H0, entries(3, 1, 3, 0));

      // when / then
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 2, 5)).hasValue(4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldNotTakeARepeatedPositionForTheAnchor(final boolean gap) {
      // given - an entry after the anchor at position 2, or after a gap following it, repeats it
      final int next = gap ? 4 : 3;
      final var log = entries(next, 2, 9, 0);
      put(memory, H0, entries(1, 1, 2, 0));
      put(memory, H0, log.subList(0, 2));
      put(memory, H0, log.subList(1, 3));
      put(memory, H0, log.subList(3, 9));

      // when / then
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, next + 8, 2)).isFalse();
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, 2, next + 8)).isEmpty();
    }

    @Test
    void shouldPassARepeatedPositionBeforeTheAnchor() {
      // given - entry 3 repeats position 2, but the anchor at position 4 follows at entry 5
      put(memory, H0, entries(1, 1, 2, 0));
      put(memory, H0, entries(3, 2, 2, 0));
      put(memory, H0, entries(5, 4, 4, 0));
      put(memory, H0, entries(9, 8, 8, 0));

      // when / then
      assertReaches(4, 16, 15);
    }

    private void assertReaches(
        final long position, final long maxIndex, final long expectedPosition) {
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, maxIndex, position)).isTrue();
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, position, maxIndex))
          .hasValue(expectedPosition);
    }

    private void assertStopsAt(
        final long position, final long maxIndex, final long expectedPosition) {
      assertThat(view().hasContiguousCoverageBackTo(LOG_ID, H0, 1, maxIndex, position)).isFalse();
      assertThat(view().contiguousPositionFrom(LOG_ID, H0, 1, position, maxIndex))
          .hasValue(expectedPosition);
    }
  }

  /** Records reads of the backing store and injects failures or pauses into them. */
  private static final class RecordingStore extends ForwardingObjectStore {

    private final Map<String, AtomicInteger> getRanges = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> bodyReads = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> getRangeFailures = new ConcurrentHashMap<>();
    private final Map<String, BodyFailure> bodyFailures = new ConcurrentHashMap<>();
    private final List<String> listCursors = new CopyOnWriteArrayList<>();
    private final AtomicInteger listCalls = new AtomicInteger();
    private final AtomicInteger partialReads = new AtomicInteger();
    private volatile Runnable beforeGetRange = () -> {};

    private RecordingStore(final ObjectStore delegate) {
      super(delegate);
    }

    Map<String, Integer> getRangesByKey() {
      final Map<String, Integer> counts = new ConcurrentHashMap<>();
      getRanges.forEach((key, count) -> counts.put(key, count.get()));
      return counts;
    }

    int bodyReads() {
      return bodyReads.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    int bodyReads(final String key) {
      return bodyReads.getOrDefault(key, new AtomicInteger()).get();
    }

    List<String> listCursors() {
      return List.copyOf(listCursors);
    }

    /** Range reads ending before the footer, which every read of an object's tail includes. */
    int partialReads() {
      return partialReads.get();
    }

    int listCalls() {
      return listCalls.get();
    }

    void beforeGetRange(final Runnable hook) {
      beforeGetRange = hook;
    }

    void failGetRanges(final String key, final int times) {
      getRangeFailures.put(key, new AtomicInteger(times));
    }

    void failBodyReadsAfterBytes(final String key, final int times, final long bytes) {
      bodyFailures.put(key, new BodyFailure(new AtomicInteger(times), bytes));
    }

    @Override
    public Optional<byte[]> get(final String key) {
      throw new AssertionError("Unexpected unbounded read of " + key);
    }

    @Override
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      if (key.endsWith(".json")) {
        assertThat(offset).isZero();
        assertThat(length).isEqualTo(ManifestCodec.MAX_JSON_BYTES + 1);
        return super.getRange(key, offset, length);
      }
      getRanges.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
      beforeGetRange.run();
      if (offset + length < super.get(key).map(bytes -> bytes.length).orElse(0)) {
        partialReads.incrementAndGet();
      }
      final var failures = getRangeFailures.get(key);
      if (failures != null && failures.getAndDecrement() > 0) {
        throw new IllegalStateException("503 Service Unavailable");
      }
      return super.getRange(key, offset, length);
    }

    @Override
    public Optional<InputStream> openRange(final String key, final long offset, final long length) {
      bodyReads.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
      final var body = super.openRange(key, offset, length);
      final var failure = bodyFailures.get(key);
      if (body.isEmpty() || failure == null || failure.times().getAndDecrement() <= 0) {
        return body;
      }
      return Optional.of(new FailingAfterBytes(body.get(), failure.bytes()));
    }

    @Override
    public List<StoredObject> list(
        final String prefix, final @Nullable String startAfter, final int limit) {
      listCalls.incrementAndGet();
      if (startAfter != null) {
        listCursors.add(startAfter);
      }
      return super.list(prefix, startAfter, limit);
    }

    private record BodyFailure(AtomicInteger times, long bytes) {}
  }

  /** Fails like a reset connection once {@code limit} bytes were read. */
  private static final class FailingAfterBytes extends FilterInputStream {

    private long remaining;

    private FailingAfterBytes(final InputStream in, final long limit) {
      super(in);
      remaining = limit;
    }

    @Override
    public int read() throws IOException {
      requireRemaining();
      remaining--;
      return super.read();
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      requireRemaining();
      final int read = super.read(b, off, (int) Math.min(len, remaining));
      remaining -= Math.max(read, 0);
      return read;
    }

    private void requireRemaining() throws IOException {
      if (remaining <= 0) {
        throw new IOException("Connection reset");
      }
    }
  }
}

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
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class BackupLogViewTest {

  private static final UUID H0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final UUID H1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID H2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
  private static final String FIRST = "000000000000";
  private static final String LAST = "ffffffffffff";

  private final InMemoryObjectStore memory = new InMemoryObjectStore();
  private final RecordingStore store = new RecordingStore(memory);
  private final List<Duration> sleeps = new CopyOnWriteArrayList<>();

  private BackupLogView view() {
    return view(Thread::startVirtualThread);
  }

  private BackupLogView view(final Executor tailExecutor) {
    return new BackupLogView(store, 2, tailExecutor, sleeps::add);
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

  private String putCorrupt(final UUID historyId, final long lastIndex, final String rand) {
    final var key = new BackupSegmentKey(LOG_ID, historyId, lastIndex, rand).key();
    memory.put(key, new byte[256]);
    return key;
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
    void shouldFailOnMissingHistoryManifest() {
      // given
      putFork(memory, H1, H0, 100);

      // when / then
      assertThatThrownBy(() -> view().resolveLineage(LOG_ID, H1, 200))
          .isInstanceOf(BackupLogException.class)
          .hasMessageContaining("Missing history manifest for history " + H0);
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
          .isInstanceOf(BackupLogException.class)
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
          .isInstanceOf(BackupLogException.class)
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

  /** Records reads of the backing store and injects failures or pauses into them. */
  private static final class RecordingStore extends ForwardingObjectStore {

    private final Map<String, AtomicInteger> getRanges = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> bodyReads = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> getRangeFailures = new ConcurrentHashMap<>();
    private final Map<String, BodyFailure> bodyFailures = new ConcurrentHashMap<>();
    private final List<String> listCursors = new CopyOnWriteArrayList<>();
    private volatile Runnable beforeGetRange = () -> {};

    private RecordingStore(final ObjectStore delegate) {
      super(delegate);
    }

    Map<String, Integer> getRangesByKey() {
      final Map<String, Integer> counts = new ConcurrentHashMap<>();
      getRanges.forEach((key, count) -> counts.put(key, count.get()));
      return counts;
    }

    int bodyReads(final String key) {
      return bodyReads.getOrDefault(key, new AtomicInteger()).get();
    }

    List<String> listCursors() {
      return List.copyOf(listCursors);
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
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      getRanges.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
      beforeGetRange.run();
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

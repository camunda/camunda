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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.IndexRange;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * Compares {@link BackupLogView} against a model of randomly uploaded logs: one journal split into
 * objects with gaps, overlapping and duplicate valid copies, and corrupt objects, listed with
 * random page sizes and probed on a direct or a parallel executor.
 */
final class BackupLogViewPropertyTest {

  private static final UUID HISTORY = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final int[] PAGE_SIZES = {1, 2, 3, 1_000};
  private static final Executor[] EXECUTORS = {Runnable::run, Thread::startVirtualThread};

  @Property(tries = 100)
  void shouldCoverAndStreamExactlyWhatValidObjectsHold(@ForAll final long seed) {
    // given
    final var random = new Random(seed);
    final var store = new InMemoryObjectStore();
    TestBackupLog.putRoot(store, HISTORY);
    final var journal = journal(random);
    final var valid = upload(random, store, journal);
    final var view =
        new BackupLogView(
            store,
            PAGE_SIZES[random.nextInt(PAGE_SIZES.length)],
            EXECUTORS[random.nextInt(EXECUTORS.length)],
            ignored -> {});

    for (int query = 0; query < 4; query++) {
      final long from = 1 + random.nextInt(journal.size());
      final long to = from + random.nextInt(journal.size() - (int) from + 1);
      final boolean covered = LongStream.rangeClosed(from, to).allMatch(i -> holds(valid, i));

      // when
      final var covering = view.segmentsCovering(LOG_ID, HISTORY, from, to);

      // then
      assertThat(covering.isPresent()).isEqualTo(covered);
      covering.ifPresent(segments -> assertChained(segments, valid, from, to));
      final List<BackupSegmentEntry> streamed = new ArrayList<>();
      if (covered) {
        view.streamIndexRange(LOG_ID, HISTORY, from, to, collectInto(streamed));
        assertThat(streamed).containsExactlyElementsOf(journal.subList((int) from - 1, (int) to));
      } else {
        assertThatThrownBy(
                () -> view.streamIndexRange(LOG_ID, HISTORY, from, to, collectInto(streamed)))
            .isInstanceOf(BackupLogException.class)
            .hasMessageContaining("Missing entry");
      }
    }
  }

  @Property(tries = 300)
  void shouldFindContiguousExactlyWhatStreams(@ForAll final long seed) {
    // given - overlapping objects of a journal that may skip or repeat record positions once
    final var random = new Random(seed);
    final var store = new InMemoryObjectStore();
    final var bodyReads = new AtomicInteger();
    TestBackupLog.putRoot(store, HISTORY);
    final int length = 5 + random.nextInt(25);
    final int skipBefore = random.nextInt(3) == 0 ? 2 + random.nextInt(length - 1) : length + 1;
    final boolean repeats = random.nextBoolean();
    long repeatedFrom = Long.MAX_VALUE;
    final List<BackupSegmentEntry> journal = new ArrayList<>();
    final long[] lastPositions = new long[length + 1];
    long position = 1;
    for (int index = 1; index <= length; index++) {
      if (index == skipBefore) {
        position += repeats ? -1 - random.nextInt((int) Math.min(5, position - 1)) : 2;
        repeatedFrom = repeats ? position : Long.MAX_VALUE;
      }
      final int records = index == 1 || index == skipBefore ? 1 : random.nextInt(4);
      journal.add(TestBackupLog.entry(index, position, records, 0, 8));
      position += records;
      lastPositions[index] = position - 1;
    }
    for (int first = 1; first <= length; ) {
      final int last = lastInObject(random, first, length, skipBefore, repeats, lastPositions);
      if (random.nextInt(8) > 0) {
        putInFrames(random, store, journal.subList(first - 1, last));
      }
      first = last + 1;
    }
    for (int extra = random.nextInt(6); extra > 0; extra--) {
      final int first = 1 + random.nextInt(length);
      final int last = lastInObject(random, first, length, skipBefore, repeats, lastPositions);
      putInFrames(random, store, journal.subList(first - 1, last));
    }
    final var view =
        new BackupLogView(
            countingBodyReads(store, bodyReads),
            PAGE_SIZES[random.nextInt(PAGE_SIZES.length)],
            EXECUTORS[random.nextInt(EXECUTORS.length)],
            ignored -> {});
    final int anchorIndex = 1 + random.nextInt(length);
    final long anchor = lastPositions[anchorIndex];
    if (anchor >= repeatedFrom && anchor <= lastPositions[skipBefore - 1]) {
      // two entries hold the anchor, and the walks do not look for another one before the first
      // they find
      return;
    }
    final int drawnMaxIndex = anchorIndex + random.nextInt(length - anchorIndex + 1);
    // an object whose entries before the skip hold no records may also hold the ones after it, and
    // the walks judge whole objects, so do not stop between the last record and the skip
    final boolean stopsRightBeforeSkip =
        skipBefore <= length
            && drawnMaxIndex < skipBefore
            && lastPositions[drawnMaxIndex] == lastPositions[skipBefore - 1];
    final int maxIndex = stopsRightBeforeSkip ? skipBefore : drawnMaxIndex;

    // when
    final var covered = view.hasContiguousCoverageBackTo(LOG_ID, HISTORY, 1, maxIndex, anchor);
    final var reached = view.contiguousPositionFrom(LOG_ID, HISTORY, 1, anchor, maxIndex);

    // then - bodies are never read
    assertThat(bodyReads).hasValue(0);

    // and streaming from the entry holding the anchor tells what is contiguous
    final int from =
        IntStream.rangeClosed(1, anchorIndex)
            .filter(index -> lastPositions[index] == anchor)
            .findFirst()
            .orElseThrow();
    final List<BackupSegmentEntry> streamed = new ArrayList<>();
    boolean complete = true;
    try {
      view.streamIndexRange(LOG_ID, HISTORY, from, maxIndex, collectInto(streamed));
    } catch (final BackupLogException e) {
      complete = false;
    }
    assertThat(streamed)
        .containsExactlyElementsOf(journal.subList(from - 1, from - 1 + streamed.size()));
    final long lastStreamed = lastPositions[from - 1 + streamed.size()];
    // the object holding maxIndex may hold later records too
    assertThat(reached.orElse(anchor)).isGreaterThanOrEqualTo(lastStreamed);
    assertThat(complete || reached.orElse(anchor) == Math.max(anchor, lastStreamed)).isTrue();
    assertThat(covered).isEqualTo(complete);
  }

  /** Counts opened streams, and range reads ending before the footer, unlike those of a tail. */
  private static ObjectStore countingBodyReads(
      final InMemoryObjectStore store, final AtomicInteger bodyReads) {
    return new ForwardingObjectStore(store) {
      @Override
      public Optional<byte[]> getRange(final String key, final long offset, final int length) {
        if (offset + length < store.get(key).orElseThrow().length) {
          bodyReads.incrementAndGet();
        }
        return super.getRange(key, offset, length);
      }

      @Override
      public Optional<InputStream> openRange(
          final String key, final long offset, final long length) {
        bodyReads.incrementAndGet();
        return super.openRange(key, offset, length);
      }
    };
  }

  /**
   * The last index of an object from {@code first} on, whose records cannot span skipped positions.
   */
  private static int lastInObject(
      final Random random,
      final int first,
      final int length,
      final int skipBefore,
      final boolean repeats,
      final long[] lastPositions) {
    // up to a rollup of the whole journal
    final int last = Math.min(length, first + random.nextInt(random.nextInt(4) == 0 ? length : 8));
    // an object that also holds entries without records before repeated positions looks in footers
    // as if it shared the repeated ones, which no broker writes and the walks do not notice
    final boolean endsBeforeSkip =
        first < skipBefore && (repeats || lastPositions[first - 1] < lastPositions[skipBefore - 1]);
    return endsBeforeSkip ? Math.min(last, skipBefore - 1) : last;
  }

  private static void putInFrames(
      final Random random,
      final InMemoryObjectStore store,
      final List<BackupSegmentEntry> entries) {
    final var options =
        BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1 + random.nextInt(1_000));
    store.put(
        BackupSegmentKey.random(LOG_ID, HISTORY, entries.getLast().index()).key(),
        TestBackupLog.segment(LOG_ID, HISTORY, entries, options));
  }

  private static List<BackupSegmentEntry> journal(final Random random) {
    final List<BackupSegmentEntry> journal = new ArrayList<>();
    long position = 1;
    for (long index = 1, length = 5 + random.nextInt(40); index <= length; index++) {
      final int records = random.nextInt(4);
      journal.add(TestBackupLog.entry(index, position, records, 0, 8));
      position += records;
    }
    return journal;
  }

  /**
   * Uploads consecutive chunks of {@code journal}, dropping some to leave gaps, plus overlapping
   * valid copies and corrupt objects, and returns the index ranges of the valid objects.
   */
  private static List<IndexRange> upload(
      final Random random,
      final InMemoryObjectStore store,
      final List<BackupSegmentEntry> journal) {
    final List<IndexRange> valid = new ArrayList<>();
    for (int first = 1; first <= journal.size(); ) {
      final int last = Math.min(journal.size(), first + random.nextInt(8));
      if (random.nextInt(6) > 0) {
        putValid(store, journal, first, last, valid);
      }
      first = last + 1;
    }
    for (int extra = random.nextInt(4); extra > 0; extra--) {
      final int first = 1 + random.nextInt(journal.size());
      final int last = first + random.nextInt(journal.size() - first + 1);
      if (random.nextBoolean()) {
        putValid(store, journal, first, last, valid);
      } else {
        final var key = BackupSegmentKey.random(LOG_ID, HISTORY, last).key();
        store.put(key, new byte[1 + random.nextInt(200)]);
      }
    }
    return valid;
  }

  private static void putValid(
      final InMemoryObjectStore store,
      final List<BackupSegmentEntry> journal,
      final int first,
      final int last,
      final List<IndexRange> valid) {
    TestBackupLog.put(store, HISTORY, journal.subList(first - 1, last));
    valid.add(new IndexRange(first, last));
  }

  private static boolean holds(final List<IndexRange> valid, final long index) {
    return valid.stream().anyMatch(range -> range.first() <= index && index <= range.last());
  }

  private static void assertChained(
      final List<UploadedSegment> segments,
      final List<IndexRange> valid,
      final long from,
      final long to) {
    long next = from;
    for (final var segment : segments) {
      final var indices = segment.footer().indices();
      assertThat(valid).contains(indices);
      assertThat(indices.first()).isLessThanOrEqualTo(next);
      assertThat(indices.last()).isGreaterThanOrEqualTo(next);
      next = indices.last() + 1;
    }
    assertThat(next).isGreaterThan(to);
  }
}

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

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.IndexRange;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executor;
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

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
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.log.format.RaftEntryReader;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * Streams randomly generated backup logs and compares the result with the reference journal they
 * were generated from. Each log has a chain of forks, including empty forks and ancestors whose
 * uploaded entries continue past the fork, split into broker segments with stale overlapping
 * copies, rollups replacing some of them, broker segments deleted before or while they are read,
 * stray files, and snapshots.
 */
final class BackupLogViewPropertyTest {

  private static final int[] PAGE_SIZES = {1, 2, 3, 1_000};

  @Property(tries = 60)
  void shouldReconstructReferenceJournalAtEveryRestorePoint(@ForAll final long seed) {
    // given
    final var random = new Random(seed);
    final var memory = new InMemoryObjectStore();
    final var store = new DeletingStore(memory);
    final var log = GeneratedLog.generate(random, memory, store);
    final var view =
        new BackupLogView(
            store, PAGE_SIZES[random.nextInt(PAGE_SIZES.length)], Runnable::run, ignored -> {});
    final var journal = log.journal();
    final long lastIndex = journal.getLast().index();

    for (int restore = 0; restore < 4; restore++) {
      // when
      final long from = 1 + random.nextInt((int) lastIndex);
      final long to = from + random.nextInt((int) (lastIndex - from + 1));
      final List<BackupSegmentEntry> range = new ArrayList<>();
      view.streamIndexRange(LOG_ID, log.target(), from, to, collectInto(range));

      // then
      assertThat(range).containsExactlyElementsOf(journal.subList((int) from - 1, (int) to));

      final var withRecords =
          journal.stream().filter(entry -> entry.asqn() >= 0 && entry.index() >= from).toList();
      if (!withRecords.isEmpty()) {
        // when
        final var targetEntry = withRecords.get(random.nextInt(withRecords.size()));
        final long position =
            targetEntry.asqn() + random.nextInt(log.recordCount(targetEntry.index()));
        final List<BackupSegmentEntry> untilPosition = new ArrayList<>();
        if (position == lastPosition(targetEntry)) {
          view.streamUntilPosition(
              LOG_ID, log.target(), from, position, collectInto(untilPosition));

          // then
          assertThat(untilPosition)
              .containsExactlyElementsOf(
                  journal.subList((int) from - 1, (int) targetEntry.index()));
        } else {
          // then a position followed by later records of its entry is no restore point
          assertThatThrownBy(
                  () ->
                      view.streamUntilPosition(
                          LOG_ID, log.target(), from, position, collectInto(untilPosition)))
              .isInstanceOf(BackupLogException.class)
              .hasMessageContaining("to end an entry");
        }
      }

      // when
      final long checkpointPosition = 1 + random.nextInt((int) log.lastPosition() + 1);
      final var snapshot = view.selectSnapshot(LOG_ID, log.target(), checkpointPosition);

      // then
      assertThat(snapshot.map(SnapshotManifest::snapshotId))
          .isEqualTo(log.expectedSnapshot(checkpointPosition));
    }
  }

  private static long lastPosition(final BackupSegmentEntry entry) {
    return entry.asqn() < 0 ? 0 : entry.asqn() + countRecords(entry) - 1;
  }

  private static int countRecords(final BackupSegmentEntry entry) {
    int count = 0;
    final var records = new RaftEntryReader().readRecords(entry.data());
    while (records.next() != null) {
      count++;
    }
    return count;
  }

  /**
   * One generated log: a chain of histories where history {@code j} forks from history {@code j -
   * 1} after index {@code forkIndex[j]} and holds entries up to {@code endIndex[j]}, possibly past
   * its child's fork.
   */
  private record GeneratedLog(
      List<UUID> histories,
      long[] forkIndex,
      long[] forkPosition,
      List<BackupSegmentEntry> journal,
      List<Integer> recordCounts,
      List<GeneratedSnapshot> snapshots) {

    UUID target() {
      return histories.getLast();
    }

    int recordCount(final long index) {
      return recordCounts.get((int) index - 1);
    }

    long lastPosition() {
      return journal.stream().mapToLong(BackupLogViewPropertyTest::lastPosition).max().orElse(0);
    }

    Optional<String> expectedSnapshot(final long checkpointPosition) {
      return snapshots.stream()
          .filter(snapshot -> snapshot.processedPosition() < checkpointPosition)
          .filter(this::isOnLineage)
          .max(Comparator.comparingLong(GeneratedSnapshot::index))
          .map(GeneratedSnapshot::snapshotId);
    }

    /**
     * Membership derived from the generated fork chain: history {@code h} spans {@code
     * [forkIndex[h], forkIndex[h + 1]]}, and untagged snapshots belong to the root's span. The
     * snapshot's state must not reach past the fork position of any later history.
     */
    private boolean isOnLineage(final GeneratedSnapshot snapshot) {
      final int history = Math.max(snapshot.history(), 0);
      final long from = snapshot.history() < 0 ? 0 : forkIndex[history];
      final long through = history + 1 < histories.size() ? forkIndex[history + 1] : Long.MAX_VALUE;
      for (int later = history + 1; later < histories.size(); later++) {
        if (snapshot.processedPosition() > forkPosition[later]) {
          return false;
        }
      }
      return from <= snapshot.index() && snapshot.index() <= through;
    }

    static GeneratedLog generate(
        final Random random, final InMemoryObjectStore memory, final DeletingStore store) {
      final int historyCount = 1 + random.nextInt(4);
      final List<UUID> histories = new ArrayList<>();
      final long[] forkIndex = new long[historyCount];
      final long[] forkPosition = new long[historyCount];
      final long[] endIndex = new long[historyCount];
      final List<List<BackupSegmentEntry>> uploaded = new ArrayList<>();
      final List<BackupSegmentEntry> lineage = new ArrayList<>();
      final List<Integer> lineageRecordCounts = new ArrayList<>();

      for (int j = 0; j < historyCount; j++) {
        final var historyId = new UUID(0x0196_0000_0000_7000L, 0x8000_0000_0000_0000L | j);
        histories.add(historyId);
        if (j == 0) {
          TestBackupLog.putRoot(memory, historyId);
        } else {
          forkIndex[j] =
              forkIndex[j - 1] + random.nextInt((int) (endIndex[j - 1] - forkIndex[j - 1]) + 1);
          // the lineage continues from the fork; the parent's later entries are discarded
          while (!lineage.isEmpty() && lineage.getLast().index() > forkIndex[j]) {
            lineage.removeLast();
            lineageRecordCounts.removeLast();
          }
          forkPosition[j] =
              lineage.stream().mapToLong(BackupLogViewPropertyTest::lastPosition).max().orElse(0);
          TestBackupLog.putFork(
              memory, historyId, histories.get(j - 1), forkIndex[j], forkPosition[j]);
        }
        final boolean last = j == historyCount - 1;
        final int length = random.nextInt(25) + (last && forkIndex[j] == 0 ? 1 : 0);
        endIndex[j] = forkIndex[j] + length;
        long position =
            lineage.stream().mapToLong(BackupLogViewPropertyTest::lastPosition).max().orElse(0) + 1;
        final List<BackupSegmentEntry> own = new ArrayList<>();
        for (long index = forkIndex[j] + 1; index <= endIndex[j]; index++) {
          final int records = random.nextInt(4);
          final var entry = TestBackupLog.entry(index, position, records, j, 8);
          own.add(entry);
          lineage.add(entry);
          lineageRecordCounts.add(records);
          position += records;
        }
        uploaded.add(own);
        upload(random, memory, store, historyId, own);
      }

      final List<GeneratedSnapshot> snapshots = new ArrayList<>();
      final List<Long> usedIndices = new ArrayList<>();
      for (int s = random.nextInt(5); s > 0; s--) {
        final int history = random.nextInt(historyCount + 1) - 1;
        final long index = random.nextInt((int) endIndex[historyCount - 1] + 2);
        if (usedIndices.contains(index)) {
          continue;
        }
        usedIndices.add(index);
        final long processed = random.nextInt((int) Math.max(1, index) * 3 + 1);
        final var snapshotId = "%d-1-%d-%d".formatted(index, processed, history + 1);
        TestBackupLog.putSnapshot(
            memory,
            snapshotId,
            index,
            processed,
            history < 0 ? Optional.empty() : Optional.of(histories.get(history)));
        snapshots.add(new GeneratedSnapshot(snapshotId, history, index, processed));
      }
      return new GeneratedLog(
          histories, forkIndex, forkPosition, lineage, lineageRecordCounts, snapshots);
    }

    /**
     * Uploads {@code entries} as consecutive broker segments plus stale overlapping copies and
     * rollups; broker segments covered by a rollup may be deleted before or while they are read.
     */
    private static void upload(
        final Random random,
        final InMemoryObjectStore memory,
        final DeletingStore store,
        final UUID historyId,
        final List<BackupSegmentEntry> entries) {
      final var prefix = LOG_ID.segmentsPrefix(historyId);
      memory.put(prefix + "notes.seg", new byte[] {1});
      memory.put(prefix + "00000000000000000003-zzzzzzzzzzzz.seg", new byte[] {1});
      if (entries.isEmpty()) {
        return;
      }
      final List<List<BackupSegmentEntry>> chunks = new ArrayList<>();
      final List<String> chunkKeys = new ArrayList<>();
      for (int from = 0; from < entries.size(); ) {
        final int to = Math.min(entries.size(), from + 1 + random.nextInt(6));
        final var chunk = entries.subList(from, to);
        chunks.add(chunk);
        chunkKeys.add(TestBackupLog.put(memory, historyId, chunk, BackupSegmentLevel.BROKER));
        from = to;
      }
      for (int copies = random.nextInt(3); copies > 0; copies--) {
        final int from = random.nextInt(entries.size());
        final int to = from + 1 + random.nextInt(entries.size() - from);
        TestBackupLog.put(memory, historyId, entries.subList(from, to), BackupSegmentLevel.BROKER);
      }
      for (int rollups = random.nextInt(3); rollups > 0; rollups--) {
        final int first = random.nextInt(chunks.size());
        final int last = first + random.nextInt(chunks.size() - first);
        final var covered = new ArrayList<BackupSegmentEntry>();
        for (int c = first; c <= last; c++) {
          covered.addAll(chunks.get(c));
        }
        TestBackupLog.put(memory, historyId, covered, BackupSegmentLevel.ROLLUP);
        for (int c = first; c <= last; c++) {
          switch (random.nextInt(3)) {
            case 0 -> memory.delete(chunkKeys.get(c));
            case 1 -> store.deleteOnOpen(chunkKeys.get(c));
            default -> {}
          }
        }
      }
    }
  }

  private record GeneratedSnapshot(
      String snapshotId, int history, long index, long processedPosition) {}

  /** Deletes chosen objects when they are opened for streaming, as a concurrent rollup would. */
  private static final class DeletingStore extends ForwardingObjectStore {

    private final Set<String> deleteOnOpen = ConcurrentHashMap.newKeySet();

    private DeletingStore(final InMemoryObjectStore delegate) {
      super(delegate);
    }

    void deleteOnOpen(final String key) {
      deleteOnOpen.add(key);
    }

    @Override
    public Optional<InputStream> openRange(final String key, final long offset, final long length) {
      if (deleteOnOpen.remove(key)) {
        delete(key);
      }
      return super.openRange(key, offset, length);
    }
  }
}

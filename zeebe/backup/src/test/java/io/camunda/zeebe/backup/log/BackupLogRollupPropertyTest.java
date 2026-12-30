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

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

final class BackupLogRollupPropertyTest {

  @Property(tries = 60)
  void shouldRestoreSameJournalFromRollups(@ForAll final long seed) throws IOException {
    // given
    final var random = new Random(seed);
    final var source = new InMemoryObjectStore();
    final var parent = UUID.randomUUID();
    final var child = UUID.randomUUID();
    final int fork = random.nextInt(2, 20);
    final int size = fork + random.nextInt(2, 20);
    final List<BackupSegmentEntry> journal = new ArrayList<>();
    long position = 0;
    for (int index = 1; index <= size; index++) {
      final int records = index == fork || index == size ? random.nextInt(1, 4) : random.nextInt(4);
      journal.add(TestBackupLog.entry(index, position + 1, records, seed, 8));
      position += records;
      if (index == fork) {
        TestBackupLog.putFork(source, child, parent, fork, position);
      }
    }
    TestBackupLog.putRoot(source, parent);
    upload(source, parent, journal.subList(0, fork), random);
    upload(source, child, journal.subList(fork, size), random);
    final var before = source.list("", null, 1000);
    final var view = new BackupLogView(source, Runnable::run);
    final List<BackupSegmentEntry> original = new ArrayList<>();
    view.streamIndexRange(LOG_ID, child, 1, size, collectInto(original));
    assertThat(original).containsExactlyElementsOf(journal);

    // when
    final var scratch = Files.createTempDirectory("rollup-");
    try (final var compressor =
        BackupCompressor.create(
            BackupCompressionBudget.withConcurrency(1), () -> null, 1, "rollup-")) {
      final var rollup = new BackupLogRollup(source, compressor, scratch);
      for (final var stretch : view.resolveLineage(LOG_ID, child, size).stretches()) {
        assertThat(rollup.rollUp(LOG_ID, stretch, Instant.MAX)).isOne();
      }
    } finally {
      Files.delete(scratch);
    }

    // then - restoring without the broker segments yields the same journal
    final var target = new InMemoryObjectStore();
    final var after = source.list("", null, 1000);
    assertThat(after).containsAll(before).hasSize(before.size() + 2);
    for (final var object : after) {
      if (!before.contains(object) || BackupSegmentKey.tryParse(object.key()).isEmpty()) {
        target.put(object.key(), source.get(object.key()).orElseThrow());
      }
    }
    final List<BackupSegmentEntry> restored = new ArrayList<>();
    new BackupLogView(target, Runnable::run)
        .streamIndexRange(LOG_ID, child, 1, size, collectInto(restored));
    assertThat(restored).containsExactlyElementsOf(original);
  }

  private static void upload(
      final ObjectStore store,
      final UUID history,
      final List<BackupSegmentEntry> entries,
      final Random random) {
    final int split = random.nextInt(1, entries.size());
    TestBackupLog.put(store, history, entries.subList(0, split));
    TestBackupLog.put(store, history, entries.subList(split, entries.size()));
    // overlapping uploads, like those of a stale leader
    for (int i = 0; i < 5; i++) {
      final int start = random.nextInt(entries.size());
      final int end = random.nextInt(start + 1, entries.size() + 1);
      TestBackupLog.put(store, history, entries.subList(start, end));
    }
  }
}

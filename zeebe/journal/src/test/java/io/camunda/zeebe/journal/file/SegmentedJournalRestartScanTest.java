/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. Do not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.record.JournalRecordReaderUtil;
import io.camunda.zeebe.journal.record.SBESerializer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for https://github.com/camunda/camunda/issues/69499: a range of a segment file
 * that reads back as zeros, as after a lost writeback, is indistinguishable from the end of the
 * written data, so a journal can load with a hole where a flushed record used to be. Restart only
 * compared the descriptors of the segments against each other and the last flushed index; nothing
 * read the records of a rolled segment back, so the hole went unnoticed.
 */
final class SegmentedJournalRestartScanTest {

  /** Two entries per segment keep the segments small and the corruption targets predictable. */
  private static final int ENTRIES_PER_SEGMENT = 2;

  private final TestJournalFactory journalFactory =
      new TestJournalFactory("test", ENTRIES_PER_SEGMENT);

  private @TempDir Path directory;

  @Test
  void shouldFailRestartWhenAFlushedRecordOfARolledSegmentIsZeroed() throws IOException {
    // given - three rolled segments, all flushed, and a hole in the middle one: record 3 reads
    // back as zeros, like after a lost writeback, while the record after it is intact. Loading the
    // segment jumps straight to its last record, so nothing ever reads the zeroed one
    appendEntries(6);
    zeroRecord(segmentFile(2), 3, 3);

    // when / then - the journal refuses to open on a hole below the last flushed index, instead
    // of loading a log that silently skips the zeroed record
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 3");
  }

  @Test
  void shouldFailRestartWhenAFlushedRecordBeforeTheEndOfTheLastSegmentIsZeroed()
      throws IOException {
    // given - the hole is in the last segment, before its last record: the descriptors are all
    // consistent with the last flushed index, only the records are not
    appendEntries(6);
    zeroRecord(segmentFile(3), 5, 5);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 5");
  }

  @Test
  void shouldOpenRestartWhenTheZeroedRecordsWereNotFlushed() throws IOException {
    // given - the same hole, but the last flushed index is below it: the zeroed records were
    // never promised to be durable, so a restart may load the journal without them, like the
    // existing recovery of unflushed segments does
    appendEntries(6);
    zeroRecord(segmentFile(3), 5, 5);
    journalFactory.metaStore().storeLastFlushedIndex(3);

    // when / then - the journal opens; only the flushed records are verified on restart
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(4);
    }
  }

  @Test
  void shouldFailRestartWhenTheOnlyFlushedRecordOfASegmentIsZeroed() throws IOException {
    // given - the last flushed index is the first record of the last segment, and it reads back
    // as zeros: the segment's only flushed record must be verified, not skipped, because it is
    // the boundary case of the required range
    appendEntries(5);
    zeroRecord(segmentFile(3), 5, 5);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 5");
  }

  private void appendEntries(final int count) {
    final var journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    for (long asqn = 1; asqn <= count; asqn++) {
      journal.append(asqn, journalFactory.entry());
    }
    // a clean close flushes the records and persists the last flushed index
    journal.close();

    assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isEqualTo(count);
  }

  /** Opens the journal again like a restarted process does. */
  private SegmentedJournal openJournal() {
    final var restartFactory = new TestJournalFactory("test", ENTRIES_PER_SEGMENT);
    JournalCrash.copyLastFlushedIndex(journalFactory.metaStore(), restartFactory.metaStore());
    return restartFactory.journal(restartFactory.segmentsManager(directory));
  }

  private Path segmentFile(final long segmentId) {
    return directory.resolve("data").resolve("journal-%d.log".formatted(segmentId));
  }

  /**
   * Zeroes the bytes of the record at the given index in the segment file, writing through the file
   * while no process holds a mapping of it. The version byte of the record becomes zero, so the
   * record reads back as the end of the written data.
   */
  private static void zeroRecord(final Path segmentFile, final long firstIndex, final long index)
      throws IOException {
    final byte[] bytes = Files.readAllBytes(segmentFile);
    final var buffer = ByteBuffer.wrap(bytes);
    buffer.position(SegmentDescriptorSerializer.currentEncodingLength());

    final var recordReader = new JournalRecordReaderUtil(new SBESerializer());
    long expectedIndex = firstIndex;
    while (FrameUtil.hasValidVersion(buffer)) {
      final int recordStart = buffer.position();
      FrameUtil.readVersion(buffer); // the reader starts after the version byte
      final var record = recordReader.read(buffer, expectedIndex, FrameUtil.getLength());
      if (record.index() == index) {
        Arrays.fill(bytes, recordStart, buffer.position(), (byte) 0);
        Files.write(segmentFile, bytes);
        return;
      }
      expectedIndex++;
    }

    throw new AssertionError("Expected to find record %d in %s".formatted(index, segmentFile));
  }
}

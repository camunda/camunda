/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for https://github.com/camunda/camunda/issues/69499: a flushed record that reads
 * back as zeros must fail the restart, also in a rolled segment.
 */
final class SegmentedJournalRestartScanTest {

  private static final int ENTRIES_PER_SEGMENT = 2;

  private int entriesPerSegment = ENTRIES_PER_SEGMENT;
  private TestJournalFactory journalFactory = new TestJournalFactory("test", entriesPerSegment);

  private @TempDir Path directory;

  @Test
  void shouldFailRestartWhenAFlushedRecordOfARolledSegmentIsZeroed() throws IOException {
    // given - a hole in the middle one of three flushed segments
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(2), 3, 3);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 3");
  }

  @Test
  void shouldFailRestartWhenTheFirstRecordOfTheJournalIsZeroed() throws IOException {
    // given
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(1), 1, 1);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 1");
  }

  @Test
  void shouldFailRestartWhenTheLastFlushedRecordOfARolledSegmentIsZeroed() throws IOException {
    // given - the hole is at the last flushed index, with unflushed records after it
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(2), 3, 3);
    journalFactory.metaStore().storeLastFlushedIndex(3);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 3");
  }

  @Test
  void shouldNameTheMissingRecordWhenTheLastSegmentHasAHole() throws IOException {
    // given - restart already fails here, but on the pre-created segment after the last one
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(3), 5, 5);

    // when / then - the hole is reported, and the load failure is kept
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 5")
        .satisfies(
            e ->
                assertThat(e.getSuppressed())
                    .singleElement()
                    .isInstanceOf(CorruptedJournalException.class));
  }

  @Test
  void shouldOpenRestartWhenTheZeroedRecordsWereNotFlushed() throws IOException {
    // given - the same hole, but above the last flushed index
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(3), 5, 5);
    journalFactory.metaStore().storeLastFlushedIndex(3);

    // when / then
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(4);
    }
  }

  @Test
  void shouldOpenRestartWhenAnUnflushedRecordOfARolledSegmentIsZeroed() throws IOException {
    // given - the hole is in a rolled segment, but above the last flushed index
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(2), 3, 4);
    journalFactory.metaStore().storeLastFlushedIndex(3);

    // when / then
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(3);
    }
  }

  @Test
  void shouldKeepTheCorruptionWhenDeletingTheUnflushedSegmentsFails() throws IOException {
    // given - restart must delete the segments after an unflushed hole, but cannot
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(3), 5, 5);
    journalFactory.metaStore().storeLastFlushedIndex(3);
    final var dataDirectory = segmentFile(3).getParent();
    final var permissions = Files.getPosixFilePermissions(dataDirectory);
    Files.setPosixFilePermissions(dataDirectory, PosixFilePermissions.fromString("r-xr-xr-x"));

    try {
      assumeThat(Files.isWritable(dataDirectory)).isFalse();

      // when / then
      assertThatThrownBy(this::openJournal)
          .isInstanceOf(JournalException.class)
          .hasMessageContaining("Failed to delete log segment")
          .satisfies(
              e ->
                  assertThat(e.getSuppressed())
                      .singleElement()
                      .isInstanceOf(CorruptedJournalException.class));
    } finally {
      Files.setPosixFilePermissions(dataDirectory, permissions);
    }
  }

  @Test
  void shouldNameTheMissingRecordWhenItIsTheOnlyRecordOfTheLastSegment() throws IOException {
    // given
    appendEntries(5);
    JournalCorruption.zeroRecord(segmentFile(3), 5, 5);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 5");
  }

  @Test
  void shouldReportTheOriginalFailureWhenTheSegmentBeforeIsIntact() throws IOException {
    // given - a checksum failure in a rolled segment, after an intact rolled segment
    appendEntries(6);
    JournalCorruption.corruptRecordData(segmentFile(2), 3, 3);

    // when / then - the failure names where the record is
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("checksum")
        .hasMessageContaining("index 3")
        .hasMessageContaining(segmentFile(2).toString());
  }

  @Test
  void shouldNameTheRecordWhenARolledSegmentHoldsARecordWithTheWrongIndex() throws IOException {
    // given - record 3 is a valid copy of record 4, so only its index is wrong
    appendEntries(6);
    JournalCorruption.copyRecord(segmentFile(2), 3, 4, 3);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 3")
        .hasMessageContaining(segmentFile(2).toString());
  }

  @Test
  void shouldReportTheLoadFailureWhenTheSegmentThatFailsWasWritten() throws IOException {
    // given - the descriptor of the last segment is unreadable, and the segment before is intact
    appendEntries(6);
    Files.write(segmentFile(3), new byte[] {0x7F}, StandardOpenOption.WRITE);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("version of segment");
  }

  @Test
  void shouldReportTheLoadFailureWhenOnlyTheVersionOfAWrittenSegmentIsZeroed() throws IOException {
    // given - a zero first byte, like the unwritten segment pre-created for the next roll
    appendEntries(6);
    Files.write(segmentFile(3), new byte[] {0}, StandardOpenOption.WRITE);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("version of segment");
  }

  @Test
  void shouldEndTheJournalBeforeAnUnflushedHoleInTheMiddleOfARolledSegment() throws IOException {
    // given - the hole is neither the first nor the last record of the rolled segment, so loading
    // the segment, which only reads its last record, cannot notice it
    useSegmentsOf(3);
    appendEntries(9);
    JournalCorruption.zeroRecord(segmentFile(2), 4, 5);
    journalFactory.metaStore().storeLastFlushedIndex(4);

    // when / then - the records after the hole were never flushed, so they were lost in a crash
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(4);
      assertReadsUntil(journal, 4);
    }
  }

  @Test
  void shouldEndTheJournalBeforeAnUnflushedHoleAtTheStartOfARolledSegment() throws IOException {
    // given
    appendEntries(6);
    JournalCorruption.zeroRecord(segmentFile(2), 3, 3);
    journalFactory.metaStore().storeLastFlushedIndex(2);

    // when / then
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(2);
      assertReadsUntil(journal, 2);
    }
  }

  @Test
  void shouldEndTheJournalBeforeAHoleInARolledSegmentWhenNothingWasFlushed() throws IOException {
    // given - as with flushing disabled, after a crash
    useSegmentsOf(3);
    appendEntries(9);
    JournalCorruption.zeroRecord(segmentFile(2), 4, 5);
    journalFactory.metaStore().resetLastFlushedIndex();

    // when / then
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(4);
      assertReadsUntil(journal, 4);
    }
  }

  @Test
  void shouldReportTheLoadFailureWhenTheWholeDescriptorOfAWrittenSegmentIsZeroed()
      throws IOException {
    // given - the header reads like the one of the segment pre-created for the next roll, but the
    // segment before it was rolled, so the records after it can only be in this one
    appendEntries(6);
    Files.write(
        segmentFile(3),
        new byte[SegmentDescriptorSerializer.currentEncodingLength()],
        StandardOpenOption.WRITE);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("version of segment")
        .hasMessageNotContaining(segmentFile(2).toString());
  }

  @Test
  void shouldNameTheRecordWhenTheLastRecordOfARolledSegmentHasTheWrongIndex() throws IOException {
    // given - record 4 is a valid copy of record 3, at the position the descriptor names
    appendEntries(6);
    JournalCorruption.copyRecord(segmentFile(2), 3, 3, 4);

    // when / then
    assertThatThrownBy(this::openJournal)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining(segmentFile(2).toString());
  }

  @Test
  void shouldDropTheUnflushedSegmentsWhenARecordWithTheWrongIndexWasNotFlushed()
      throws IOException {
    // given
    appendEntries(6);
    JournalCorruption.copyRecord(segmentFile(2), 3, 3, 4);
    journalFactory.metaStore().storeLastFlushedIndex(2);

    // when / then
    try (final var journal = openJournal()) {
      assertThat(journal.getLastIndex()).isEqualTo(2);
    }
  }

  private void useSegmentsOf(final int entries) {
    entriesPerSegment = entries;
    journalFactory = new TestJournalFactory("test", entries);
  }

  private static void assertReadsUntil(final SegmentedJournal journal, final long lastIndex) {
    try (final var reader = journal.openReader()) {
      for (long index = 1; index <= lastIndex; index++) {
        assertThat(reader.hasNext()).describedAs("record %d can be read", index).isTrue();
        assertThat(reader.next().index()).isEqualTo(index);
      }
      assertThat(reader.hasNext()).isFalse();
    }
  }

  private void appendEntries(final int count) {
    final var journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    for (long asqn = 1; asqn <= count; asqn++) {
      journal.append(asqn, journalFactory.entry());
    }
    journal.close();

    assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isEqualTo(count);
  }

  private SegmentedJournal openJournal() {
    final var restartFactory = new TestJournalFactory("test", entriesPerSegment);
    JournalCrash.copyLastFlushedIndex(journalFactory.metaStore(), restartFactory.metaStore());
    return restartFactory.journal(restartFactory.segmentsManager(directory));
  }

  private Path segmentFile(final long segmentId) {
    return directory.resolve("data").resolve("journal-%d.log".formatted(segmentId));
  }
}

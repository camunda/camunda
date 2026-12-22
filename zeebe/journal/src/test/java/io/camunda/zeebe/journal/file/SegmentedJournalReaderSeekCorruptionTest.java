/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.record.RecordData;
import io.camunda.zeebe.journal.record.SBESerializer;
import io.camunda.zeebe.journal.util.MockJournalMetastore;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for https://github.com/camunda/camunda/issues/69499: a seek across a record that
 * reads back as zeros must fail instead of silently landing before the requested index.
 */
final class SegmentedJournalReaderSeekCorruptionTest {

  private static final int ENTRIES_PER_SEGMENT = 2;

  private @TempDir Path directory;

  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final DirectBuffer data = new UnsafeBuffer("test".getBytes());
  private final BufferWriter entry = new DirectBufferWriter(data);

  private SegmentedJournal journal;
  private JournalReader reader;

  @AfterEach
  void tearDown() {
    CloseHelper.quietClose(reader);
    CloseHelper.quietClose(journal);
  }

  @Test
  void shouldFailSeekWhenARecordBeforeTheRequestedIndexReadsBackAsZeros() throws IOException {
    // given - record 3 is zeroed, while its segment still claims to contain records up to 4
    givenJournalWithZeroedRecord(6, 3);

    // when / then
    assertThatCode(() -> reader.seek(4))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 4");
  }

  @Test
  void shouldFailSeekBackAcrossAZeroedRecord() throws IOException {
    // given - a reader positioned after the segment with the zeroed record 3
    givenJournalWithZeroedRecord(6, 3);
    assertThat(reader.seek(5)).isEqualTo(5);

    // when / then
    assertThatCode(() -> reader.seek(4))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("index 4");
  }

  @Test
  void shouldNotStopSilentlyWhenSeekingBackToTheFirstRecordOfASegment() throws IOException {
    // given - a reader positioned after the intact record 5, with record 3 in the segment before
    givenJournalWithZeroedRecord(6, 3);
    assertThat(reader.seek(6)).isEqualTo(6);

    // when
    final var failure = catchThrowable(() -> reader.seek(5));

    // then - whether or not the seek walks the segment before, it must not stop silently at 3
    if (failure == null) {
      assertThat(reader.getNextIndex()).isEqualTo(5);
    } else {
      assertThat(failure).isInstanceOf(CorruptedJournalException.class);
    }
  }

  @Test
  void shouldFailSeekBeyondTheEndOfTheLogAcrossAZeroedRecord() throws IOException {
    // given - the last record is zeroed
    givenJournalWithZeroedRecord(6, 6);

    // when / then
    assertThatCode(() -> reader.seek(10)).isInstanceOf(CorruptedJournalException.class);
  }

  @Test
  void shouldNotFailSeekToTheZeroedRecordItself() throws IOException {
    // given
    givenJournalWithZeroedRecord(6, 3);

    // when / then - the seek lands where it was asked to; the reader has nothing to read there
    assertThat(reader.seek(3)).isEqualTo(3);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldNotFailSeekBeyondTheEndOfTheLog() throws IOException {
    // given
    givenIntactJournal(6);

    // when / then
    assertThatCode(() -> reader.seek(10)).doesNotThrowAnyException();
  }

  @Test
  void shouldSeekToAnIntactRecordAndNotTheOneAfterIt() throws IOException {
    // given
    givenIntactJournal(6);

    // when
    assertThat(reader.seek(4)).isEqualTo(4);

    // then
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().index()).isEqualTo(4);
  }

  @Test
  void shouldNotFailSeekToAnIndexDeletedByATruncation() throws IOException {
    // given
    givenIntactJournal(6);
    assertThat(reader.seek(4)).isEqualTo(4);
    journal.deleteAfter(3);

    // when / then - the reader stops at the end of the truncated log, short of the target
    assertThatCode(() -> reader.seek(6)).doesNotThrowAnyException();
    assertThat(reader.getNextIndex()).isEqualTo(4);
    assertThat(reader.hasNext()).isFalse();
  }

  private void givenIntactJournal(final int entryCount) throws IOException {
    givenJournalWithZeroedRecord(entryCount, 0);
  }

  /** Appends the entries and zeroes the record at the given index; 0 leaves the journal intact. */
  private void givenJournalWithZeroedRecord(final int entryCount, final long zeroedIndex)
      throws IOException {
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    journal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(directory.resolve("data"))
            .withMaxSegmentSize(
                entrySize * ENTRIES_PER_SEGMENT
                    + SegmentDescriptorSerializer.currentEncodingLength())
            .withMetaStore(new MockJournalMetastore())
            .build();
    reader = journal.openReader();

    for (long asqn = 1; asqn <= entryCount; asqn++) {
      journal.append(asqn, entry);
    }

    if (zeroedIndex > 0) {
      final var segmentId = (zeroedIndex - 1) / ENTRIES_PER_SEGMENT + 1;
      final var firstIndex = (segmentId - 1) * ENTRIES_PER_SEGMENT + 1;
      final var segmentFile =
          directory.resolve("data").resolve("journal-%d.log".formatted(segmentId));
      JournalCorruption.zeroRecord(segmentFile, firstIndex, zeroedIndex);
    }
  }

  private int getSerializedSize(final DirectBuffer data) {
    final var record = new RecordData(Long.MAX_VALUE, Long.MAX_VALUE, data);
    final var serializer = new SBESerializer();
    final ByteBuffer buffer = ByteBuffer.allocate(128);
    return serializer.writeData(record, new UnsafeBuffer(buffer), 0).get()
        + serializer.getMetadataLength();
  }
}

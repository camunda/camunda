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

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.record.RecordData;
import io.camunda.zeebe.journal.record.SBESerializer;
import io.camunda.zeebe.journal.util.MockJournalMetastore;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentedJournalReaderTest {

  private static final int ENTRIES_PER_SEGMENT = 4;

  @TempDir Path directory;

  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final UnsafeBuffer data = new UnsafeBuffer("test".getBytes(StandardCharsets.UTF_8));
  private final BufferWriter recordDataWriter = new DirectBufferWriter(data);

  private JournalReader reader;
  private SegmentedJournal journal;

  @BeforeEach
  void setup() {
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);

    journal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(directory.resolve("data"))
            .withMaxSegmentSize(
                entrySize * ENTRIES_PER_SEGMENT
                    + SegmentDescriptorSerializer.currentEncodingLength())
            .withJournalIndexDensity(ENTRIES_PER_SEGMENT / 2)
            .withMetaStore(new MockJournalMetastore())
            .build();
    reader = journal.openReader();
  }

  @AfterEach
  void afterEach() {
    CloseHelper.quietCloseAll(reader, journal);
  }

  @Test
  void shouldReadAfterCompact() {
    // given
    for (int i = 1; i <= ENTRIES_PER_SEGMENT * 5; i++) {
      assertThat(journal.append(i, recordDataWriter).index()).isEqualTo(i);
    }
    assertThat(reader.hasNext()).isTrue();

    // when - compact up to the first index of segment 3
    final int indexToCompact = ENTRIES_PER_SEGMENT * 2 + 1;
    journal.deleteUntil(indexToCompact);
    reader.seekToFirst();

    // then
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().index()).isEqualTo(indexToCompact);
  }

  @Test
  void shouldSeekToAnyIndexInMultipleSegments() {
    // given
    long asqn = 1;

    for (int i = 1; i <= ENTRIES_PER_SEGMENT * 2; i++) {
      journal.append(asqn++, recordDataWriter).index();
    }

    for (int i = 1; i < ENTRIES_PER_SEGMENT * 2; i++) {
      // when
      reader.seek(i);

      // then
      assertThat(reader.hasNext()).isTrue();
      assertThat(reader.next().index()).isEqualTo(i);
    }
  }

  @Test
  void shouldSeekToAnyAsqnInMultipleSegments() {
    // given

    for (int i = 1; i <= ENTRIES_PER_SEGMENT * 2; i++) {
      journal.append(i, recordDataWriter).index();
    }

    for (int i = 1; i <= ENTRIES_PER_SEGMENT * 2; i++) {
      // when
      reader.seekToAsqn(i);

      // then
      assertThat(reader.hasNext()).isTrue();
      assertThat(reader.next().asqn()).isEqualTo(i);
    }
  }

  @Test
  void shouldNotReadWhenAccessingDeletedSegment() {
    // given
    journal.append(recordDataWriter);
    final var reader = journal.openReader();

    // when
    journal.reset(100);

    // then
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldReadAfterReset() {
    // given
    journal.append(recordDataWriter);
    final var reader = journal.openReader();
    final int resetIndex = 100;
    journal.reset(resetIndex);
    journal.append(recordDataWriter);

    // when
    reader.seekToFirst();

    // then
    assertThat(reader.next().index()).isEqualTo(resetIndex);
  }

  @Test
  void shouldBuiltIndexOnDemandWhileSeek() {
    // given
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      assertThat(journal.append(i, recordDataWriter).index()).isEqualTo(i);
    }

    // simulate restart with no index
    journal.getJournalIndex().clear();
    assertThat(journal.getJournalIndex().lookup(journal.getLastIndex())).isNull();

    // when
    reader.seekToLast();

    // then
    assertThat(journal.getJournalIndex().lookup(journal.getLastIndex()))
        .describedAs("Index must be built during seek")
        .isNotNull();
  }

  @Test
  @Disabled(
      "The test is crashing the JVM w/ SIGSEV as the record is referencing a pointer that has been unmapped.")
  void shouldResetBufferWhenClosing() {
    // given
    for (int i = 1; i <= ENTRIES_PER_SEGMENT + 1; i++) {
      assertThat(journal.append(i, recordDataWriter).index()).isEqualTo(i);
    }
    final JournalRecord record;
    record = reader.next();
    assertThat(record).isNotNull().returns("test", r -> BufferUtil.bufferAsString(r.data()));
    journal.getFirstSegment().delete();

    // when - reader is closed
    reader.close();

    // then
    assertThat(BufferUtil.bufferAsString(record.data())).isEqualTo("");
  }

  @Test
  void shouldReturnZeroBytesUntilEndForEmptyJournal() {
    // given
    assertThat(reader.bytesUntilEnd()).isZero();
  }

  @Test
  void shouldReturnAllBytesUntilEndAtStart() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();

    // then
    assertThat(reader.bytesUntilEnd()).isEqualTo((long) ENTRIES_PER_SEGMENT * entrySize);
  }

  @Test
  void shouldReturnZeroBytesUntilEndAfterConsumingAll() {
    // given
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();

    // when
    while (reader.hasNext()) {
      reader.next();
    }

    // then
    assertThat(reader.bytesUntilEnd()).isZero();
  }

  @Test
  void shouldDecreaseBytesUntilEndByEntrySizePerRead() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();

    // then
    long expected = (long) ENTRIES_PER_SEGMENT * entrySize;
    while (reader.hasNext()) {
      assertThat(reader.bytesUntilEnd()).isEqualTo(expected);
      reader.next();
      expected -= entrySize;
    }
    assertThat(reader.bytesUntilEnd()).isZero();
  }

  @Test
  void shouldSumBytesUntilEndAcrossSegments() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final int total = ENTRIES_PER_SEGMENT * 3;
    for (int i = 1; i <= total; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();

    // then
    assertThat(reader.bytesUntilEnd()).isEqualTo((long) total * entrySize);
  }

  @Test
  void shouldReturnRemainingBytesUntilEndAfterSeekIntoLaterSegment() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final int total = ENTRIES_PER_SEGMENT * 3;
    for (int i = 1; i <= total; i++) {
      journal.append(i, recordDataWriter);
    }

    // when
    final int seekIndex = ENTRIES_PER_SEGMENT + 2;
    reader.seek(seekIndex);

    // then
    assertThat(reader.bytesUntilEnd()).isEqualTo((long) (total - seekIndex + 1) * entrySize);
  }

  @Test
  void shouldPaceNextRecordPayloadInChunksBeforeReadingIt() {
    // given
    journal.append(1, recordDataWriter);
    final List<Integer> chunks = new ArrayList<>();
    reader.setReadPacer(3, chunks::add);

    // when
    final var record = reader.next();

    // then
    assertThat(record.index()).isOne();
    assertThat(chunks).isNotEmpty().allSatisfy(chunk -> assertThat(chunk).isBetween(1, 3));
    assertThat(chunks.stream().mapToInt(Integer::intValue).sum())
        .isEqualTo(getSerializedSize(data) - new SBESerializer().getMetadataLength());
  }

  @Test
  void shouldFailOnOutOfSegmentPayloadLengthWithoutChargingReadPacer() throws IOException {
    // given - record 1's metadata claims a 1 GiB payload, far past the end of its segment
    journal.append(1, recordDataWriter);
    overwritePayloadLength(1, 1 << 30);
    final var chargedBytes = new AtomicLong();
    reader.setReadPacer(64 * 1024, chargedBytes::addAndGet);

    // when / then - the corruption is reported before any of the claimed bytes are charged
    assertThatThrownBy(reader::next).isInstanceOf(CorruptedJournalException.class);
    assertThat(chargedBytes).hasValue(0L);
  }

  @Test
  void shouldFailOnPayloadLengthPastAppendedBytesWithoutChargingReadPacer() throws IOException {
    // given - record 1's metadata claims a payload that fits the preallocated segment, but runs
    // past the bytes appended to it
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    journal.append(1, recordDataWriter);
    overwritePayloadLength(1, 2 * entrySize);
    final var chargedBytes = new AtomicLong();
    reader.setReadPacer(1, chargedBytes::addAndGet);

    // when / then - the corruption is reported before any of the claimed bytes are charged
    assertThatThrownBy(reader::next).isInstanceOf(CorruptedJournalException.class);
    assertThat(chargedBytes).hasValue(0L);
  }

  @Test
  void shouldNotBlockCompactionWhileReadPacerWaits() throws InterruptedException {
    // given - a reader in the second segment whose pacer blocks until released
    for (int i = 1; i <= ENTRIES_PER_SEGMENT * 2; i++) {
      journal.append(i, recordDataWriter);
    }
    final long readIndex = ENTRIES_PER_SEGMENT + 1;
    reader.seek(readIndex);
    final var pacerEntered = new CountDownLatch(1);
    final var releasePacer = new CountDownLatch(1);
    reader.setReadPacer(
        1024,
        bytes -> {
          pacerEntered.countDown();
          try {
            releasePacer.await();
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    final var read = CompletableFuture.supplyAsync(() -> reader.next().index());

    try {
      assertThat(pacerEntered.await(10, TimeUnit.SECONDS)).isTrue();

      // when - compaction takes the journal's write lock while the pacer waits
      final var compacted = CompletableFuture.supplyAsync(() -> journal.deleteUntil(readIndex));

      // then
      assertThat(compacted).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(true);
    } finally {
      releasePacer.countDown();
    }
    assertThat(read).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(readIndex);
  }

  @Test
  void shouldNotPaceWhenReadPacerIsDisabled() {
    // given
    journal.append(1, recordDataWriter);
    journal.append(2, recordDataWriter);
    final List<Integer> chunks = new ArrayList<>();
    reader.setReadPacer(3, chunks::add);
    reader.next();
    final int chunksForFirstRecord = chunks.size();

    // when - disabled by a non-positive chunk size, then by a null pacer
    reader.setReadPacer(0, chunks::add);
    reader.seek(1);
    reader.next();
    reader.setReadPacer(3, null);
    reader.seek(2);
    reader.next();

    // then
    assertThat(chunksForFirstRecord).isPositive();
    assertThat(chunks).hasSize(chunksForFirstRecord);
  }

  @Test
  void shouldNotInvokeReadPacerDuringSeekToAsqn() {
    // given
    journal.append(10, recordDataWriter);
    journal.append(20, recordDataWriter);
    journal.append(30, recordDataWriter);
    final List<Integer> chunks = new ArrayList<>();
    reader.setReadPacer(3, chunks::add);

    // when - seekToAsqn scans under the journal read lock and must not invoke a blocking pacer
    final long index = reader.seekToAsqn(20);

    // then
    assertThat(index).isEqualTo(2);
    assertThat(chunks).isEmpty();
  }

  /** Overwrites the payload length in the metadata of the given record in the first segment. */
  private void overwritePayloadLength(final long index, final int length) throws IOException {
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final var segment = journal.getFirstSegment();
    final long position =
        segment.descriptor().encodingLength()
            + (index - 1) * entrySize
            + FrameUtil.getLength()
            + MessageHeaderEncoder.ENCODED_LENGTH
            + RecordMetadataEncoder.lengthEncodingOffset();
    try (final var channel = FileChannel.open(segment.file().file(), StandardOpenOption.WRITE)) {
      final var encoded = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
      channel.write(encoded.putInt(0, length), position);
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

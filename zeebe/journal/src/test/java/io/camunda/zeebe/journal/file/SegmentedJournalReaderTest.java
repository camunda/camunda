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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
  void shouldCountBytesUntilIndexWithinSegment() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seek(2);

    // when
    final long bytes = reader.bytesUntilIndex(3);

    // then
    assertThat(bytes).isEqualTo(2L * entrySize);
  }

  @Test
  void shouldCountBytesUntilIndexAcrossSegmentsIgnoringLaterRecords() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final int total = ENTRIES_PER_SEGMENT * 3;
    for (int i = 1; i <= total; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seek(2);
    final long endIndex = ENTRIES_PER_SEGMENT * 2L + 1L;

    // when
    final long bytes = reader.bytesUntilIndex(endIndex);

    // then
    assertThat(bytes).isEqualTo((endIndex - 1L) * entrySize);
    assertThat(reader.bytesUntilIndex(Long.MAX_VALUE)).isEqualTo(reader.bytesUntilEnd());
  }

  @Test
  void shouldReturnZeroBytesUntilIndexWhenReaderIsPastIt() {
    // given
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seek(3);

    // when
    final long bytes = reader.bytesUntilIndex(2);

    // then
    assertThat(bytes).isZero();
  }

  @Test
  void shouldCountBytesUntilIndexOfRecordsReplacingTruncatedOnes() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= 3; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();
    reader.next();
    reader.next();

    // when - the record the reader passed is replaced
    journal.deleteAfter(1);
    journal.append(2, recordDataWriter);

    // then
    assertThat(reader.bytesUntilIndex(2)).isEqualTo(entrySize);
  }

  @Test
  void shouldCountBytesUntilUnboundedIndexOfRecordsReplacingTruncatedOnes() {
    // given
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= 3; i++) {
      journal.append(i, recordDataWriter);
    }
    reader.seekToFirst();
    reader.next();
    reader.next();

    // when - the record the reader passed is replaced
    journal.deleteAfter(1);
    journal.append(2, recordDataWriter);

    // then
    assertThat(reader.bytesUntilIndex(Long.MAX_VALUE)).isEqualTo(entrySize);
    assertThat(reader.next().index()).isEqualTo(2);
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

  @ParameterizedTest
  @ValueSource(ints = {-5, Integer.MAX_VALUE - 10})
  void shouldReportNegativeOrOverflowingPayloadLengthAsCorruptionOnRead(final int length)
      throws IOException {
    // given
    journal.append(1, recordDataWriter);
    overwritePayloadLength(1, length);

    // when / then
    assertThatThrownBy(reader::next).isInstanceOf(CorruptedJournalException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {-5, Integer.MAX_VALUE - 10})
  void shouldReportNegativeOrOverflowingPayloadLengthAsCorruptionOnSkip(final int length)
      throws IOException {
    // given - measuring the bytes until record 1 skips it
    journal.append(1, recordDataWriter);
    journal.append(2, recordDataWriter);
    overwritePayloadLength(1, length);
    reader.seekToFirst();

    // when / then
    assertThatThrownBy(() -> reader.bytesUntilIndex(1))
        .isInstanceOf(CorruptedJournalException.class);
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
  void shouldDetectCorruptedAsqnOfRecordPassedWhenSeekingToIndex() throws IOException {
    // given - record 3's ASQN was lowered, so it no longer matches its checksum
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    overwriteAsqn(3, 1L);

    // when / then - seeking past record 3 verifies it instead of indexing its ASQN
    assertThatThrownBy(() -> reader.seek(4)).isInstanceOf(CorruptedJournalException.class);
  }

  @Test
  void shouldDetectCorruptedAsqnWhenSeekingToAsqn() throws IOException {
    // given - record 3's ASQN was lowered to 1, so it no longer matches its checksum
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    overwriteAsqn(3, 1L);

    // when / then - the corrupted ASQN is reported instead of positioning the reader on record 3
    assertThatThrownBy(() -> reader.seekToAsqn(2)).isInstanceOf(CorruptedJournalException.class);
  }

  @Test
  void shouldCountBytesUntilIndexWithoutVerifyingAsqns() throws IOException {
    // given - record 3's ASQN no longer matches its checksum, so reading it fails
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    overwriteAsqn(3, 1L);
    reader.seekToFirst();

    // when
    final long bytes = reader.bytesUntilIndex(3);

    // then
    assertThat(bytes).isEqualTo(3L * entrySize);
  }

  @Test
  void shouldCountBytesUntilIndexWithoutVerifyingPayloads() throws IOException {
    // given - record 2's payload no longer matches its checksum, so reading it fails
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    for (int i = 1; i <= ENTRIES_PER_SEGMENT; i++) {
      journal.append(i, recordDataWriter);
    }
    corruptLastPayloadByte(2);
    reader.seekToFirst();

    // when
    final long bytes = reader.bytesUntilIndex(3);

    // then
    assertThat(bytes).isEqualTo(3L * entrySize);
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

  /** Overwrites the ASQN of the given record in the first segment without updating its checksum. */
  private void overwriteAsqn(final long index, final long asqn) throws IOException {
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final var segment = journal.getFirstSegment();
    final long position =
        segment.descriptor().encodingLength()
            + (index - 1) * entrySize
            + FrameUtil.getLength()
            + new SBESerializer().getMetadataLength()
            + MessageHeaderEncoder.ENCODED_LENGTH
            + RecordDataEncoder.asqnEncodingOffset();
    try (final var channel = FileChannel.open(segment.file().file(), StandardOpenOption.WRITE)) {
      final var encoded = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
      channel.write(encoded.putLong(0, asqn), position);
    }
  }

  /** Flips the last payload byte of the given record in the first segment's file. */
  private void corruptLastPayloadByte(final long index) throws IOException {
    final int entrySize = FrameUtil.getLength() + getSerializedSize(data);
    final var segment = journal.getFirstSegment();
    final long position = segment.descriptor().encodingLength() + index * entrySize - 1;
    try (final var channel =
        FileChannel.open(
            segment.file().file(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      final var original = ByteBuffer.allocate(1);
      channel.read(original, position);
      channel.write(ByteBuffer.wrap(new byte[] {(byte) ~original.get(0)}), position);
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

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RawLogRecord;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupSegmentWriterTest {

  /** The .seg v1 limit on the zstd window: 2^23 bytes = 8 MiB. */
  private static final int V1_MAX_WINDOW_LOG = 23;

  @Test
  void shouldDiscardIndexAfterRejectedAppend() throws IOException {
    // given
    final var out = new ByteArrayOutputStream();
    final var index =
        new BackupSegmentWriter.RecordIndex() {
          @Override
          public void onRecord(final long index, final RawLogRecord record) {
            if (record.position() == 2) {
              throw new IllegalArgumentException("rejected");
            }
          }

          @Override
          public Map<Integer, byte[]> finish(final IndexRange indices) {
            return Map.of(900, new byte[] {1});
          }
        };
    try (final var writer =
        BackupSegmentWriter.open(
            out,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT,
            index)) {
      // when
      assertThatThrownBy(() -> writer.append(TestJournals.journal(List.of(2), 1, 1).getFirst()))
          .hasMessage("rejected");
      writer.append(TestJournals.entryWithTimestamp(1, 1, 1));
      writer.finish();
    }

    // then
    assertThat(readExtraMetadata(out.toByteArray())).isEmpty();
  }

  @Test
  void shouldWriteRecordIndexWithoutExtraMetadata() throws IOException {
    // given
    final var out = new ByteArrayOutputStream();
    try (var writer = indexedWriter(out, Map.of())) {
      writer.append(TestJournals.entryWithTimestamp(1, 1, 1));

      // when
      writer.finish();
    }

    // then
    assertThat(readExtraMetadata(out.toByteArray()).get(900)).containsExactly(1);
  }

  @Test
  void shouldMergeRecordIndexWithExtraMetadata() throws IOException {
    // given
    final var out = new ByteArrayOutputStream();
    try (var writer = indexedWriter(out, Map.of(901, new byte[] {2}))) {
      writer.append(TestJournals.entryWithTimestamp(1, 1, 1));

      // when
      writer.finish();
    }

    // then
    final var metadata = readExtraMetadata(out.toByteArray());
    assertThat(metadata).containsOnlyKeys(900, 901);
    assertThat(metadata.get(900)).containsExactly(1);
    assertThat(metadata.get(901)).containsExactly(2);
  }

  @Test
  void shouldRejectDuplicateMetadataKeyFromRecordIndex() throws IOException {
    // given
    try (var writer = indexedWriter(new ByteArrayOutputStream(), Map.of(900, new byte[] {2}))) {
      writer.append(TestJournals.entryWithTimestamp(1, 1, 1));

      // when / then
      assertThatThrownBy(writer::finish)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Duplicate metadata key 900");
    }
  }

  @Test
  void shouldDefensivelyCopyExtraMetadataInOptions() {
    // given
    final var options =
        BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(Map.of(900, new byte[] {7, 8}));

    // when
    options.extraMetadata().get(900)[0] = 99;

    // then
    assertThat(options.extraMetadata().get(900)).containsExactly(7, 8);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, BackupSegmentWriter.MAX_FRAME_BYTES_LIMIT + 1})
  void shouldRejectOutOfRangeMaxFrameBytes(final int invalidMaxFrameBytes) {
    // given / when / then
    assertThatThrownBy(
            () -> BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(invalidMaxFrameBytes))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectOversizedLogIdClusterNameInOpen() {
    // given
    final var oversizedLogId = new LogId("a".repeat(65_536), "tenant", 1);

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegmentWriter.open(
                    new ByteArrayOutputStream(), oversizedLogId, TestJournals.HISTORY))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectUnpairedSurrogateInLogIdInOpen() {
    // given
    final var surrogateLogId = new LogId("cluster-\uD800", "tenant", 1);

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegmentWriter.open(
                    new ByteArrayOutputStream(), surrogateLogId, TestJournals.HISTORY))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectFinishWithoutAnyAppendedEntries() throws IOException {
    // given
    try (var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY)) {
      // when / then
      assertThatThrownBy(writer::finish)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("at least one");
    }
  }

  @Test
  void shouldRejectNonContiguousJournalIndex() throws IOException {
    // given
    final var first = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var skipped = TestJournals.journal(List.of(1), 5, 5).getFirst();

    try (var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY)) {
      writer.append(first);

      // when / then
      assertThatThrownBy(() -> writer.append(skipped))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Expected index 2");
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES, 1})
  void shouldRejectRecordPositionGap(final int maxFrameBytes) throws IOException {
    // given
    final var e1 = TestJournals.entryWithTimestamp(1, 10, 1_000L);
    final var e2 = TestJournals.entryWithTimestamp(2, 11, 2_000L);
    final var e3 = TestJournals.entryWithTimestamp(3, 13, 3_000L);

    try (var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(),
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(maxFrameBytes))) {
      writer.append(e1);
      writer.append(e2);

      // when / then
      assertThatThrownBy(() -> writer.append(e3))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("consecutive record positions");
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {5, 10, 12})
  void shouldRejectRecordPositionOtherThanPreviousPlusOne(final long position) throws IOException {
    // given
    final var first = TestJournals.entryWithTimestamp(1, 10, 1_000L);
    final var second = TestJournals.entryWithTimestamp(2, position, 2_000L);

    try (var writer = writer(new ByteArrayOutputStream())) {
      writer.append(first);

      // when / then
      assertThatThrownBy(() -> writer.append(second))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(
              "Expected consecutive record positions at index 2, but got %d after 10"
                  .formatted(position));
    }
  }

  @Test
  void shouldRejectAppendAndFinishAfterFinishWhileAllowingIdempotentClose() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY);
    writer.append(entries.get(0));
    writer.finish();

    // when / then
    assertThatThrownBy(() -> writer.append(entries.get(1)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(writer::finish).isInstanceOf(IllegalStateException.class);
    writer.close();
    writer.close();
  }

  @Test
  void shouldTrackMaxTimestampAcrossNonMonotonicEntries() throws IOException {
    // given
    final var e1 = TestJournals.entryWithTimestamp(1, 1, 5_000L);
    final var e2 = TestJournals.entryWithTimestamp(2, 2, 2_000L);
    final var e3 = TestJournals.entryWithTimestamp(3, 3, 3_000L);
    final var out = new ByteArrayOutputStream();

    // when
    final BackupSegmentFooter footer;
    try (var writer =
        BackupSegmentWriter.open(
            out,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1))) {
      writer.append(e1);
      writer.append(e2);
      writer.append(e3);
      footer = writer.finish();
    }

    // then
    assertThat(footer.latestRecordTimestamp()).isEqualTo(OptionalLong.of(5_000L));
    assertThat(BackupSegmentFooter.decode(out.toByteArray()).latestRecordTimestamp())
        .isEqualTo(OptionalLong.of(5_000L));
  }

  @Test
  void shouldFlushWithoutClosingStreamAndCutFrameAtExactMaxFrameBytes() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final int singleEntryBytes =
        BackupSegmentWriter.ENTRY_HEADER_LENGTH + entries.getFirst().serializedRecord().capacity();
    final var flushes = new AtomicInteger();
    final var closes = new AtomicInteger();
    final var raw =
        new ByteArrayOutputStream() {
          @Override
          public void flush() throws IOException {
            flushes.incrementAndGet();
            super.flush();
          }

          @Override
          public void close() throws IOException {
            closes.incrementAndGet();
            super.close();
          }
        };

    // when
    final BackupSegmentFooter footer;
    try (var writer =
        BackupSegmentWriter.open(
            raw,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(singleEntryBytes))) {
      writer.append(entries.get(0));
      writer.append(entries.get(1));
      footer = writer.finish();
    }

    // then
    assertThat(flushes.get()).isEqualTo(1);
    assertThat(closes.get()).isZero();
    final var obj = raw.toByteArray();
    final var meta =
        MetadataCodec.decode(
            obj,
            (int) footer.bodyLength(),
            obj.length - BackupSegmentFooter.LENGTH - (int) footer.bodyLength(),
            footer.bodyLength());
    assertThat(meta.frameIndex()).hasSize(2);
  }

  @Test
  void shouldKeepEntriesInSingleFrameWhenBelowMaxFrameBytes() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final int singleEntryBytes =
        BackupSegmentWriter.ENTRY_HEADER_LENGTH + entries.getFirst().serializedRecord().capacity();

    // when
    final var obj = TestJournals.write(entries, BackupSegmentLevel.BROKER, singleEntryBytes + 1);
    final var footer = BackupSegmentFooter.decode(obj);
    final var meta =
        MetadataCodec.decode(
            obj,
            (int) footer.bodyLength(),
            obj.length - BackupSegmentFooter.LENGTH - (int) footer.bodyLength(),
            footer.bodyLength());

    // then
    assertThat(meta.frameIndex()).hasSize(1);
  }

  @Test
  void shouldMakeWriterPermanentlyUnusableAfterIoFailure() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1, 1), 1, 1);
    final var failNextWrite = new AtomicBoolean(false);
    final var delegate = new ByteArrayOutputStream();
    final var flakyOut =
        new OutputStream() {
          @Override
          public void write(final int b) throws IOException {
            if (failNextWrite.compareAndSet(true, false)) {
              throw new IOException("simulated transient disk failure");
            }
            delegate.write(b);
          }

          @Override
          public void write(final byte[] b, final int off, final int len) throws IOException {
            if (failNextWrite.compareAndSet(true, false)) {
              throw new IOException("simulated transient disk failure");
            }
            delegate.write(b, off, len);
          }
        };

    try (var writer =
        BackupSegmentWriter.open(
            flakyOut,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1))) {
      writer.append(entries.get(0));
      failNextWrite.set(true);

      // when
      assertThatThrownBy(() -> writer.append(entries.get(1)))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("simulated transient disk failure");

      // then
      assertThatThrownBy(() -> writer.append(entries.get(2)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
      assertThatThrownBy(writer::finish)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }
  }

  @Test
  void shouldNotWriteToSinkWhenClosingUnfinishedWriter() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var writesAfterArmed = new AtomicInteger();
    final var armed = new AtomicBoolean(false);
    final var sink =
        new OutputStream() {
          @Override
          public void write(final int b) {
            if (armed.get()) {
              writesAfterArmed.incrementAndGet();
            }
          }

          @Override
          public void write(final byte[] b, final int off, final int len) {
            if (armed.get()) {
              writesAfterArmed.incrementAndGet();
            }
          }
        };
    final var writer = BackupSegmentWriter.open(sink, TestJournals.LOG_ID, TestJournals.HISTORY);
    writer.append(entry);
    armed.set(true);

    // when
    writer.close();

    // then
    assertThat(writesAfterArmed.get()).isZero();
  }

  @Test
  void shouldNotWriteToSinkDuringCloseAfterWriteFailure() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var postFailWrites = new AtomicInteger();
    final var failed = new AtomicBoolean(false);
    final var failingSink =
        new OutputStream() {
          @Override
          public void write(final int b) throws IOException {
            if (failed.get()) {
              postFailWrites.incrementAndGet();
            }
            failed.set(true);
            throw new IOException("sink failed");
          }

          @Override
          public void write(final byte[] b, final int off, final int len) throws IOException {
            if (failed.get()) {
              postFailWrites.incrementAndGet();
            }
            failed.set(true);
            throw new IOException("sink failed");
          }
        };

    // when
    try (var writer =
        BackupSegmentWriter.open(
            failingSink,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1))) {
      assertThatThrownBy(() -> writer.append(entry))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("sink failed");
    }

    // then
    assertThat(postFailWrites.get()).isZero();
  }

  @ParameterizedTest
  @ValueSource(ints = {BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES, 1})
  void shouldWriteIndependentlyDecompressibleFramesWithMetadataAndFooterCrc(final int maxFrameBytes)
      throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(0, 2, 0, 1, 2), 10, 100);
    final var extra = Map.of(900, new byte[] {0x0A, 0x0B, 0x0C}, 65535, new byte[0]);

    // when
    final var object = TestJournals.write(entries, BackupSegmentLevel.ROLLUP, maxFrameBytes, extra);

    // then
    final var footer = BackupSegmentFooter.decode(object);
    final var bodyLen = (int) footer.bodyLength();
    final int metaLen = object.length - BackupSegmentFooter.LENGTH - bodyLen;
    assertThat(footer.level()).isEqualTo(BackupSegmentLevel.ROLLUP);
    assertThat(footer.indices()).isEqualTo(new IndexRange(10, 14));
    assertThat(footer.positions()).isEqualTo(Optional.of(new PositionRange(100, 104)));
    assertThat(footer.metadataCrc32c()).isEqualTo((int) Crc32c.of(object, bodyLen, metaLen));

    final var metadata = MetadataCodec.decode(object, bodyLen, metaLen, bodyLen);
    assertThat(metadata.logId()).isEqualTo(TestJournals.LOG_ID);
    assertThat(metadata.unknown()).containsOnlyKeys(900, 65535);
    assertThat(metadata.unknown().get(900)).containsExactly(0x0A, 0x0B, 0x0C);
    assertThat(metadata.unknown().get(65535)).isEmpty();

    final var frames = metadata.frameIndex();
    if (maxFrameBytes == 1) {
      assertThat(frames).hasSize(entries.size());
      assertThat(frames.get(0).firstPosition()).isEmpty();
      assertThat(frames.get(1).firstPosition()).isEqualTo(OptionalLong.of(100));
      assertThat(frames.get(2).firstPosition()).isEmpty();
      assertThat(frames.get(3).firstPosition()).isEqualTo(OptionalLong.of(102));
      assertThat(frames.get(4).firstPosition()).isEqualTo(OptionalLong.of(103));
    } else {
      assertThat(frames).hasSize(1);
      assertThat(frames.getFirst().firstPosition()).isEqualTo(OptionalLong.of(100));
    }

    final var decoded = new ArrayList<BackupSegmentEntry>();
    for (int i = 0; i < frames.size(); i++) {
      final var start = (int) frames.get(i).offset();
      final int end = i + 1 < frames.size() ? (int) frames.get(i + 1).offset() : bodyLen;
      final var frameBytes = Arrays.copyOfRange(object, start, end);

      assertThat(Zstd.findFrameCompressedSize(frameBytes)).isEqualTo(frameBytes.length);
      assertThat(frameBytes[4] & 0x04).as("frame %d content checksum flag", i).isNotZero();
      assertThat(declaredWindowSize(frameBytes))
          .as("frame %d declared window size", i)
          .isLessThanOrEqualTo(1L << V1_MAX_WINDOW_LOG);

      try (var zstd = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(frameBytes))) {
        zstd.setLongMax(V1_MAX_WINDOW_LOG);
        final var reader = new EntryCodec.Reader();
        for (BackupSegmentEntryView entry; (entry = reader.read(zstd::read)) != null; ) {
          decoded.add(entry.copy());
        }
      }
    }
    assertThat(decoded).isEqualTo(entries);
  }

  @Test
  void shouldWriteV1MetadataAndFooterLayoutAfterZstdBody() throws IOException {
    // given
    final var entries =
        List.of(
            TestJournals.entryWithTimestamp(10, 100, 5_000L),
            TestJournals.entryWithTimestamp(11, 101, 7_000L));
    final var frozenMetadata =
        hex(
            "02000000", // entryCount = 2
            "0100 00000000 1a000000", // key 1 (identity): offset 0, length 26
            "0200 1a000000 10000000", // key 2 (frame index): offset 26, length 16
            "03000000", // identity: partitionId = 3
            "0c00 636c757374657220612fc3bc", // clusterId = "cluster a/ü" (UTF-8)
            "0600 74656e616e74", // tenantId = "tenant"
            "6400000000000000 0000000000000000"); // frame 0: position 100, offset 0

    // when
    final var object =
        TestJournals.write(
            entries, BackupSegmentLevel.BROKER, BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES);

    // then
    final int bodyLength = object.length - frozenMetadata.length - 79;
    assertThat(Arrays.copyOfRange(object, 0, 4)).isEqualTo(hex("28b52ffd"));
    assertThat(Arrays.copyOfRange(object, bodyLength, bodyLength + frozenMetadata.length))
        .isEqualTo(frozenMetadata);
    final var expectedFooter =
        ByteBuffer.allocate(79)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(hex("0f8fad5bd9cb469fa16570867728950e"))
            .putLong(10)
            .putLong(11)
            .putLong(100)
            .putLong(101)
            .putLong(7_000L)
            .putLong(bodyLength)
            .putInt((int) crc32c(frozenMetadata, 0, frozenMetadata.length))
            .put((byte) 0)
            .put((byte) 1);
    expectedFooter.putInt((int) crc32c(expectedFooter.array(), 0, 70)).put(hex("5a53454701"));
    assertThat(Arrays.copyOfRange(object, object.length - 79, object.length))
        .isEqualTo(expectedFooter.array());
  }

  @Test
  void shouldAppendSerializedRecordsFromOnHeapAndOffHeapBuffersIdentically() throws IOException {
    // given - the large entry spans multiple 64 KiB off-heap copy chunks
    final var entries = TestJournals.journal(List.of(1, 0, 600, 2), 7, 100);
    assertThat(entries.get(2).serializedRecord().capacity()).isGreaterThan(2 * 64 * 1024);
    final var expected = TestJournals.write(entries, BackupSegmentLevel.BROKER, 128 * 1024);
    final var onHeap = new ByteArrayOutputStream();
    final var offHeap = new ByteArrayOutputStream();

    // when
    try (var heapWriter = writer(onHeap);
        var directWriter = writer(offHeap)) {
      for (final var entry : entries) {
        final var bytes = TestJournals.bytes(entry.serializedRecord());
        final var padded = new byte[bytes.length + 11];
        System.arraycopy(bytes, 0, padded, 5, bytes.length);
        heapWriter.append(new UnsafeBuffer(padded, 5, bytes.length));

        final var direct = ByteBuffer.allocateDirect(bytes.length + 3);
        direct.position(3);
        direct.put(bytes);
        directWriter.append(new UnsafeBuffer(direct, 3, bytes.length));
      }
      heapWriter.finish();
      directWriter.finish();
    }

    // then
    assertThat(onHeap.toByteArray()).isEqualTo(expected);
    assertThat(offHeap.toByteArray()).isEqualTo(expected);
  }

  @Test
  void shouldRemainUsableAfterRejectingInvalidSerializedRecords() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final var first = entries.getFirst().serializedRecord();
    final var wrongTemplate = TestJournals.bytes(first);
    wrongTemplate[2] = 99;
    final var negativeIndex =
        TestJournals.encodeCustomVersionRecordData(-1, -1L, TestJournals.initialEntry(), 2, 0);
    final var out = new ByteArrayOutputStream();

    // when
    try (var writer = writer(out)) {
      assertThatThrownBy(() -> writer.append(new UnsafeBuffer(new byte[27])))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("length 27");
      assertThatThrownBy(() -> writer.append(new UnsafeBuffer(wrongTemplate)))
          .isInstanceOf(MalformedLogEntryException.class);
      assertThatThrownBy(() -> writer.append(entries.get(1).data()))
          .isInstanceOf(MalformedLogEntryException.class);
      assertThatThrownBy(() -> writer.append(new UnsafeBuffer(negativeIndex)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("non-negative index");
      for (final var entry : entries) {
        writer.append(entry.serializedRecord());
      }
      writer.finish();
    }

    // then
    assertThat(out.toByteArray())
        .isEqualTo(TestJournals.write(entries, BackupSegmentLevel.BROKER, 1 << 20));
  }

  @Test
  void shouldNotRetainSerializedRecordBuffersAfterAppendReturnsOrThrows() throws IOException {
    // given - small records sliced out of one large backing array
    final var entries = TestJournals.journal(List.of(1, 1, 1), 1, 1);
    final var large = new byte[EntryCodec.DIRECT_READ_THRESHOLD];
    final var wrongTemplate = TestJournals.bytes(entries.get(1).serializedRecord());
    wrongTemplate[2] = 99;

    try (var writer = writer(new ByteArrayOutputStream())) {
      // when / then - accepted
      writer.append(sliceOf(large, TestJournals.bytes(entries.get(0).serializedRecord())));
      assertThat(isReachable(writer, large)).isFalse();

      // rejected by coverage because it skips an index
      final var skipsIndex = sliceOf(large, TestJournals.bytes(entries.get(2).serializedRecord()));
      assertThatThrownBy(() -> writer.append(skipsIndex))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(isReachable(writer, large)).isFalse();

      // rejected as malformed RecordData
      final var malformed = sliceOf(large, wrongTemplate);
      assertThatThrownBy(() -> writer.append(malformed))
          .isInstanceOf(MalformedLogEntryException.class);
      assertThat(isReachable(writer, large)).isFalse();

      assertThat(writer.finish().indices()).isEqualTo(new IndexRange(1, 1));
    }
  }

  @Test
  void shouldNotRetainOversizedScratchArrayAfterReadingNextEntry() throws IOException {
    // given - consecutive >4 MiB entries in a raw entry stream
    final int oversizedBytes = EntryCodec.DIRECT_READ_THRESHOLD + 64 * 1024;
    final var rawEntries = new ByteArrayOutputStream();
    EntryCodec.write(rawEntries, TestJournals.largeApplicationEntry(1, 10, oversizedBytes));
    EntryCodec.write(rawEntries, TestJournals.largeApplicationEntry(2, 11, oversizedBytes));
    final var in = new ByteArrayInputStream(rawEntries.toByteArray());
    final var reader = new EntryCodec.Reader();
    final BackupSegmentFooter footer;

    try (var writer = writer(new ByteArrayOutputStream())) {
      final var first = reader.read(in::read);
      assertThat(first).isNotNull();
      final var firstArray = first.serializedRecord().byteArray();
      assertThat(isReachable(reader, firstArray)).isTrue();
      writer.append(first);

      // when
      final var second = reader.read(in::read);

      // then
      assertThat(second).isNotNull();
      assertThat(isReachable(reader, firstArray)).isFalse();
      writer.append(second);
      footer = writer.finish();
    }
    assertThat(footer.indices()).isEqualTo(new IndexRange(1, 2));
    assertThat(footer.positions()).contains(new PositionRange(10, 11));
  }

  @Test
  void shouldFailWriterWhenErrorIsThrownWhileAppending() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final var failing = new AtomicBoolean(false);
    final var writer =
        BackupSegmentWriter.open(
            failingStream(failing),
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1));
    writer.append(entries.get(0));
    failing.set(true);

    // when / then
    assertThatThrownBy(() -> writer.append(entries.get(1))).isInstanceOf(OutOfMemoryError.class);
    assertThatThrownBy(writer::finish)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("failed previously");
    writer.close();
  }

  @Test
  void shouldFailWriterWhenErrorIsThrownWhileFinishing() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var failing = new AtomicBoolean(false);
    final var writer =
        BackupSegmentWriter.open(failingStream(failing), TestJournals.LOG_ID, TestJournals.HISTORY);
    writer.append(entry);
    failing.set(true);

    // when / then
    assertThatThrownBy(writer::finish).isInstanceOf(OutOfMemoryError.class);
    assertThatThrownBy(writer::finish)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("failed previously");
    writer.close();
  }

  private static OutputStream failingStream(final AtomicBoolean failing) {
    return new OutputStream() {
      @Override
      public void write(final int b) {
        if (failing.get()) {
          throw new OutOfMemoryError("simulated");
        }
      }

      @Override
      public void write(final byte[] b, final int off, final int len) {
        if (failing.get()) {
          throw new OutOfMemoryError("simulated");
        }
      }
    };
  }

  private static UnsafeBuffer sliceOf(final byte[] backing, final byte[] content) {
    System.arraycopy(content, 0, backing, 5, content.length);
    return new UnsafeBuffer(backing, 5, content.length);
  }

  /** Whether {@code target} is reachable through fields of {@code root}'s library objects. */
  private static boolean isReachable(final Object root, final Object target) {
    final var visited = Collections.newSetFromMap(new IdentityHashMap<>());
    final var pending = new ArrayDeque<>(List.of(root));
    while (!pending.isEmpty()) {
      final var object = pending.pop();
      if (!visited.add(object)) {
        continue;
      }
      for (var type = object.getClass(); type != null; type = type.getSuperclass()) {
        for (final var field : type.getDeclaredFields()) {
          if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
            continue;
          }
          final Object value;
          try {
            field.setAccessible(true);
            value = field.get(object);
          } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
          }
          if (value == target) {
            return true;
          }
          if (value != null && isLibraryObject(value)) {
            pending.push(value);
          }
        }
      }
    }
    return false;
  }

  private static boolean isLibraryObject(final Object value) {
    // constants hold no buffers, and java.lang.Enum's fields are not accessible
    if (value instanceof Enum<?>) {
      return false;
    }
    final var name = value.getClass().getName();
    return name.startsWith("io.camunda.") || name.startsWith("org.agrona.");
  }

  private static Map<Integer, byte[]> readExtraMetadata(final byte[] bytes) throws IOException {
    final var segment =
        BackupSegment.open(
            bytes.length,
            (offset, length) -> Arrays.copyOfRange(bytes, (int) offset, (int) (offset + length)));
    return segment.metadata().unknown();
  }

  private static BackupSegmentWriter indexedWriter(
      final OutputStream out, final Map<Integer, byte[]> extraMetadata) {
    return BackupSegmentWriter.open(
        out,
        TestJournals.LOG_ID,
        TestJournals.HISTORY,
        BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(extraMetadata),
        new BackupSegmentWriter.RecordIndex() {
          @Override
          public void onRecord(final long index, final RawLogRecord record) {}

          @Override
          public Map<Integer, byte[]> finish(final IndexRange indices) {
            return Map.of(900, new byte[] {1});
          }
        });
  }

  private static BackupSegmentWriter writer(final OutputStream out) {
    return BackupSegmentWriter.open(
        out,
        TestJournals.LOG_ID,
        TestJournals.HISTORY,
        BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(128 * 1024));
  }

  private static byte[] hex(final String... fields) {
    return HexFormat.of().parseHex(String.join("", fields).replace(" ", ""));
  }

  private static long crc32c(final byte[] bytes, final int offset, final int length) {
    final var crc = new CRC32C();
    crc.update(bytes, offset, length);
    return crc.getValue();
  }

  /**
   * Parses the window size a zstd frame header declares (RFC 8878, section 3.1.1.1), independently
   * of the writer's configuration.
   */
  private static long declaredWindowSize(final byte[] frame) {
    final int descriptor = frame[4] & 0xFF;
    final boolean singleSegment = (descriptor & 0x20) != 0;
    if (!singleSegment) {
      final int windowDescriptor = frame[5] & 0xFF;
      final long windowBase = 1L << (10 + (windowDescriptor >>> 3));
      return windowBase + (windowBase / 8) * (windowDescriptor & 0x07);
    }
    final int dictionaryIdLength = new int[] {0, 1, 2, 4}[descriptor & 0x03];
    final int contentSizeLength = new int[] {1, 2, 4, 8}[descriptor >>> 6];
    final var contentSize =
        ByteBuffer.wrap(frame, 5 + dictionaryIdLength, contentSizeLength)
            .order(ByteOrder.LITTLE_ENDIAN);
    return switch (contentSizeLength) {
      case 1 -> contentSize.get() & 0xFF;
      case 2 -> (contentSize.getShort() & 0xFFFF) + 256;
      case 4 -> contentSize.getInt() & 0xFFFF_FFFFL;
      default -> contentSize.getLong();
    };
  }
}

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
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import io.camunda.zeebe.journal.file.MessageHeaderEncoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.journal.file.RecordMetadataEncoder;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.CRC32C;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class BackupSegmentWireFormatTest {

  /** The .seg v1 limit on the zstd window: 2^23 bytes = 8 MiB. */
  private static final int V1_MAX_WINDOW_LOG = 23;

  /** Offset of {@code RecordMetadata.length} in an entry: frame version + header + checksum. */
  private static final int ENTRY_RECORD_LENGTH_OFFSET = 1 + 8 + 8;

  @Test
  void shouldEncodeFooterLittleEndianWithRfc9562UuidCrcAndTrailingMagic()
      throws BackupSegmentException {
    final var history = UUID.fromString("01960000-0000-7000-8000-000000000001");
    final var footer =
        new BackupSegmentFooter(
            history,
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.ROLLUP,
            BackupSegmentFooter.FORMAT_VERSION);

    final var encoded = FooterCodec.encode(footer);

    assertThat(encoded).hasSize(BackupSegmentFooter.LENGTH);
    final var uuidBuf = ByteBuffer.wrap(encoded, 0, 16).order(ByteOrder.BIG_ENDIAN);
    assertThat(new UUID(uuidBuf.getLong(), uuidBuf.getLong())).isEqualTo(history);
    final var fields = ByteBuffer.wrap(encoded, 16, 62).order(ByteOrder.LITTLE_ENDIAN);
    assertThat(fields.getLong()).isEqualTo(10L);
    assertThat(fields.getLong()).isEqualTo(20L);
    assertThat(fields.getLong()).isEqualTo(100L);
    assertThat(fields.getLong()).isEqualTo(200L);
    assertThat(fields.getLong()).isEqualTo(1_700_000_000_000L);
    assertThat(fields.getLong()).isEqualTo(4096L);
    assertThat(fields.getInt()).isEqualTo(0x12345678);
    assertThat(fields.get() & 0xFF).isEqualTo(BackupSegmentLevel.ROLLUP.code());
    assertThat(new String(encoded, 73, 4, StandardCharsets.US_ASCII)).isEqualTo("ZSEG");
    assertThat(encoded[77] & 0xFF).isEqualTo(1);
    assertThat(BackupSegmentFooter.decode(encoded)).isEqualTo(footer);
  }

  @Test
  void shouldRoundTripNegativeOneTimestampWhenRecordsExistAndRejectTimestampWithoutRecords()
      throws IOException {
    final var entry = TestJournals.entryWithTimestamp(1, 1, -1L);
    final var out = new ByteArrayOutputStream();
    final BackupSegmentFooter writtenFooter;
    try (var writer = BackupSegmentWriter.open(out, TestJournals.LOG_ID, TestJournals.HISTORY)) {
      writer.append(entry);
      writtenFooter = writer.finish();
    }

    assertThat(writtenFooter.positions()).isEqualTo(Optional.of(new PositionRange(1, 1)));
    assertThat(writtenFooter.latestRecordTimestamp()).isEqualTo(OptionalLong.of(-1L));
    final var decoded = BackupSegmentFooter.decode(out.toByteArray());
    assertThat(decoded).isEqualTo(writtenFooter);

    // No-record footer encoding a non-(-1) timestamp must be rejected as Corrupt
    final var noRecordFooter =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, 2),
                Optional.empty(),
                OptionalLong.empty(),
                100,
                0,
                BackupSegmentLevel.BROKER,
                BackupSegmentFooter.FORMAT_VERSION));
    final var corrupted = noRecordFooter.clone();
    ByteBuffer.wrap(corrupted, 48, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(12345L);
    final int recomputedCrc = (int) Crc32c.of(corrupted, 0, 69);
    ByteBuffer.wrap(corrupted, 69, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(recomputedCrc);

    assertThatThrownBy(() -> BackupSegmentFooter.decode(corrupted))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("latestRecordTimestamp");
  }

  @Test
  void shouldRefuseHigherFormatVersionsEvenWhenFooterLengthChanges() {
    final var longerV2 = new byte[120];
    longerV2[115] = 'Z';
    longerV2[116] = 'S';
    longerV2[117] = 'E';
    longerV2[118] = 'G';
    longerV2[119] = 2;
    assertThatThrownBy(() -> BackupSegmentFooter.decode(longerV2))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .extracting(e -> ((BackupSegmentException.UnsupportedVersion) e).foundVersion())
        .isEqualTo(2);

    final var shortV3 = new byte[] {'Z', 'S', 'E', 'G', 3};
    assertThatThrownBy(() -> BackupSegmentFooter.decode(shortV3))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .extracting(e -> ((BackupSegmentException.UnsupportedVersion) e).foundVersion())
        .isEqualTo(3);

    assertThatThrownBy(() -> BackupSegmentFooter.decode(new byte[] {'B', 'A', 'D', '!', 2}))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("magic");

    final var valid =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, 2),
                Optional.empty(),
                OptionalLong.empty(),
                100,
                0,
                BackupSegmentLevel.BROKER,
                BackupSegmentFooter.FORMAT_VERSION));
    final var flipped = valid.clone();
    flipped[20] ^= 0x01;
    assertThatThrownBy(() -> BackupSegmentFooter.decode(flipped))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("CRC32C");
  }

  @Test
  void shouldRoundTripMetadataKeepUnknownImmutableAndRejectOverlappingOrInvalidUtf8()
      throws BackupSegmentException.Corrupt {
    final var frames =
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.empty(), 120),
            new FrameIndexEntry(OptionalLong.of(25), 240));
    final var metadata =
        new BackupSegmentMetadata(
            TestJournals.LOG_ID, frames, Map.of(900, new byte[] {1, 2, 3}, 65535, new byte[0]));

    final var encoded = MetadataCodec.encode(metadata);
    final var decoded = MetadataCodec.decode(encoded, 500);

    assertThat(decoded).isEqualTo(metadata);
    assertThat(decoded.unknown()).containsOnlyKeys(900, 65535);
    assertThat(decoded.unknown().get(900)).containsExactly(1, 2, 3);
    assertThat(decoded.unknown().get(65535)).isEmpty();

    // Mutating arrays returned by unknown() or Options.extraMetadata() must not affect originals
    decoded.unknown().get(900)[0] = 99;
    assertThat(decoded.unknown().get(900)).containsExactly(1, 2, 3);
    final var options =
        BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(Map.of(900, new byte[] {7, 8}));
    options.extraMetadata().get(900)[0] = 99;
    assertThat(options.extraMetadata().get(900)).containsExactly(7, 8);

    // Missing required keys
    final var emptyDir = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array();
    assertThatThrownBy(() -> MetadataCodec.decode(emptyDir, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class);

    // Duplicate key
    final var dupDir =
        ByteBuffer.allocate(4 + 20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) 500)
            .putInt(0)
            .putInt(0)
            .putShort((short) 500)
            .putInt(0)
            .putInt(0)
            .array();
    assertThatThrownBy(() -> MetadataCodec.decode(dupDir, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("repeats key");

    // Overlapping non-empty extents must be rejected before materializing values
    final var overlappingDir =
        ByteBuffer.allocate(4 + 20 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) 500)
            .putInt(0)
            .putInt(4)
            .putShort((short) 501)
            .putInt(1)
            .putInt(3)
            .putInt(0x11223344)
            .array();
    assertThatThrownBy(() -> MetadataCodec.decode(overlappingDir, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("overlapping");

    // Non-zero first frame offset
    final var badFrameIndex =
        MetadataCodec.encode(
            new BackupSegmentMetadata(
                TestJournals.LOG_ID,
                List.of(new FrameIndexEntry(OptionalLong.of(1), 5)),
                Map.of()));
    assertThatThrownBy(() -> MetadataCodec.decode(badFrameIndex, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("offset 0");

    // Unpaired UTF-16 surrogate in LogId rejected on encode
    final var surrogateMeta =
        new BackupSegmentMetadata(
            new LogId("bad-\uD800-cluster", "tenant", 1),
            List.of(new FrameIndexEntry(OptionalLong.of(1), 0)),
            Map.of());
    assertThatThrownBy(() -> MetadataCodec.encode(surrogateMeta))
        .isInstanceOf(IllegalArgumentException.class);

    // Malformed UTF-8 inside identity rejected as Corrupt on decode
    final var badUtf8Identity =
        ByteBuffer.allocate(4 + 2 + 2 + 2 + 1)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1)
            .putShort((short) 2)
            .put((byte) 0xFF)
            .put((byte) 0xFE)
            .putShort((short) 1)
            .put((byte) 't')
            .array();
    final var validFrameBytes =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(1L).putLong(0L).array();
    final var badUtf8Meta =
        ByteBuffer.allocate(4 + 20 + badUtf8Identity.length + validFrameBytes.length)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) BackupSegmentMetadata.KEY_IDENTITY)
            .putInt(0)
            .putInt(badUtf8Identity.length)
            .putShort((short) BackupSegmentMetadata.KEY_FRAME_INDEX)
            .putInt(badUtf8Identity.length)
            .putInt(validFrameBytes.length)
            .put(badUtf8Identity)
            .put(validFrameBytes)
            .array();
    assertThatThrownBy(() -> MetadataCodec.decode(badUtf8Meta, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("UTF-8");
  }

  @Test
  void shouldCopyFactoryInputIntoEntryOwnedBytes() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var arraySource = TestJournals.bytes(entry.serializedRecord());
    final var directSource = new UnsafeBuffer(arraySource.clone());

    // when
    final var fromArray = BackupSegmentEntry.fromSerialized(entry.checksum(), arraySource);
    final var fromDirect = BackupSegmentEntry.fromSerialized(entry.checksum(), directSource);
    arraySource[0] ^= (byte) 0xFF;
    directSource.putByte(0, (byte) (directSource.getByte(0) ^ 0xFF));

    // then
    assertThat(fromArray).isEqualTo(entry);
    assertThat(fromDirect).isEqualTo(entry);
    assertThat(entry.copy()).isSameAs(entry);
    assertThat(Crc32c.of(TestJournals.bytes(entry.serializedRecord()))).isEqualTo(entry.checksum());
    assertThat(EntryCodec.read(new ByteArrayInputStream(encodeEntry(entry)))).isEqualTo(entry);
  }

  @Test
  void shouldEnforceRecordDataMinimumBlockLengthAndSupportExtendedBlocks() throws IOException {
    final var raftPayload = TestJournals.initialEntry();

    // 1. Checksum-valid 28+ byte RecordData with undersized acting blockLength=0 must be rejected
    final var undersized =
        ByteBuffer.allocate(8 + 4 + raftPayload.length).order(ByteOrder.LITTLE_ENDIAN);
    undersized
        .putShort((short) 0) // blockLength = 0 (< 16)
        .putShort((short) RecordDataEncoder.TEMPLATE_ID)
        .putShort((short) RecordDataEncoder.SCHEMA_ID)
        .putShort((short) 1)
        .putInt(raftPayload.length)
        .put(raftPayload);
    final var undersizedBytes = undersized.array();
    // Pad to >= V1_RECORD_DATA_MIN_LENGTH (28) so only the acting blockLength check catches it
    final var paddedUndersized =
        Arrays.copyOf(undersizedBytes, Math.max(28, undersizedBytes.length));
    final long undersizedCrc = Crc32c.of(paddedUndersized);

    assertThatThrownBy(() -> BackupSegmentEntry.fromSerialized(undersizedCrc, paddedUndersized))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("block");

    final var corruptEntryStream = new ByteArrayOutputStream();
    EntryCodec.write(
        corruptEntryStream, new BackupSegmentEntry(1, -1, undersizedCrc, paddedUndersized, 0, 0));
    assertThatThrownBy(
            () -> EntryCodec.read(new ByteArrayInputStream(corruptEntryStream.toByteArray())))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Malformed journal RecordData");

    // 2. Genuinely extended future RecordData block (16 + 8 extra fixed bytes) decodes cleanly
    final var extendedRecordData =
        TestJournals.encodeCustomVersionRecordData(42, -1L, raftPayload, 2, 8);
    final long extCrc = Crc32c.of(extendedRecordData);
    final var extendedEntry = BackupSegmentEntry.fromSerialized(extCrc, extendedRecordData);
    assertThat(extendedEntry.index()).isEqualTo(42);
    assertThat(extendedEntry.asqn()).isEqualTo(-1L);
    assertThat(TestJournals.bytes(extendedEntry.data())).isEqualTo(raftPayload);
    assertThat(TestJournals.bytes(extendedEntry.serializedRecord())).isEqualTo(extendedRecordData);

    // 3. Minimal v1 12-byte RecordMetadata block and extended 24-byte RecordMetadata block both
    // read
    final var minimalStream = new ByteArrayOutputStream();
    minimalStream.write(EntryCodec.FRAME_VERSION);
    final var minMeta = new byte[8 + EntryCodec.V1_RECORD_METADATA_BLOCK_LENGTH];
    ByteBuffer.wrap(minMeta)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putShort((short) EntryCodec.V1_RECORD_METADATA_BLOCK_LENGTH)
        .putShort((short) RecordMetadataEncoder.TEMPLATE_ID)
        .putShort((short) RecordMetadataEncoder.SCHEMA_ID)
        .putShort((short) 1)
        .putLong(extCrc)
        .putInt(extendedRecordData.length);
    minimalStream.write(minMeta);
    minimalStream.write(extendedRecordData);
    assertThat(EntryCodec.read(new ByteArrayInputStream(minimalStream.toByteArray())))
        .isEqualTo(extendedEntry);

    final var extendedStream = new ByteArrayOutputStream();
    extendedStream.write(EntryCodec.FRAME_VERSION);
    final int extendedMetaBlock = RecordMetadataEncoder.BLOCK_LENGTH + 12;
    final var extMeta = new byte[MessageHeaderEncoder.ENCODED_LENGTH + extendedMetaBlock];
    final var extBuf = new UnsafeBuffer(extMeta);
    new MessageHeaderEncoder()
        .wrap(extBuf, 0)
        .blockLength(extendedMetaBlock)
        .templateId(RecordMetadataEncoder.TEMPLATE_ID)
        .schemaId(RecordMetadataEncoder.SCHEMA_ID)
        .version(RecordMetadataEncoder.SCHEMA_VERSION + 1);
    new RecordMetadataEncoder()
        .wrap(extBuf, MessageHeaderEncoder.ENCODED_LENGTH)
        .checksum(extCrc)
        .length(extendedRecordData.length);
    extendedStream.write(extMeta);
    extendedStream.write(extendedRecordData);
    assertThat(EntryCodec.read(new ByteArrayInputStream(extendedStream.toByteArray())))
        .isEqualTo(extendedEntry);
  }

  @Test
  void shouldRejectOutOfOrderPositionsInBothSingleFrameAndMultiFrameWriters() throws IOException {
    final var e1 = TestJournals.entryWithTimestamp(1, 10, 1_000L);
    final var e2 = TestJournals.entryWithTimestamp(2, 30, 2_000L);
    final var e3 = TestJournals.entryWithTimestamp(3, 20, 3_000L);

    for (final int maxFrameBytes : List.of(BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES, 1)) {
      try (var writer =
          BackupSegmentWriter.open(
              new ByteArrayOutputStream(),
              TestJournals.LOG_ID,
              TestJournals.HISTORY,
              BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(maxFrameBytes))) {
        writer.append(e1);
        writer.append(e2);
        assertThatThrownBy(() -> writer.append(e3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("strictly increasing record positions");
      }
    }
  }

  @Test
  void shouldTrackMaxTimestampAcrossNonMonotonicEntries() throws IOException {
    final var e1 = TestJournals.entryWithTimestamp(1, 1, 5_000L);
    final var e2 = TestJournals.entryWithTimestamp(2, 2, 2_000L);
    final var e3 = TestJournals.entryWithTimestamp(3, 3, 3_000L);

    final var out = new ByteArrayOutputStream();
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

    assertThat(footer.latestRecordTimestamp()).isEqualTo(OptionalLong.of(5_000L));
    assertThat(BackupSegmentFooter.decode(out.toByteArray()).latestRecordTimestamp())
        .isEqualTo(OptionalLong.of(5_000L));
  }

  @Test
  void shouldFlushWithoutClosingStreamAndCutFramesAtExactMaxFrameBytes() throws IOException {
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final int singleEntryBytes =
        1
            + MessageHeaderEncoder.ENCODED_LENGTH
            + RecordMetadataEncoder.BLOCK_LENGTH
            + entries.getFirst().serializedRecord().capacity();

    final var flushes = new AtomicInteger();
    final var closes = new AtomicInteger();
    final var raw1 =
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
    final BackupSegmentFooter footer1;
    try (var writer =
        BackupSegmentWriter.open(
            raw1,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(singleEntryBytes))) {
      writer.append(entries.get(0));
      writer.append(entries.get(1));
      footer1 = writer.finish();
    }
    assertThat(flushes.get()).isEqualTo(1);
    assertThat(closes.get()).isZero();
    final var obj1 = raw1.toByteArray();
    final var meta1 =
        MetadataCodec.decode(
            obj1,
            (int) footer1.bodyLength(),
            obj1.length - BackupSegmentFooter.LENGTH - (int) footer1.bodyLength(),
            footer1.bodyLength());
    assertThat(meta1.frameIndex()).hasSize(2);

    final var obj2 = TestJournals.write(entries, BackupSegmentLevel.BROKER, singleEntryBytes + 1);
    final var footer2 = BackupSegmentFooter.decode(obj2);
    final var meta2 =
        MetadataCodec.decode(
            obj2,
            (int) footer2.bodyLength(),
            obj2.length - BackupSegmentFooter.LENGTH - (int) footer2.bodyLength(),
            footer2.bodyLength());
    assertThat(meta2.frameIndex()).hasSize(1);
  }

  @Test
  void shouldMakeWriterPermanentlyUnusableAfterAnIoFailureDuringFrameWrite() throws IOException {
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
      assertThatThrownBy(() -> writer.append(entries.get(1)))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("simulated transient disk failure");

      assertThatThrownBy(() -> writer.append(entries.get(2)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
      assertThatThrownBy(writer::finish)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }
  }

  @Test
  void shouldRejectInvalidOptionsEmptyNonContiguousAndPostFinishWriterCalls() throws IOException {
    assertThatThrownBy(() -> BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(
                    BackupSegmentWriter.MAX_FRAME_BYTES_LIMIT + 1))
        .isInstanceOf(IllegalArgumentException.class);

    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);

    try (var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY)) {
      assertThatThrownBy(writer::finish)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("at least one");
    }

    try (var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY)) {
      writer.append(entries.get(0));
      final var skipped = TestJournals.journal(List.of(1), 5, 5).getFirst();
      assertThatThrownBy(() -> writer.append(skipped))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Expected index 2");
    }

    final var writer =
        BackupSegmentWriter.open(
            new ByteArrayOutputStream(), TestJournals.LOG_ID, TestJournals.HISTORY);
    writer.append(entries.get(0));
    writer.finish();
    assertThatThrownBy(() -> writer.append(entries.get(1)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(writer::finish).isInstanceOf(IllegalStateException.class);
    writer.close();
    writer.close();

    assertThatThrownBy(
            () ->
                BackupSegmentEntry.fromSerialized(
                    entries.get(0).checksum() ^ 1L, entries.get(0).serializedRecord()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("CRC32C");
  }

  @Test
  void shouldNotWriteToSinkWhenAbortingOrClosingAnUnfinishedWriter() throws IOException {
    final var entries = TestJournals.journal(List.of(1), 1, 1);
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

    // Closing an unfinished writer releases zstd native resources without flushing bytes to sink
    final var writer = BackupSegmentWriter.open(sink, TestJournals.LOG_ID, TestJournals.HISTORY);
    writer.append(entries.getFirst());
    armed.set(true);
    writer.close();
    assertThat(writesAfterArmed.get()).isZero();

    // Failing during write also discards before abort so cleanup never touches the failing sink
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
    try (var failingWriter =
        BackupSegmentWriter.open(
            failingSink,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(1))) {
      assertThatThrownBy(() -> failingWriter.append(entries.getFirst()))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("sink failed");
    }
    assertThat(postFailWrites.get()).isZero();
  }

  @Test
  void shouldDecompressEveryIndexedFrameAndPersistRollupLevelExtraMetadataAndCrc()
      throws IOException {
    // Mix record-free and application entries across both single-frame and multi-frame writes
    final var entries = TestJournals.journal(List.of(0, 2, 0, 1, 2), 10, 100);
    final var extra = Map.of(900, new byte[] {0x0A, 0x0B, 0x0C}, 65535, new byte[0]);

    for (final int maxFrameBytes : List.of(BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES, 1)) {
      final var object =
          TestJournals.write(entries, BackupSegmentLevel.ROLLUP, maxFrameBytes, extra);
      final var footer = BackupSegmentFooter.decode(object);
      final int bodyLen = (int) footer.bodyLength();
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
        assertThat(frames.get(0).firstPosition()).isEmpty(); // record-free frame
        assertThat(frames.get(1).firstPosition()).isEqualTo(OptionalLong.of(100));
        assertThat(frames.get(2).firstPosition()).isEmpty(); // record-free frame
        assertThat(frames.get(3).firstPosition()).isEqualTo(OptionalLong.of(102));
        assertThat(frames.get(4).firstPosition()).isEqualTo(OptionalLong.of(103));
      } else {
        assertThat(frames).hasSize(1);
        assertThat(frames.getFirst().firstPosition()).isEqualTo(OptionalLong.of(100));
      }

      // Independently verify zstd checksum flag, single-frame extent, window limit, and entries
      final var decoded = new java.util.ArrayList<BackupSegmentEntry>();
      for (int i = 0; i < frames.size(); i++) {
        final int start = (int) frames.get(i).offset();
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
  }

  @Test
  void shouldRejectRepeatedFirstPositionsAcrossRecordBearingFrames() {
    // given: equal first positions, directly adjacent or separated by a record-free frame
    final var adjacent =
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.of(10), 120));
    final var separated =
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.empty(), 120),
            new FrameIndexEntry(OptionalLong.of(10), 240));

    for (final var frames : List.of(adjacent, separated)) {
      final var encoded =
          MetadataCodec.encode(new BackupSegmentMetadata(TestJournals.LOG_ID, frames, Map.of()));

      // when, then
      assertThatThrownBy(() -> MetadataCodec.decode(encoded, 500))
          .as("frames %s", frames)
          .isInstanceOf(BackupSegmentException.Corrupt.class)
          .hasMessage("The .seg frame index has an invalid position 10");
    }
  }

  @Test
  void shouldEncodeAndDecodeTheV1FooterAsFrozenBytes() throws BackupSegmentException {
    // given: the v1 footer layout, specified byte by byte independently of FooterCodec
    final var frozen =
        hex(
            "01960000000070008000000000000001", // historyId (RFC 9562, big-endian)
            "0a00000000000000", // firstIndex = 10
            "1400000000000000", // lastIndex = 20
            "6400000000000000", // firstPosition = 100
            "c800000000000000", // lastPosition = 200
            "0068e5cf8b010000", // latestRecordTimestamp = 1_700_000_000_000
            "0010000000000000", // bodyLength = 4096
            "78563412", // metadataCrc32c = 0x12345678
            "01", // level = ROLLUP
            "fffb8be5", // footerCrc32c of bytes [0, 69)
            "5a534547", // magic "ZSEG"
            "01"); // formatVersion = 1
    final var footer =
        new BackupSegmentFooter(
            UUID.fromString("01960000-0000-7000-8000-000000000001"),
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.ROLLUP,
            1);

    // when, then
    assertThat(FooterCodec.encode(footer)).isEqualTo(frozen);
    assertThat(BackupSegmentFooter.decode(frozen)).isEqualTo(footer);
  }

  @Test
  void shouldEncodeAndDecodeTheV1MetadataBlockAsFrozenBytes() throws BackupSegmentException {
    // given: the v1 metadata layout, specified byte by byte independently of MetadataCodec
    final var frozen =
        hex(
            "04000000", // entryCount = 4
            "0100 00000000 1a000000", // key 1 (identity): offset 0, length 26
            "0200 1a000000 30000000", // key 2 (frame index): offset 26, length 48
            "8403 4a000000 03000000", // key 900: offset 74, length 3
            "ffff 4d000000 00000000", // key 65535: offset 77, length 0
            "03000000", // identity: partitionId = 3
            "0c00 636c757374657220612fc3bc", // clusterId = "cluster a/ü" (UTF-8)
            "0600 74656e616e74", // tenantId = "tenant"
            "0a00000000000000 0000000000000000", // frame 0: position 10, offset 0
            "ffffffffffffffff 7800000000000000", // frame 1: no records, offset 120
            "1900000000000000 f000000000000000", // frame 2: position 25, offset 240
            "010203"); // key 900 value
    final var metadata =
        new BackupSegmentMetadata(
            TestJournals.LOG_ID,
            List.of(
                new FrameIndexEntry(OptionalLong.of(10), 0),
                new FrameIndexEntry(OptionalLong.empty(), 120),
                new FrameIndexEntry(OptionalLong.of(25), 240)),
            Map.of(900, new byte[] {1, 2, 3}, 65535, new byte[0]));

    // when, then
    assertThat(MetadataCodec.encode(metadata)).isEqualTo(frozen);
    assertThat(MetadataCodec.decode(frozen, 500)).isEqualTo(metadata);
  }

  @Test
  void shouldWriteTheV1MetadataAndFooterLayoutAfterTheZstdBody() throws IOException {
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

    // then: only the zstd body bytes are left unpinned
    final int bodyLength = object.length - frozenMetadata.length - 78;
    assertThat(Arrays.copyOfRange(object, 0, 4)).isEqualTo(hex("28b52ffd"));
    assertThat(Arrays.copyOfRange(object, bodyLength, bodyLength + frozenMetadata.length))
        .isEqualTo(frozenMetadata);
    final var expectedFooter =
        ByteBuffer.allocate(78)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(hex("0f8fad5bd9cb469fa16570867728950e")) // historyId
            .putLong(10) // firstIndex
            .putLong(11) // lastIndex
            .putLong(100) // firstPosition
            .putLong(101) // lastPosition
            .putLong(7_000L) // latestRecordTimestamp
            .putLong(bodyLength)
            .putInt((int) crc32c(frozenMetadata, 0, frozenMetadata.length))
            .put((byte) 0); // level = BROKER
    expectedFooter
        .putInt((int) crc32c(expectedFooter.array(), 0, 69))
        .put(hex("5a53454701")); // magic "ZSEG" + formatVersion = 1
    assertThat(Arrays.copyOfRange(object, object.length - 78, object.length))
        .isEqualTo(expectedFooter.array());
  }

  @Test
  void shouldRejectCorruptEntriesAsCorrupt() throws IOException {
    // given: [frameVersion (1)][MessageHeader (8)][checksum (8)][length (4)][RecordData]
    final var valid = encodeEntry(TestJournals.journal(List.of(2), 1, 1).getFirst());
    final var raftPayload = TestJournals.initialEntry();
    final var negativeIndexRecord =
        TestJournals.encodeCustomVersionRecordData(-1, -1L, raftPayload, 2, 0);
    final var wrongTemplateRecord =
        TestJournals.encodeCustomVersionRecordData(1, -1L, raftPayload, 2, 0);
    ByteBuffer.wrap(wrongTemplateRecord).order(ByteOrder.LITTLE_ENDIAN).putShort(2, (short) 99);

    final var corruptEntries = new LinkedHashMap<String, byte[]>();
    corruptEntries.put("frame version 0", mutate(valid, buffer -> buffer.put(0, (byte) 0)));
    corruptEntries.put("frame version 2", mutate(valid, buffer -> buffer.put(0, (byte) 2)));
    corruptEntries.put(
        "metadata block shorter than v1", mutate(valid, buffer -> buffer.putShort(1, (short) 11)));
    corruptEntries.put(
        "metadata template", mutate(valid, buffer -> buffer.putShort(3, (short) 99)));
    corruptEntries.put("metadata schema", mutate(valid, buffer -> buffer.putShort(5, (short) 99)));
    corruptEntries.put(
        "negative record length",
        mutate(valid, buffer -> buffer.putInt(ENTRY_RECORD_LENGTH_OFFSET, -1)));
    corruptEntries.put(
        "record length below v1 minimum",
        mutate(valid, buffer -> buffer.putInt(ENTRY_RECORD_LENGTH_OFFSET, 27)));
    corruptEntries.put(
        "record length above v1 maximum",
        mutate(
            valid,
            buffer ->
                buffer.putInt(ENTRY_RECORD_LENGTH_OFFSET, EntryCodec.MAX_RECORD_DATA_LENGTH + 1)));
    corruptEntries.put(
        "record length beyond the stream",
        mutate(valid, buffer -> buffer.putInt(ENTRY_RECORD_LENGTH_OFFSET, 200 * 1024 * 1024)));
    corruptEntries.put(
        "checksum mismatch",
        mutate(valid, buffer -> buffer.put(valid.length - 1, (byte) ~valid[valid.length - 1])));
    corruptEntries.put(
        "negative journal index",
        encodeEntry(
            new BackupSegmentEntry(
                -1, -1, Crc32c.of(negativeIndexRecord), negativeIndexRecord, 0, 0)));
    corruptEntries.put(
        "malformed RecordData",
        encodeEntry(
            new BackupSegmentEntry(
                1, -1, Crc32c.of(wrongTemplateRecord), wrongTemplateRecord, 0, 0)));

    // when, then
    assertThat(EntryCodec.read(new ByteArrayInputStream(valid))).isNotNull();
    corruptEntries.forEach(
        (corruption, bytes) ->
            assertThatThrownBy(() -> EntryCodec.read(new ByteArrayInputStream(bytes)))
                .as(corruption)
                .isInstanceOf(BackupSegmentException.Corrupt.class));
  }

  @Test
  void shouldRejectEveryTruncationOfAnEntryAsCorrupt() throws IOException {
    // given
    final var valid = encodeEntry(TestJournals.journal(List.of(2), 1, 1).getFirst());

    // when, then
    assertThat(EntryCodec.read(new ByteArrayInputStream(valid, 0, 0))).isNull();
    for (int length = 1; length < valid.length; length++) {
      final var truncated = new ByteArrayInputStream(valid, 0, length);
      assertThatThrownBy(() -> EntryCodec.read(truncated))
          .as("entry truncated to %d/%d bytes", length, valid.length)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Test
  void shouldReadAPayloadAboveFourMebibytesAndRejectItsTruncation() throws IOException {
    // given: a payload above the 4 MiB direct-read threshold takes the large-payload read path
    final var raftPayload = new byte[5 * 1024 * 1024 + 3];
    for (int i = 0; i < raftPayload.length; i++) {
      raftPayload[i] = (byte) (i * 31 + (i >>> 13));
    }
    final var entry = BackupSegmentEntry.create(7, -1L, raftPayload);
    final var encoded = encodeEntry(entry);

    // when, then
    assertThat(EntryCodec.read(new ByteArrayInputStream(encoded))).isEqualTo(entry);
    for (final int length :
        new int[] {
          ENTRY_RECORD_LENGTH_OFFSET + 4 + 1024, // inside the first 4 MiB
          ENTRY_RECORD_LENGTH_OFFSET + 4 + 4 * 1024 * 1024 + 1024, // after the first 4 MiB
          encoded.length - 1
        }) {
      assertThatThrownBy(() -> EntryCodec.read(new ByteArrayInputStream(encoded, 0, length)))
          .as("entry truncated to %d/%d bytes", length, encoded.length)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Test
  void shouldAppendSerializedRecordsFromOnHeapAndOffHeapBuffersLikeEntries() throws IOException {
    // given: the large entry spans several off-heap copy chunks
    final var entries = TestJournals.journal(List.of(1, 0, 600, 2), 7, 100);
    assertThat(entries.get(2).serializedRecord().capacity()).isGreaterThan(2 * 64 * 1024);
    final var expected = TestJournals.write(entries, BackupSegmentLevel.BROKER, 128 * 1024);

    // when
    final var onHeap = new ByteArrayOutputStream();
    final var offHeap = new ByteArrayOutputStream();
    try (var heapWriter = writer(onHeap);
        var directWriter = writer(offHeap)) {
      for (final var entry : entries) {
        final var bytes = TestJournals.bytes(entry.serializedRecord());
        final var padded = new byte[bytes.length + 11];
        System.arraycopy(bytes, 0, padded, 5, bytes.length);
        heapWriter.append(entry.checksum(), new UnsafeBuffer(padded, 5, bytes.length));

        final var direct = ByteBuffer.allocateDirect(bytes.length + 3);
        direct.position(3);
        direct.put(bytes);
        directWriter.append(entry.checksum(), new UnsafeBuffer(direct, 3, bytes.length));
      }
      heapWriter.finish();
      directWriter.finish();
    }

    // then
    assertThat(onHeap.toByteArray()).isEqualTo(expected);
    assertThat(offHeap.toByteArray()).isEqualTo(expected);
  }

  @Test
  void shouldRejectInvalidSerializedRecordsWithoutFailingTheWriter() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 1, 1);
    final var first = entries.getFirst().serializedRecord();
    final var wrongTemplate = TestJournals.bytes(first);
    wrongTemplate[2] = 99;
    final var out = new ByteArrayOutputStream();

    try (var writer = writer(out)) {
      // when
      assertThatThrownBy(() -> writer.append(entries.getFirst().checksum() ^ 1L, first))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("CRC32C");
      assertThatThrownBy(() -> writer.append(0L, new UnsafeBuffer(new byte[27])))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("length 27");
      assertThatThrownBy(
              () -> writer.append(Crc32c.of(wrongTemplate), new UnsafeBuffer(wrongTemplate)))
          .isInstanceOf(MalformedLogEntryException.class);
      assertThatThrownBy(() -> writer.append(entries.get(1).checksum(), entries.get(1).data()))
          .isInstanceOf(IllegalArgumentException.class);
      for (final var entry : entries) {
        writer.append(entry.checksum(), entry.serializedRecord());
      }
      writer.finish();
    }

    // then
    assertThat(out.toByteArray())
        .isEqualTo(TestJournals.write(entries, BackupSegmentLevel.BROKER, 1 << 20));
  }

  @Test
  void shouldReadEntriesInPlaceAcrossSlabBoundariesAndFromScratchWhenLarger() throws IOException {
    // given: small entries, entries crossing the slab's end, and entries above the slab size
    final var entries = new java.util.ArrayList<BackupSegmentEntry>();
    final int[] payloadLengths = {
      10,
      EntryCodec.SLAB_LENGTH / 2,
      EntryCodec.SLAB_LENGTH / 2,
      3 * EntryCodec.SLAB_LENGTH,
      100,
      5 * 1024 * 1024,
      EntryCodec.SLAB_LENGTH - 64,
      20
    };
    for (int i = 0; i < payloadLengths.length; i++) {
      final var payload = new byte[payloadLengths[i]];
      Arrays.fill(payload, (byte) i);
      entries.add(BackupSegmentEntry.create(i + 1, -1L, payload));
    }
    final var stream = new ByteArrayOutputStream();
    final var entryWriter = new EntryCodec.Writer();
    for (final var entry : entries) {
      entryWriter.write(stream, entry.checksum(), entry.serializedRecord());
    }
    final var encoded = stream.toByteArray();

    for (final int maxRead : new int[] {encoded.length, 4093, 7}) {
      final var in = new ByteArrayInputStream(encoded);
      final EntryCodec.Source source = (b, off, len) -> in.read(b, off, Math.min(len, maxRead));
      final var reader = new EntryCodec.Reader();
      final var decoded = new java.util.ArrayList<BackupSegmentEntry>();
      final var views = new java.util.HashSet<BackupSegmentEntryView>();

      // when
      for (BackupSegmentEntryView entry; (entry = reader.read(source)) != null; ) {
        views.add(entry);
        decoded.add(entry.copy());
      }

      // then
      assertThat(decoded).as("reads of at most %d bytes", maxRead).isEqualTo(entries);
      assertThat(views).hasSize(1);
    }
  }

  @Test
  void shouldReleaseLargeScratchAndClearExpiredViewBeforeNextEntryAndAtEof() throws IOException {
    final int largePayloadSize = 4 * 1024 * 1024 + 64 * 1024;
    final var payload1 = new byte[largePayloadSize];
    payload1[0] = 1;
    final var payload2 = new byte[largePayloadSize];
    payload2[0] = 2;
    final var first = BackupSegmentEntry.create(1, -1L, payload1);
    final var second = BackupSegmentEntry.create(2, -1L, payload2);
    final var raw = new ByteArrayOutputStream();
    EntryCodec.write(raw, first);
    EntryCodec.write(raw, second);

    final var reader = new EntryCodec.Reader();
    final var in = new ByteArrayInputStream(raw.toByteArray());
    final var view = reader.read(in::read);
    assertThat(view).isNotNull();
    assertThat(view.index()).isEqualTo(1);
    assertThat(view.serializedRecord().capacity()).isGreaterThan(4 * 1024 * 1024);

    // Reading the next large entry invalidates the previous array before allocating the next one.
    final var view2 = reader.read(in::read);
    assertThat(view2).isSameAs(view);
    assertThat(view2.index()).isEqualTo(2);
    assertThat(view2.copy()).isEqualTo(second);

    // At EOF, the expired view no longer retains the >4 MiB array.
    assertThat(reader.read(in::read)).isNull();
    assertThat(view.serializedRecord().capacity()).isZero();
    assertThat(view.data().capacity()).isZero();
  }

  @Test
  void shouldRejectMetadataDirectoryExceedingMaximumUniqueU16Keys() {
    // 65,537 entries * 10 bytes + 4 bytes count fits in blockLength, but u16 keys have max 65,536.
    final int impossibleCount = 0x1_0001;
    final var block = new byte[4 + impossibleCount * 10];
    ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).putInt(impossibleCount);

    assertThatThrownBy(() -> MetadataCodec.decode(block, 1))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("invalid count");
  }

  @Test
  void shouldValidateLogIdUtf8EncodingEagerlyInWriterOpen() {
    final var oversizedCluster = "a".repeat(65_536);
    assertThatThrownBy(
            () ->
                BackupSegmentWriter.open(
                    new ByteArrayOutputStream(),
                    new LogId(oversizedCluster, "tenant", 1),
                    TestJournals.HISTORY))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                BackupSegmentWriter.open(
                    new ByteArrayOutputStream(),
                    new LogId("cluster-\uD800", "tenant", 1),
                    TestJournals.HISTORY))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static BackupSegmentWriter writer(final OutputStream out) {
    return BackupSegmentWriter.open(
        out,
        TestJournals.LOG_ID,
        TestJournals.HISTORY,
        BackupSegmentWriter.Options.DEFAULT.withMaxFrameBytes(128 * 1024));
  }

  private static byte[] encodeEntry(final BackupSegmentEntry entry) throws IOException {
    final var out = new ByteArrayOutputStream();
    EntryCodec.write(out, entry);
    return out.toByteArray();
  }

  /** Parses hex fields; spaces only separate fields for readability. */
  private static byte[] hex(final String... fields) {
    return HexFormat.of().parseHex(String.join("", fields).replace(" ", ""));
  }

  private static byte[] mutate(final byte[] bytes, final Consumer<ByteBuffer> mutation) {
    final var copy = bytes.clone();
    mutation.accept(ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN));
    return copy;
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
    // single-segment frames have no window descriptor; their window is the frame content size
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

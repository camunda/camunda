/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.journal.file.MessageHeaderDecoder;
import io.camunda.zeebe.journal.file.MessageHeaderEncoder;
import io.camunda.zeebe.journal.file.RecordDataDecoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.journal.file.RecordMetadataDecoder;
import io.camunda.zeebe.journal.file.RecordMetadataEncoder;
import io.camunda.zeebe.log.format.JournalRecordReader;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.CRC32C;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Encodes and decodes individual journal entries inside a decompressed {@code .seg} frame: a 1-byte
 * frame version, the journal's SBE {@code RecordMetadata} message, and the exact serialized SBE
 * {@code RecordData} message.
 *
 * <p>The minimum readable {@code RecordMetadata} block is pinned to the v1 fields ({@code checksum
 * + length} = 12 bytes) rather than the latest generated SBE {@code BLOCK_LENGTH}, and {@code
 * RecordData} is decoded by {@code zeebe-log-format}'s {@link JournalRecordReader}, which pins
 * {@code index + asqn} = 16 bytes. Adding fixed fields in future schema versions therefore never
 * breaks reading existing 8.11 {@code .seg} files.
 */
final class EntryCodec {

  static final int FRAME_VERSION = 1;

  /** Hard {@code .seg} v1 format limit on a single serialized {@code RecordData} message. */
  static final int MAX_RECORD_DATA_LENGTH = 256 * 1024 * 1024;

  static final int HEADER_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH;

  /** v1 fixed fields of SBE {@code RecordMetadata}: {@code checksum} (8) + {@code length} (4). */
  static final int V1_RECORD_METADATA_BLOCK_LENGTH = 12;

  /**
   * Minimum v1 serialized {@code RecordData} length: SBE header (8) + {@code index} (8) + {@code
   * asqn} (8) + {@code data} length prefix (4).
   */
  static final int V1_RECORD_DATA_MIN_LENGTH =
      HEADER_LENGTH + 16 + RecordDataDecoder.dataHeaderLength();

  /** Offset of the Raft payload bytes inside an entry encoded by {@link #encodeRecordData}. */
  static final int CURRENT_RECORD_DATA_PAYLOAD_OFFSET =
      HEADER_LENGTH + RecordDataEncoder.BLOCK_LENGTH + RecordDataEncoder.dataHeaderLength();

  /**
   * Size of the {@link Reader}'s slab. Entries up to this size are decoded in place; the largest
   * entry prefix (frame version, header, and a {@code u16} block) always fits.
   */
  static final int SLAB_LENGTH = 128 * 1024;

  /** Chunk size for copying off-heap {@link DirectBuffer}s through an on-heap array. */
  private static final int COPY_CHUNK_LENGTH = 64 * 1024;

  /**
   * Payloads up to this size are read directly into one exact array; larger payloads must first
   * prove they are at least this long before their full, possibly corrupt, length is allocated.
   */
  private static final int DIRECT_READ_THRESHOLD = 4 * 1024 * 1024;

  private static final int MIN_PREFIX_LENGTH = 1 + HEADER_LENGTH;
  private static final byte[] EMPTY = new byte[0];

  private EntryCodec() {}

  /** Encodes a {@code RecordData} SBE message (header + body) from raw fields. */
  static byte[] encodeRecordData(final long index, final long asqn, final byte[] raftEntryData) {
    final long total = (long) CURRENT_RECORD_DATA_PAYLOAD_OFFSET + raftEntryData.length;
    if (total > MAX_RECORD_DATA_LENGTH) {
      throw new IllegalArgumentException(
          "Serialized journal record length %d exceeds v1 limit of %d bytes"
              .formatted(total, MAX_RECORD_DATA_LENGTH));
    }
    final var bytes = new byte[(int) total];
    final var buffer = new UnsafeBuffer(bytes);
    new MessageHeaderEncoder()
        .wrap(buffer, 0)
        .blockLength(RecordDataEncoder.BLOCK_LENGTH)
        .templateId(RecordDataEncoder.TEMPLATE_ID)
        .schemaId(RecordDataEncoder.SCHEMA_ID)
        .version(RecordDataEncoder.SCHEMA_VERSION);
    new RecordDataEncoder()
        .wrap(buffer, HEADER_LENGTH)
        .index(index)
        .asqn(asqn)
        .putData(raftEntryData, 0, raftEntryData.length);
    return bytes;
  }

  /** Rejects a serialized {@code RecordData} length outside the v1 format limits. */
  static void requireSerializedLength(final int length) {
    if (length < V1_RECORD_DATA_MIN_LENGTH || length > MAX_RECORD_DATA_LENGTH) {
      throw new IllegalArgumentException("Invalid serialized journal record length " + length);
    }
  }

  /**
   * Validates a caller-supplied serialized {@code RecordData} message against its expected checksum
   * and decodes it into {@code journalRecord}.
   *
   * @param actualChecksum the CRC32C computed over {@code serializedRecord}
   * @throws IllegalArgumentException if the checksums differ or the index is negative
   * @throws MalformedLogEntryException if {@code serializedRecord} is not a valid {@code
   *     RecordData} message
   */
  static JournalRecordReader validateSerialized(
      final long checksum,
      final long actualChecksum,
      final DirectBuffer serializedRecord,
      final JournalRecordReader journalRecord) {
    if (actualChecksum != checksum) {
      throw new IllegalArgumentException(
          "Expected CRC32C checksum %d, but computed %d".formatted(checksum, actualChecksum));
    }
    journalRecord.wrap(serializedRecord);
    if (journalRecord.index() < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative index, but got " + journalRecord.index());
    }
    return journalRecord;
  }

  /** Convenience helper for tests writing one entry without reusing a {@link Writer}. */
  static int write(final OutputStream out, final BackupSegmentEntryView entry) throws IOException {
    return new Writer().write(out, entry.checksum(), entry.serializedRecord());
  }

  /**
   * Convenience helper for tests reading the first entry of a stream without reusing a {@link
   * Reader}.
   */
  static @Nullable BackupSegmentEntry read(final InputStream in) throws IOException {
    final var entry = new Reader().read(in::read);
    return entry == null ? null : entry.copy();
  }

  /** Supplies the decompressed bytes of one frame, with {@link InputStream#read} semantics. */
  @FunctionalInterface
  interface Source {

    /**
     * Reads up to {@code length} bytes into {@code buffer} at {@code offset}, returning the number
     * of bytes read or {@code -1} at the end of the frame.
     */
    int read(byte[] buffer, int offset, int length) throws IOException;
  }

  /**
   * Reusable per-segment entry writer: validates caller-supplied serialized records and writes
   * entries without per-entry allocations, reusing a pre-encoded 21-byte {@code [frameVersion +
   * MessageHeader + RecordMetadata]} prefix. On-heap records are written straight from their
   * backing array; off-heap records are copied through one reused chunk.
   */
  static final class Writer {

    private final byte[] prefix = new byte[1 + HEADER_LENGTH + RecordMetadataEncoder.BLOCK_LENGTH];
    private final RecordMetadataEncoder metadataEncoder = new RecordMetadataEncoder();
    private final byte[] chunk = new byte[COPY_CHUNK_LENGTH];
    private final CRC32C crc = new CRC32C();
    private final JournalRecordReader journalRecord = new JournalRecordReader();

    Writer() {
      prefix[0] = FRAME_VERSION;
      final var buffer = new UnsafeBuffer(prefix);
      new MessageHeaderEncoder()
          .wrap(buffer, 1)
          .blockLength(RecordMetadataEncoder.BLOCK_LENGTH)
          .templateId(RecordMetadataEncoder.TEMPLATE_ID)
          .schemaId(RecordMetadataEncoder.SCHEMA_ID)
          .version(RecordMetadataEncoder.SCHEMA_VERSION);
      metadataEncoder.wrap(buffer, 1 + HEADER_LENGTH);
    }

    /**
     * Validates a caller-supplied serialized {@code RecordData} message: v1 length bounds, CRC32C
     * checksum, v1 {@code RecordData} layout, and a non-negative index.
     *
     * @return a reused reader describing the record until the next call
     * @throws IllegalArgumentException if the length, checksum, or index is invalid
     * @throws MalformedLogEntryException if {@code serializedRecord} is not a valid {@code
     *     RecordData} message
     */
    JournalRecordReader validate(final long checksum, final DirectBuffer serializedRecord) {
      requireSerializedLength(serializedRecord.capacity());
      final long actualChecksum = Crc32c.of(crc, serializedRecord, chunk);
      return validateSerialized(checksum, actualChecksum, serializedRecord, journalRecord);
    }

    /** Writes one entry and returns the number of uncompressed bytes written. */
    int write(final OutputStream out, final long checksum, final DirectBuffer serializedRecord)
        throws IOException {
      final int length = serializedRecord.capacity();
      metadataEncoder.checksum(checksum).length(length);
      out.write(prefix);
      final byte[] array = serializedRecord.byteArray();
      if (array != null) {
        out.write(array, serializedRecord.wrapAdjustment(), length);
      } else {
        for (int offset = 0; offset < length; offset += chunk.length) {
          final int chunkLength = Math.min(chunk.length, length - offset);
          serializedRecord.getBytes(offset, chunk, 0, chunkLength);
          out.write(chunk, 0, chunkLength);
        }
      }
      return prefix.length + length;
    }
  }

  /**
   * Reusable entry reader that decodes entries in place.
   *
   * <p>Entries up to {@value #SLAB_LENGTH} bytes are read into one slab and decoded, checksummed,
   * and sliced there; an entry crossing the slab's end first moves the unread bytes to the slab's
   * start. Only a larger entry is read into a separate scratch array, which is released after an
   * entry above {@value #DIRECT_READ_THRESHOLD} bytes so a single outlier does not keep its memory.
   *
   * <p>Returned views are reused and stay valid until the next {@link #read(Source)}. Instances are
   * not thread-safe.
   */
  static final class Reader {

    private final byte[] slab = new byte[SLAB_LENGTH];
    private final UnsafeBuffer slabBuffer = new UnsafeBuffer(slab);
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final RecordMetadataDecoder metadataDecoder = new RecordMetadataDecoder();
    private final CRC32C crc = new CRC32C();
    private final UnsafeBuffer recordBuffer = new UnsafeBuffer(EMPTY);
    private JournalRecordReader journalRecord = new JournalRecordReader();
    private final EntryView view = new EntryView();
    private byte[] scratch = EMPTY;
    private int start;
    private int end;

    /**
     * Reads the next entry from {@code source}, or returns {@code null} if the source ends right at
     * an entry boundary. Bytes read ahead stay buffered for the next call, so one reader must not
     * switch to another source while bytes remain.
     *
     * @throws BackupSegmentException.Corrupt if the entry is malformed, truncated, or fails its
     *     checksum
     */
    @Nullable BackupSegmentEntryView read(final Source source) throws IOException {
      if (scratch.length > DIRECT_READ_THRESHOLD) {
        releaseLargeBuffer();
      }
      if (!fill(source, 1)) {
        return null;
      }
      final int version = slab[start] & 0xFF;
      if (version != FRAME_VERSION) {
        throw new BackupSegmentException.Corrupt("Unknown entry frame version " + version);
      }
      requireBuffered(source, MIN_PREFIX_LENGTH);
      headerDecoder.wrap(slabBuffer, start + 1);
      if (headerDecoder.schemaId() != RecordMetadataDecoder.SCHEMA_ID
          || headerDecoder.templateId() != RecordMetadataDecoder.TEMPLATE_ID) {
        throw new BackupSegmentException.Corrupt(
            "Expected a journal RecordMetadata message (schema %d, template %d), but got schema %d, template %d"
                .formatted(
                    RecordMetadataDecoder.SCHEMA_ID,
                    RecordMetadataDecoder.TEMPLATE_ID,
                    headerDecoder.schemaId(),
                    headerDecoder.templateId()));
      }
      final int blockLength = headerDecoder.blockLength();
      if (blockLength < V1_RECORD_METADATA_BLOCK_LENGTH) {
        throw new BackupSegmentException.Corrupt(
            "Expected journal RecordMetadata block of at least %d bytes, but got %d"
                .formatted(V1_RECORD_METADATA_BLOCK_LENGTH, blockLength));
      }
      final int prefixLength = MIN_PREFIX_LENGTH + blockLength;
      requireBuffered(source, prefixLength);
      metadataDecoder.wrap(
          slabBuffer, start + MIN_PREFIX_LENGTH, blockLength, headerDecoder.version());
      final long checksum = metadataDecoder.checksum();
      final int length = metadataDecoder.length();
      if (length < V1_RECORD_DATA_MIN_LENGTH || length > MAX_RECORD_DATA_LENGTH) {
        throw new BackupSegmentException.Corrupt("Invalid journal record length " + length);
      }

      if (prefixLength + length <= SLAB_LENGTH) {
        requireBuffered(source, prefixLength + length);
        final int recordOffset = start + prefixLength;
        start = recordOffset + length;
        return readRecord(slab, recordOffset, length, checksum);
      }
      readLargeRecord(source, prefixLength, length);
      return readRecord(scratch, 0, length, checksum);
    }

    /**
     * Ensures at least {@code count} bytes are buffered from {@code start}, moving them to the
     * slab's start when they would cross its end. Returns {@code false} if the source ends first.
     */
    private boolean fill(final Source source, final int count) throws IOException {
      if (end - start >= count) {
        return true;
      }
      if (start + count > slab.length) {
        System.arraycopy(slab, start, slab, 0, end - start);
        end -= start;
        start = 0;
      }
      while (end - start < count) {
        final int read = source.read(slab, end, slab.length - end);
        if (read < 0) {
          return false;
        }
        end += read;
      }
      return true;
    }

    private void requireBuffered(final Source source, final int count) throws IOException {
      if (!fill(source, count)) {
        throw truncated(count, end - start);
      }
    }

    /**
     * Reads a record larger than the slab into {@link #scratch}. A record above {@link
     * #DIRECT_READ_THRESHOLD} is first read into a threshold-sized prefix, so a short source with a
     * corrupt length fails before the full length is allocated, while a valid record peaks at its
     * own size plus that prefix rather than twice its size.
     */
    private void readLargeRecord(final Source source, final int prefixLength, final int length)
        throws IOException {
      final int buffered = end - start - prefixLength;
      final int firstLength = Math.min(length, DIRECT_READ_THRESHOLD);
      if (scratch.length < firstLength) {
        scratch = new byte[firstLength];
      }
      System.arraycopy(slab, start + prefixLength, scratch, 0, buffered);
      start = 0;
      end = 0;
      readFully(source, scratch, buffered, firstLength, prefixLength);
      if (length > scratch.length) {
        scratch = Arrays.copyOf(scratch, length);
      }
      readFully(source, scratch, firstLength, length, prefixLength);
    }

    /** Fills {@code dst[from, to)} from {@code source}. */
    private static void readFully(
        final Source source, final byte[] dst, final int from, final int to, final int prefixLength)
        throws IOException {
      int offset = from;
      while (offset < to) {
        final int read = source.read(dst, offset, to - offset);
        if (read < 0) {
          throw truncated(prefixLength + to, prefixLength + offset);
        }
        offset += read;
      }
    }

    private BackupSegmentEntryView readRecord(
        final byte[] buffer, final int offset, final int length, final long checksum)
        throws BackupSegmentException.Corrupt {
      crc.reset();
      crc.update(buffer, offset, length);
      final long actualChecksum = crc.getValue();
      if (actualChecksum != checksum) {
        throw new BackupSegmentException.Corrupt(
            "Journal entry checksum mismatch: expected %d, but computed %d"
                .formatted(checksum, actualChecksum));
      }
      recordBuffer.wrap(buffer, offset, length);
      try {
        journalRecord.wrap(recordBuffer);
      } catch (final MalformedLogEntryException e) {
        throw new BackupSegmentException.Corrupt("Malformed journal RecordData in .seg entry", e);
      }
      if (journalRecord.index() < 0) {
        throw new BackupSegmentException.Corrupt(
            "Negative journal index %d in .seg entry".formatted(journalRecord.index()));
      }
      return view.wrap(checksum, buffer, offset, recordBuffer, journalRecord);
    }

    private void releaseLargeBuffer() {
      scratch = EMPTY;
      recordBuffer.wrap(EMPTY);
      view.clear();
      // Drop the previous reader instance so its internal data slice cannot retain the old array.
      journalRecord = new JournalRecordReader();
    }

    private static BackupSegmentException.Corrupt truncated(final int expected, final int actual) {
      return new BackupSegmentException.Corrupt(
          "Expected %d bytes of an entry, but only got %d".formatted(expected, actual));
    }
  }

  /**
   * Flyweight {@link BackupSegmentEntryView} over an entry decoded in place by a {@link Reader}.
   */
  static final class EntryView implements BackupSegmentEntryView {

    private static final DirectBuffer EMPTY_BUFFER = new UnsafeBuffer(EMPTY);

    private byte[] buffer = EMPTY;
    private int offset;
    private long index;
    private long asqn;
    private long checksum;
    private int dataOffset;
    private DirectBuffer serializedRecord = EMPTY_BUFFER;
    private DirectBuffer data = EMPTY_BUFFER;

    void clear() {
      buffer = EMPTY;
      offset = 0;
      index = 0;
      asqn = 0;
      checksum = 0;
      dataOffset = 0;
      serializedRecord = EMPTY_BUFFER;
      data = EMPTY_BUFFER;
    }

    EntryView wrap(
        final long checksum,
        final byte[] buffer,
        final int offset,
        final DirectBuffer serializedRecord,
        final JournalRecordReader journalRecord) {
      this.checksum = checksum;
      this.buffer = buffer;
      this.offset = offset;
      this.serializedRecord = serializedRecord;
      index = journalRecord.index();
      asqn = journalRecord.asqn();
      dataOffset = journalRecord.dataOffset();
      data = journalRecord.data();
      return this;
    }

    @Override
    public long index() {
      return index;
    }

    @Override
    public long asqn() {
      return asqn;
    }

    @Override
    public long checksum() {
      return checksum;
    }

    @Override
    public DirectBuffer serializedRecord() {
      return serializedRecord;
    }

    @Override
    public DirectBuffer data() {
      return data;
    }

    @Override
    public BackupSegmentEntry copy() {
      final int length = serializedRecord.capacity();
      return new BackupSegmentEntry(
          index,
          asqn,
          checksum,
          Arrays.copyOfRange(buffer, offset, offset + length),
          dataOffset,
          data.capacity());
    }
  }
}

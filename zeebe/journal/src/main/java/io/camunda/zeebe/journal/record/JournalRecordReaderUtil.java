/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.record;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalException.InvalidIndex;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.util.ChecksumGenerator;
import java.nio.ByteBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/** Common methods used by SegmentWriter and SegmentReader to read records from a buffer. */
public final class JournalRecordReaderUtil {

  private final JournalRecordSerializer serializer;
  private final ChecksumGenerator checksumGenerator = new ChecksumGenerator();

  public JournalRecordReaderUtil(final JournalRecordSerializer serializer) {
    this.serializer = serializer;
  }

  /**
   * Returns the payload length stored in the metadata of the record at {@code position}, without
   * reading the payload or moving {@code buffer}. Returns 0 if the metadata does not fit before
   * {@code limit}, or if the stored length is negative or runs past it: such a corrupt length is
   * reported by reading the record rather than charged to a read pacer first.
   *
   * @param limit the end of the written bytes, at most the buffer's limit
   */
  public int peekPayloadLength(final ByteBuffer buffer, final int position, final int limit) {
    final int end = Math.min(limit, buffer.limit());
    if ((long) position + serializer.getMetadataLength() > end) {
      return 0;
    }
    final var metadataBuffer = new UnsafeBuffer(buffer, position, end - position);
    final int length = serializer.readMetadata(metadataBuffer, 0).length();
    final long bytesAfterMetadata =
        (long) end - position - serializer.getMetadataLength(metadataBuffer, 0);
    return length < 0 || length > bytesAfterMetadata ? 0 : length;
  }

  /**
   * Moves {@code buffer} past the record at its current position, like {@link #read}, but reads
   * only the record's metadata and the index and ASQN at the start of its data. The payload is
   * neither read nor checksummed, so skipping a record never pulls its payload pages from disk;
   * whoever reads the record later verifies its checksum.
   *
   * @return the skipped record's index and ASQN; its data must not be read
   */
  public RecordData skip(final ByteBuffer buffer, final long expectedIndex) {
    buffer.mark();
    if (buffer.position() + serializer.getMetadataLength() > buffer.limit()) {
      throw new CorruptedJournalException(
          "Expected to skip a record, but reached the end of the segment.");
    }

    final int startPosition = buffer.position();
    final UnsafeBuffer directBuffer = new UnsafeBuffer(buffer.slice());
    final RecordMetadata metadata = serializer.readMetadata(directBuffer, 0);
    final int metadataLength = serializer.getMetadataLength(directBuffer, 0);
    final int recordLength = metadata.length();
    if (!fitsBeforeLimit(buffer, startPosition, metadataLength, recordLength)) {
      throw new CorruptedJournalException(
          String.format(
              "Expected to skip a record at position %d, with metadata %s, but reached the end of the segment.",
              startPosition, metadata));
    }

    final RecordData record = serializer.readData(directBuffer, metadataLength);
    if (expectedIndex != record.index()) {
      buffer.reset();
      throw new InvalidIndex(
          String.format(
              "Expected to skip a record with next index %d, but found %d",
              expectedIndex, record.index()));
    }
    buffer.position(startPosition + metadataLength + recordLength);
    return record;
  }

  /**
   * Reads the JournalRecord in the buffer at the current position. After the methods returns, the
   * position of {@code buffer} will be advanced to the next record.
   */
  public JournalRecord read(
      final ByteBuffer buffer, final long expectedIndex, final int frameLength) {
    // Mark the buffer so it can be reset if necessary.
    buffer.mark();

    if (buffer.position() + serializer.getMetadataLength() > buffer.limit()) {
      // This should never happen as this method is invoked always after hasNext() returns true
      throw new CorruptedJournalException(
          "Expected to read a record, but reached the end of the segment.");
    }

    final int startPosition = buffer.position();

    final UnsafeBuffer directBuffer = new UnsafeBuffer(buffer.slice());

    final RecordMetadata metadata = serializer.readMetadata(directBuffer, 0);

    final int metadataLength = serializer.getMetadataLength(directBuffer, 0);
    final var recordLength = metadata.length();
    if (!fitsBeforeLimit(buffer, startPosition, metadataLength, recordLength)) {
      // There is no valid record here. This should not happen, if we have magic headers before
      // each record.
      throw new CorruptedJournalException(
          String.format(
              "Expected to read a record at position %d, with metadata %s, but reached the end of the segment.",
              buffer.position(), metadata));
    }

    // verify checksum
    final long checksum =
        checksumGenerator.compute(buffer, startPosition + metadataLength, recordLength);

    if (checksum != metadata.checksum()) {
      buffer.reset();
      throw new CorruptedJournalException(
          "Record's checksum (%d) doesn't match checksum stored in metadata (%d)."
              .formatted(checksum, metadata.checksum()));
    }

    // Read record
    final RecordData record = serializer.readData(directBuffer, metadataLength);

    if (record != null && expectedIndex != record.index()) {
      buffer.reset();
      throw new InvalidIndex(
          String.format(
              "Expected to read a record with next index %d, but found %d",
              expectedIndex, record.index()));
    }
    buffer.position(startPosition + metadataLength + recordLength);

    // NOTE: the UnsafeBuffer wraps the ByteBuffer via its memory address (unsafe)
    //       if the underlying buffer is unmapped, any access to serializedRecord will crash the JVM
    //       link: https://github.com/camunda/camunda/issues/57609
    return new PersistedJournalRecord(
        metadata,
        record,
        new UnsafeBuffer(buffer, startPosition + metadataLength, recordLength),
        frameLength + metadataLength + recordLength);
  }

  /**
   * Whether a record with the given lengths fits before the buffer's limit. A corrupt record length
   * may be negative or overflow an int sum, so it is checked in long arithmetic.
   */
  private static boolean fitsBeforeLimit(
      final ByteBuffer buffer,
      final int startPosition,
      final int metadataLength,
      final int recordLength) {
    return recordLength >= 0
        && (long) startPosition + metadataLength + recordLength <= buffer.limit();
  }
}

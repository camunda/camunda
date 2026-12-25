/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import io.camunda.zeebe.journal.file.MessageHeaderDecoder;
import io.camunda.zeebe.journal.file.RecordDataDecoder;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Reusable, allocation-free reader for journal records ({@code RecordData} in {@code
 * journal-schema.xml}).
 *
 * <p>{@link #wrap(DirectBuffer)} validates one record and exposes its fields through this reader
 * until the next call; {@link #data()} is a reused zero-copy view over the wrapped buffer. Use
 * {@link JournalRecord#readFrom(DirectBuffer)} for a one-shot, immutable {@link JournalRecord}.
 *
 * <p>Instances are not thread-safe.
 */
public final class JournalRecordReader {

  private static final DirectBuffer EMPTY_BUFFER = new UnsafeBuffer(new byte[0]);
  private static final int RECORD_DATA_V0_BLOCK_LENGTH =
      RecordDataDecoder.asqnEncodingOffset() + RecordDataDecoder.asqnEncodingLength();

  private final MessageHeaderDecoder header = new MessageHeaderDecoder();
  private final RecordDataDecoder recordData = new RecordDataDecoder();
  private final UnsafeBuffer data = new UnsafeBuffer();
  private long index;
  private long asqn;
  private int dataOffset;

  /**
   * Validates and decodes one journal record ({@code RecordData} message).
   *
   * <p>The buffer must hold exactly one record; trailing bytes are only accepted for schema
   * versions newer than this reader's.
   *
   * @return this reader, describing the decoded record until the next call
   * @throws MalformedLogEntryException if the bytes are truncated, have trailing bytes, or do not
   *     encode a {@code RecordData} message
   */
  public JournalRecordReader wrap(final DirectBuffer buffer) {
    Objects.requireNonNull(buffer, "buffer");
    SbeUtil.wrapSafely(
        buffer, 0, header, recordData, RECORD_DATA_V0_BLOCK_LENGTH, "journal record");
    final int dataHeaderOffset = recordData.limit();
    SbeUtil.requireVarData(
        buffer, dataHeaderOffset, RecordDataDecoder.dataHeaderLength(), "journal record's data");
    try {
      index = recordData.index();
      asqn = recordData.asqn();
      recordData.wrapData(data);
      SbeUtil.requireDecodedEnd(
          buffer,
          recordData.limit(),
          recordData.actingVersion(),
          RecordDataDecoder.SCHEMA_VERSION,
          "journal record");
    } catch (final IndexOutOfBoundsException e) {
      throw new MalformedLogEntryException("Truncated journal record", e);
    }
    dataOffset = dataHeaderOffset + RecordDataDecoder.dataHeaderLength();
    return this;
  }

  /**
   * Detaches this reader from the last wrapped buffer so it no longer references the caller's
   * memory. The reader stays reusable; {@link #data()} is empty until the next {@link
   * #wrap(DirectBuffer)}.
   */
  public void reset() {
    header.wrap(EMPTY_BUFFER, 0);
    recordData.wrap(EMPTY_BUFFER, 0, 0, 0);
    data.wrap(EMPTY_BUFFER);
    index = 0;
    asqn = 0;
    dataOffset = 0;
  }

  /** The journal index of the last wrapped record. */
  public long index() {
    return index;
  }

  /** The application sequence number of the last wrapped record, or {@code -1} if none. */
  public long asqn() {
    return asqn;
  }

  /**
   * Reused zero-copy view over the last wrapped record's Raft entry bytes; valid until the next
   * {@link #wrap(DirectBuffer)}.
   */
  public DirectBuffer data() {
    return data;
  }

  /** Byte offset of {@link #data()} inside the last wrapped buffer. */
  public int dataOffset() {
    return dataOffset;
  }
}

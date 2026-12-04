/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import org.agrona.DirectBuffer;

/**
 * Read-only view of one encoded log record inside a Raft application entry's data.
 *
 * <p>Instances returned by a {@link RawLogRecordCursor} may be reused across calls to {@link
 * RawLogRecordCursor#next()} to avoid per-record allocations. Callers must copy any fields or bytes
 * they want to retain before advancing or closing the cursor.
 */
public interface RawLogRecord {

  /** Log entry descriptor version (currently {@code 1}; older entries may be {@code 0}). */
  short version();

  /** Whether the stream processor should skip processing this record. */
  boolean shouldSkipProcessing();

  /** The record's position in the partition's log. */
  long position();

  /** The position of the record that caused this one, or negative if none. */
  long sourceRecordPosition();

  /** The record's key, or {@code -1} if none. */
  long key();

  /** The record's timestamp in epoch milliseconds. */
  long timestamp();

  /** The buffer containing the encoded {@code RecordMetadata}. */
  DirectBuffer metadataBuffer();

  /** Byte offset of the encoded {@code RecordMetadata} in {@link #metadataBuffer()}. */
  int metadataOffset();

  /** Byte length of the encoded {@code RecordMetadata}. */
  int metadataLength();

  /** The buffer containing the encoded record value payload. */
  DirectBuffer valueBuffer();

  /** Byte offset of the encoded record value payload in {@link #valueBuffer()}. */
  int valueOffset();

  /** Byte length of the encoded record value payload. */
  int valueLength();

  /**
   * Opens a {@link RawLogRecordCursor} over a Raft application entry's data. Does not copy the
   * buffer; records are validated and returned via a single reused flyweight as the caller advances
   * the cursor.
   */
  static RawLogRecordCursor<RuntimeException> readFrom(final DirectBuffer applicationData) {
    return RawLogRecordScanner.open(applicationData);
  }
}

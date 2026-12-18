/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.records;

import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Read-only view of one log record during streaming traversal.
 *
 * <p>Instances returned by {@link LogRecordReader#next()} are reused across records. Callers can
 * inspect header fields to skip uninteresting records without copying bytes or deserializing
 * MsgPack values, and call {@link #decode()} only for records they want to keep before advancing or
 * closing the reader.
 */
public interface LogRecordView {

  /** The partition this record belongs to. */
  int partitionId();

  /** The record's position in the partition's log. */
  long position();

  /** The position of the record that caused this one, or negative if none. */
  long sourceRecordPosition();

  /** The record's key, or {@code -1} if none. */
  long key();

  /** The record's timestamp in epoch milliseconds. */
  long timestamp();

  /** The record type ({@link RecordType#SBE_UNKNOWN} or {@link RecordType#NULL_VAL} if unknown). */
  RecordType recordType();

  /** The value type ({@link ValueType#SBE_UNKNOWN} or {@link ValueType#NULL_VAL} if unknown). */
  ValueType valueType();

  /** The encoded value type byte, unsigned (0..255). */
  int rawValueType();

  /** The encoded intent byte, unsigned (0..255). */
  int rawIntent();

  /** The broker version that wrote this record (e.g. {@code "8.11.0"}). */
  String brokerVersion();

  /**
   * Whether this reader has a decoder registered for {@link #valueType()}.
   *
   * <p>Returning {@code true} does not guarantee that {@link #decode()} returns {@link
   * LogRecord.Known}: a record written by a newer broker whose MsgPack payload contains an
   * unrecognized enum constant decodes to {@link LogRecord.Unknown}.
   */
  boolean isKnownValueType();

  /**
   * Returns the underlying wire-level {@link RawLogRecord} (including raw metadata and value
   * buffers) without copying or decoding.
   *
   * <p>The returned view shares this {@link LogRecordView}'s lifetime and is only valid until the
   * next {@link LogRecordReader#next()} or {@link LogRecordReader#close()} call. Callers that want
   * to retain the raw bytes must copy them from {@link RawLogRecord#metadataBuffer()} and {@link
   * RawLogRecord#valueBuffer()} before advancing.
   */
  RawLogRecord raw();

  /**
   * Copies and decodes this record into a self-contained {@link LogRecord} (either {@link
   * LogRecord.Known} or {@link LogRecord.Unknown}) that outlives the current cursor position.
   * Unrecognized value types retain their bytes without parsing the payload.
   *
   * @throws MalformedLogEntryException if the metadata or a known value type's payload is corrupt,
   *     or if a record from this or an older broker version contains an unrecognized enum constant
   */
  LogRecord decode();

  /**
   * Decodes the value as a self-contained map without constructing a typed record. Integers decode
   * as {@code Integer}, {@code Long}, or {@code BigInteger} depending on size, and floating-point
   * values as {@code Double}.
   *
   * @throws MalformedLogEntryException if the metadata is invalid or the value is not a valid
   *     MsgPack map
   */
  default Map<String, @Nullable Object> asMap() {
    return LogRecordReader.asMap(raw());
  }
}

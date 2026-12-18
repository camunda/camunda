/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.records;

import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import java.util.Map;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/**
 * One decoded record from a partition's log. A reader older than the partition's broker can meet
 * value types or enum literals it does not know; those are returned as {@link Unknown} instead of
 * failing, so callers can skip and report them (including the broker version that wrote them).
 */
public sealed interface LogRecord {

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

  /** A record whose value this reader can decode. */
  record Known(Record<?> record) implements LogRecord {

    public Known {
      Objects.requireNonNull(record, "record");
    }

    @Override
    public int partitionId() {
      return record.getPartitionId();
    }

    @Override
    public long position() {
      return record.getPosition();
    }

    @Override
    public long sourceRecordPosition() {
      return record.getSourceRecordPosition();
    }

    @Override
    public long key() {
      return record.getKey();
    }

    @Override
    public long timestamp() {
      return record.getTimestamp();
    }
  }

  /**
   * A record this reader could not decode into a typed {@link Record} (either an unrecognized value
   * type, or a known value type from a newer broker containing an unrecognized enum constant).
   *
   * @param partitionId the partition this record belongs to
   * @param position the record's position in the partition's log
   * @param sourceRecordPosition the position of the record that caused this one, or negative if
   *     none
   * @param key the record's key, or {@code -1} if none
   * @param timestamp the record's timestamp in epoch milliseconds
   * @param recordType the record type ({@link RecordType#SBE_UNKNOWN} or {@link
   *     RecordType#NULL_VAL} if unrecognized)
   * @param valueType the value type as encoded, unsigned (0..255)
   * @param intent the intent as encoded, unsigned (0..255)
   * @param brokerVersion the broker version that wrote this record (e.g. {@code "8.11.0"}), or
   *     {@code "0.0.0"} if absent in older metadata
   * @param rawValue a copy of the encoded value, possibly empty or opaque for unknown value types
   * @param reason why this record could not be decoded into a typed {@link Record}
   */
  record Unknown(
      int partitionId,
      long position,
      long sourceRecordPosition,
      long key,
      long timestamp,
      RecordType recordType,
      int valueType,
      int intent,
      String brokerVersion,
      DirectBuffer rawValue,
      Reason reason)
      implements LogRecord {

    public Unknown {
      Objects.requireNonNull(recordType, "recordType");
      Objects.requireNonNull(brokerVersion, "brokerVersion");
      Objects.requireNonNull(rawValue, "rawValue");
      Objects.requireNonNull(reason, "reason");
    }

    /**
     * Decodes the retained value as a fresh map, including fields unknown to this reader. Integers
     * decode as {@code Integer}, {@code Long}, or {@code BigInteger} depending on size, and
     * floating-point values as {@code Double}.
     *
     * @throws MalformedLogEntryException if the value is not a valid MsgPack map
     */
    public Map<String, @Nullable Object> asMap() {
      return LogRecordReader.asMap(rawValue, position);
    }

    /** Why a record could not be decoded into a typed {@link Record}. */
    public enum Reason {
      /** This reader has no decoder registered for {@link Unknown#valueType()}. */
      UNKNOWN_VALUE_TYPE,
      /**
       * The record's {@link Unknown#valueType()} is known, but its MsgPack payload contains an enum
       * constant not present in this reader's protocol model (written by a newer broker version).
       */
      UNKNOWN_ENUM_VALUE
    }
  }
}

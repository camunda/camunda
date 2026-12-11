/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.log.format.JournalRecordReader;
import java.util.Arrays;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * One immutable journal entry as embedded in a {@code .seg} backup object.
 *
 * <p>Preserving {@link #serializedRecord()} verbatim avoids re-encoding {@code RecordData} on
 * upload, rollup, and restore so journal checksums remain valid across SBE schema versions and
 * entries can be appended directly back to a journal. Construction is restricted to validated
 * factories so {@link #index()} and {@link #asqn()} are guaranteed to match {@link
 * #serializedRecord()}. The entry owns its bytes: factories copy their input, and each returned
 * buffer is a fresh, writable view over those bytes that callers must not mutate.
 */
public final class BackupSegmentEntry implements BackupSegmentEntryView {

  private final long index;
  private final long asqn;
  private final byte[] serializedRecord;
  private final int dataOffset;
  private final int dataLength;

  BackupSegmentEntry(
      final long index,
      final long asqn,
      final byte[] serializedRecord,
      final int dataOffset,
      final int dataLength) {
    this.index = index;
    this.asqn = asqn;
    this.serializedRecord = serializedRecord;
    this.dataOffset = dataOffset;
    this.dataLength = dataLength;
  }

  /**
   * Creates an entry from a serialized {@code RecordData} SBE message, verifying length bounds and
   * v1 fixed block extent, and reading {@code index} and {@code asqn} from the serialized bytes.
   *
   * @throws IllegalArgumentException if {@code serializedRecord} violates size bounds or has a
   *     negative index
   * @throws io.camunda.zeebe.log.format.MalformedLogEntryException if {@code serializedRecord} is
   *     not a valid SBE {@code RecordData} message
   */
  public static BackupSegmentEntry fromSerialized(final byte[] serializedRecord) {
    Objects.requireNonNull(serializedRecord, "serializedRecord");
    EntryCodec.requireSerializedLength(serializedRecord.length);
    return fromOwnedSerialized(serializedRecord.clone());
  }

  /**
   * Creates an entry directly from a {@link DirectBuffer} holding a serialized {@code RecordData}
   * SBE message, copying its bytes once into the entry's owned backing array.
   *
   * @throws IllegalArgumentException if {@code serializedRecord} violates size bounds or has a
   *     negative index
   * @throws io.camunda.zeebe.log.format.MalformedLogEntryException if {@code serializedRecord} is
   *     not a valid SBE {@code RecordData} message
   */
  public static BackupSegmentEntry fromSerialized(final DirectBuffer serializedRecord) {
    Objects.requireNonNull(serializedRecord, "serializedRecord");
    final int length = serializedRecord.capacity();
    EntryCodec.requireSerializedLength(length);
    final var owned = new byte[length];
    serializedRecord.getBytes(0, owned);
    return fromOwnedSerialized(owned);
  }

  private static BackupSegmentEntry fromOwnedSerialized(final byte[] owned) {
    final var record =
        EntryCodec.validateSerialized(new UnsafeBuffer(owned), new JournalRecordReader());
    return new BackupSegmentEntry(
        record.index(), record.asqn(), owned, record.dataOffset(), record.data().capacity());
  }

  /**
   * Encodes an entry from its journal fields and raw Raft entry payload using the current {@code
   * RecordData} SBE schema version.
   */
  public static BackupSegmentEntry create(
      final long index, final long asqn, final byte[] raftEntryData) {
    Objects.requireNonNull(raftEntryData, "raftEntryData");
    if (index < 0) {
      throw new IllegalArgumentException("Expected a non-negative index, but got " + index);
    }
    final var serialized = EntryCodec.encodeRecordData(index, asqn, raftEntryData);
    final int dataOffset = EntryCodec.CURRENT_RECORD_DATA_PAYLOAD_OFFSET;
    return new BackupSegmentEntry(index, asqn, serialized, dataOffset, raftEntryData.length);
  }

  @Override
  public long index() {
    return index;
  }

  @Override
  public long asqn() {
    return asqn;
  }

  /**
   * Returns a fresh view over this entry's exact serialized SBE {@code RecordData} bytes. The view
   * is not enforced read-only; callers must not mutate it.
   */
  @Override
  public DirectBuffer serializedRecord() {
    return new UnsafeBuffer(serializedRecord);
  }

  /**
   * Returns a fresh view over the Raft entry bytes inside {@link #serializedRecord()}. The view is
   * not enforced read-only; callers must not mutate it.
   */
  @Override
  public DirectBuffer data() {
    return new UnsafeBuffer(serializedRecord, dataOffset, dataLength);
  }

  /** Returns this entry, which is already immutable. */
  @Override
  public BackupSegmentEntry copy() {
    return this;
  }

  @Override
  public boolean equals(final Object o) {
    return o instanceof final BackupSegmentEntry other
        && index == other.index
        && asqn == other.asqn
        && Arrays.equals(serializedRecord, other.serializedRecord);
  }

  @Override
  public int hashCode() {
    return Objects.hash(index, asqn, Arrays.hashCode(serializedRecord));
  }

  @Override
  public String toString() {
    return "BackupSegmentEntry[index=%d, asqn=%d, serializedRecord=%d bytes]"
        .formatted(index, asqn, serializedRecord.length);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import java.util.Objects;
import org.agrona.DirectBuffer;

/**
 * Decoded envelope of one journal record ({@code RecordData} in {@code journal-schema.xml}).
 *
 * <p>{@link #data()} is a zero-copy view over the input buffer and carries the encoded {@link
 * RaftEntry}.
 *
 * @param index the journal index
 * @param asqn the application sequence number (first record position, or {@code -1} if none)
 * @param data slice of the input buffer holding the Raft entry bytes
 */
public record JournalRecord(long index, long asqn, DirectBuffer data) {

  public JournalRecord {
    Objects.requireNonNull(data, "data");
  }

  /**
   * Decodes one journal record ({@code RecordData} message) into its index, ASQN, and zero-copy
   * Raft entry payload. Hot paths decoding many records should reuse a {@link JournalRecordReader}
   * instead.
   *
   * <p>The buffer must hold exactly one record; trailing bytes are only accepted for schema
   * versions newer than this reader's.
   *
   * @throws MalformedLogEntryException if the bytes are truncated, have trailing bytes, or do not
   *     encode a {@code RecordData} message
   */
  public static JournalRecord readFrom(final DirectBuffer buffer) {
    // a fresh reader owns its data view, so the record may keep it
    final var reader = new JournalRecordReader().wrap(buffer);
    return new JournalRecord(reader.index(), reader.asqn(), reader.data());
  }

  /**
   * Decodes the nested {@link RaftEntry} carried by {@link #data()}.
   *
   * @throws MalformedLogEntryException if {@link #data()} is truncated or does not encode a valid
   *     Raft entry
   */
  public RaftEntry readRaftEntry() {
    return RaftEntry.readFrom(data);
  }
}

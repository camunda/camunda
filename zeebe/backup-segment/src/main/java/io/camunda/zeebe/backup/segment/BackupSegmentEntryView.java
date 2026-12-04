/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import org.agrona.DirectBuffer;

/**
 * Read-only view of one validated journal entry as embedded in a {@code .seg} backup object: its
 * journal index, ASQN, CRC32C checksum, and exact serialized SBE {@code RecordData} bytes (from
 * {@code journal-schema.xml}).
 *
 * <p>Views returned while reading a {@code .seg} object may be reused across entries; callers must
 * {@link #copy()} an entry they want to retain before advancing or closing the reader. The returned
 * buffers are zero-copy views over the entry's bytes and must not be mutated.
 *
 * <p>The hierarchy is sealed so every view was validated on construction: {@link #index()}, {@link
 * #asqn()}, and {@link #checksum()} always match {@link #serializedRecord()}.
 */
public sealed interface BackupSegmentEntryView permits BackupSegmentEntry, EntryCodec.EntryView {

  /** The journal index. */
  long index();

  /** The application sequence number (first record position, or {@code -1} if none). */
  long asqn();

  /** The CRC32C checksum of {@link #serializedRecord()}. */
  long checksum();

  /** The exact serialized SBE {@code RecordData} message. */
  DirectBuffer serializedRecord();

  /** The Raft entry bytes carried inside {@link #serializedRecord()}. */
  DirectBuffer data();

  /** Returns an immutable entry with the same contents that outlives this view. */
  BackupSegmentEntry copy();
}

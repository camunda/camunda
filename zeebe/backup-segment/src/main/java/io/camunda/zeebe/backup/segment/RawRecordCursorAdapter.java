/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.log.format.RaftEntryReader;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.log.format.RawLogRecordCursor;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * Adapts a {@link BackupSegmentEntryCursor} into a {@link RawLogRecordCursor}, skipping
 * non-application Raft entries and letting {@link
 * io.camunda.zeebe.log.format.MalformedLogEntryException} and transport {@link IOException}
 * propagate directly without wrapping.
 *
 * <p>Reads each entry's records through one reused {@link RaftEntryReader}, so traversal allocates
 * nothing per entry. Any failure transitions this adapter to a terminal failed state and closes the
 * entry cursor so retrying {@link #next()} can never silently skip a malformed entry or return a
 * false EOF.
 */
final class RawRecordCursorAdapter extends CursorLifecycle<RawLogRecord>
    implements RawLogRecordCursor<IOException> {

  private final BackupSegmentEntryCursor entries;
  private RaftEntryReader raftEntryReader = new RaftEntryReader();
  private @Nullable RawLogRecordCursor<RuntimeException> currentRecords;
  private boolean currentEntryIsLarge;

  RawRecordCursorAdapter(final BackupSegmentEntryCursor entries) {
    this.entries = entries;
  }

  @Override
  public @Nullable RawLogRecord next() throws IOException {
    return advance();
  }

  @Override
  public void close() throws IOException {
    closeOnce();
  }

  @Override
  @Nullable RawLogRecord readNext() throws IOException {
    while (true) {
      if (currentRecords != null) {
        final var record = currentRecords.next();
        if (record != null) {
          return record;
        }
        currentRecords = null;
        releaseLargeReader();
      }
      final var entry = entries.next();
      if (entry == null) {
        return null;
      }
      currentEntryIsLarge = entry.serializedRecord().capacity() > EntryCodec.DIRECT_READ_THRESHOLD;
      currentRecords = raftEntryReader.readRecords(entry.data());
    }
  }

  @Override
  void release() throws IOException {
    currentRecords = null;
    releaseLargeReader();
    entries.close();
  }

  private void releaseLargeReader() {
    if (currentEntryIsLarge) {
      raftEntryReader = new RaftEntryReader();
      currentEntryIsLarge = false;
    }
  }
}

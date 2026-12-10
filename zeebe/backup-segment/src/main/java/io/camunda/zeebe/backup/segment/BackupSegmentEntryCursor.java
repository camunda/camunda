/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.log.format.RawLogRecordCursor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Pull-based streaming cursor over the journal entries of a {@code .seg} object.
 *
 * <p>Callers drive pacing and early termination directly and must close the cursor (typically via
 * try-with-resources) to release native zstd decompression resources. Like {@code
 * RawLogRecordCursor}, the cursor reuses one {@link BackupSegmentEntryView} across entries instead
 * of allocating per entry.
 *
 * <p><strong>Deferred integrity verification:</strong> Each zstd frame's 4-byte XXH64 content
 * checksum is verified only when decompression reaches the end of that frame. Entries returned by
 * {@link #next()} (and records returned via {@link #records()}) from an in-progress frame have not
 * yet passed frame checksum verification, and {@link #close()} does not drain or verify remaining
 * bytes of an unexhausted frame. Consumers that require verified data before durable side effects
 * must stage copies until the cursor (or frame) is exhausted without error, or use {@link
 * #readAll()}.
 */
public interface BackupSegmentEntryCursor extends AutoCloseable {

  /**
   * Returns the next entry, or {@code null} when no more entries remain or this cursor has been
   * closed.
   *
   * <p>The returned view may be reused: it is only valid until the next call to {@code next()} or
   * {@link #close()}. Call {@link BackupSegmentEntryView#copy()} to retain an entry.
   */
  @Nullable BackupSegmentEntryView next() throws IOException;

  @Override
  void close() throws IOException;

  /**
   * Adapts this entry cursor into a {@link RawLogRecordCursor} that plugs directly into {@code
   * LogRecordReader.open(...)}. Non-application Raft entries are skipped; closing the returned
   * cursor closes this entry cursor.
   */
  default RawLogRecordCursor<IOException> records() {
    return new RawRecordCursorAdapter(this);
  }

  /** Eagerly copies all remaining entries from this cursor and closes it. */
  default List<BackupSegmentEntry> readAll() throws IOException {
    final var entries = new ArrayList<BackupSegmentEntry>();
    try (this) {
      for (BackupSegmentEntryView entry; (entry = next()) != null; ) {
        entries.add(entry.copy());
      }
    }
    return List.copyOf(entries);
  }
}

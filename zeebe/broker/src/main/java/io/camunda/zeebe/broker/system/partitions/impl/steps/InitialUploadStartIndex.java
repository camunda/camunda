/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.zeebe.journal.JournalReader;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The journal index a partition without {@link io.camunda.zeebe.backup.upload.UploadProgress}
 * starts uploading from: the entry holding the latest backup's checkpoint position, or a pre-head
 * index if compaction already removed it, so the uploader reports the gap.
 *
 * <p>Resolved on first use, on the upload worker, and kept for the rest of the leadership, so later
 * uploads neither read the checkpoint state nor scan the journal again. A failure to read the
 * backup position or the journal is not kept: it fails the upload, which retries under its outage
 * backoff. Treating such a failure as "no backup" would start a new history at the journal head and
 * mark it contiguous, even if records after the backup were already compacted.
 */
final class InitialUploadStartIndex implements LongSupplier {

  private final LongSupplier latestBackupPosition;
  private final Supplier<JournalReader> readerSupplier;

  private boolean resolved;
  private long startIndex;

  /**
   * @param latestBackupPosition reads the checkpoint position of the latest backup, or a
   *     non-positive value if there is none; throws if it cannot be read
   * @param readerSupplier opens a reader on the partition's committed journal
   */
  InitialUploadStartIndex(
      final LongSupplier latestBackupPosition, final Supplier<JournalReader> readerSupplier) {
    this.latestBackupPosition =
        Objects.requireNonNull(latestBackupPosition, "latestBackupPosition");
    this.readerSupplier = Objects.requireNonNull(readerSupplier, "readerSupplier");
  }

  @Override
  public synchronized long getAsLong() {
    if (!resolved) {
      startIndex = resolve(latestBackupPosition.getAsLong(), readerSupplier);
      resolved = true;
    }
    return startIndex;
  }

  static long resolve(
      final long initialBackupPosition, final Supplier<JournalReader> readerSupplier) {
    if (initialBackupPosition <= 0L) {
      return 0L;
    }
    try (final JournalReader reader = readerSupplier.get()) {
      final long journalFirstIndex = reader.seekToFirst();
      reader.seekToAsqn(initialBackupPosition);
      // Verify that a retained application entry actually covers initialBackupPosition.
      // seekToAsqn() falls back to journalFirstIndex when no retained entry has ASQN <= target;
      // treating that fallback as contiguous would silently drop records after the backup.
      while (reader.hasNext()) {
        final var record = reader.next();
        final long asqn = record.asqn();
        if (asqn < 0L) {
          continue;
        }
        if (asqn <= initialBackupPosition) {
          return record.index();
        }
        // First retained application entry already starts past initialBackupPosition -> compacted.
        return journalFirstIndex > 1L ? journalFirstIndex - 1L : 0L;
      }
      // Empty journal or only non-application entries remain; if already compacted past index 1,
      // signal a pre-head start index so LogUploader flags a gap unless upload progress or store
      // segments already cover past journalFirstIndex.
      return journalFirstIndex > 1L ? journalFirstIndex - 1L : 0L;
    }
  }
}

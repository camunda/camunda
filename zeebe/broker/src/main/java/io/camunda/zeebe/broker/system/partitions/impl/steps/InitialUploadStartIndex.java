/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.zeebe.backup.upload.LogUploader.InitialUploadStart;
import io.camunda.zeebe.journal.JournalReader;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Where a partition without {@link io.camunda.zeebe.backup.upload.UploadProgress} starts uploading.
 * The confirmed checkpoint index is the entry holding the latest backup's checkpoint position, or a
 * pre-head index if compaction already removed it, so the uploader reports the gap. Uploads start
 * at that checkpoint or, if earlier, right after the latest local snapshot (but not before the
 * journal head): a partition switching from backups without log uploads then also uploads the log a
 * restore needs on top of that snapshot, instead of only being restorable from a snapshot taken
 * after the checkpoint.
 *
 * <p>Resolved on first use, on the upload worker, and kept for the rest of the leadership, so later
 * uploads neither read the checkpoint state nor scan the journal again. A failure to read the
 * backup position, the latest snapshot, or the journal is not kept: it fails the upload, which
 * retries under its outage backoff. Treating such a failure as "no backup" would start a new
 * history at the journal head and mark it contiguous, even if records after the backup were already
 * compacted.
 */
final class InitialUploadStartIndex implements Supplier<InitialUploadStart> {

  private final LongSupplier latestBackupPosition;
  private final LongSupplier latestSnapshotIndex;
  private final Supplier<JournalReader> readerSupplier;

  private @Nullable InitialUploadStart resolved;

  /**
   * @param latestBackupPosition reads the checkpoint position of the latest backup, or a
   *     non-positive value if there is none; throws if it cannot be read
   * @param latestSnapshotIndex reads the index of the latest local snapshot, or 0 if there is none
   * @param readerSupplier opens a reader on the partition's committed journal
   */
  InitialUploadStartIndex(
      final LongSupplier latestBackupPosition,
      final LongSupplier latestSnapshotIndex,
      final Supplier<JournalReader> readerSupplier) {
    this.latestBackupPosition =
        Objects.requireNonNull(latestBackupPosition, "latestBackupPosition");
    this.latestSnapshotIndex = Objects.requireNonNull(latestSnapshotIndex, "latestSnapshotIndex");
    this.readerSupplier = Objects.requireNonNull(readerSupplier, "readerSupplier");
  }

  @Override
  public synchronized InitialUploadStart get() {
    if (resolved == null) {
      resolved =
          resolve(
              latestBackupPosition.getAsLong(), latestSnapshotIndex.getAsLong(), readerSupplier);
    }
    return resolved;
  }

  static InitialUploadStart resolve(
      final long initialBackupPosition,
      final long latestSnapshotIndex,
      final Supplier<JournalReader> readerSupplier) {
    if (initialBackupPosition <= 0L) {
      return InitialUploadStart.FROM_HEAD;
    }
    try (final JournalReader reader = readerSupplier.get()) {
      final long journalFirstIndex = reader.seekToFirst();
      final long checkpointIndex =
          checkpointIndex(reader, initialBackupPosition, journalFirstIndex);
      final long snapshotTailStart =
          Math.max(journalFirstIndex, latestSnapshotIndex > 0L ? latestSnapshotIndex + 1L : 1L);
      return new InitialUploadStart(Math.min(checkpointIndex, snapshotTailStart), checkpointIndex);
    }
  }

  private static long checkpointIndex(
      final JournalReader reader, final long initialBackupPosition, final long journalFirstIndex) {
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

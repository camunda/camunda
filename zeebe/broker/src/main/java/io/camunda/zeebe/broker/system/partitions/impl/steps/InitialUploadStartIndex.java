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
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Where a partition without {@link io.camunda.zeebe.backup.upload.UploadProgress} starts uploading.
 * The confirmed checkpoint index is the entry holding the latest backup's checkpoint position.
 * Uploads start at that checkpoint or, if earlier, right after the latest local snapshot (but not
 * before the journal head): a partition switching from backups without log uploads then also
 * uploads the log a restore needs on top of that snapshot, instead of only being restorable from a
 * snapshot taken after the checkpoint.
 *
 * <p>If compaction already removed the checkpoint entry, e.g. on a partition restored from an older
 * backup into a new store path, the checkpoint index is a pre-head index and uploads start at the
 * journal head, the first entry still held: the uploader then starts a new non-contiguous range
 * there, unless its history already holds uploads, which the gap then fails.
 *
 * <p>Resolved on the upload worker, and kept while the latest backup position stays the same, so
 * later uploads only read that position instead of scanning the journal again. A newer backup is
 * resolved again: while uploads have no progress yet, its retained checkpoint may supersede a gap
 * that the compacted checkpoint of an older backup cannot. A failure to read the backup position,
 * the latest snapshot, or the journal is not kept: it fails the upload, which retries under its
 * outage backoff. Treating such a failure as "no backup" would start a new history at the journal
 * head and mark it contiguous, even if records after the backup were already compacted.
 */
final class InitialUploadStartIndex implements Supplier<InitialUploadStart> {

  private final LongSupplier latestBackupPosition;
  private final LongPredicate storedCheckpoint;
  private final LongSupplier latestSnapshotIndex;
  private final Supplier<JournalReader> readerSupplier;

  private @Nullable ResolvedStart resolved;

  /**
   * @param latestBackupPosition reads the checkpoint position of the latest backup, or a
   *     non-positive value if there is none; throws if it cannot be read
   * @param storedCheckpoint verifies the checkpoint position against the active destination
   * @param latestSnapshotIndex reads the index of the latest local snapshot, or 0 if there is none
   * @param readerSupplier opens a reader on the partition's committed journal
   */
  InitialUploadStartIndex(
      final LongSupplier latestBackupPosition,
      final LongPredicate storedCheckpoint,
      final LongSupplier latestSnapshotIndex,
      final Supplier<JournalReader> readerSupplier) {
    this.latestBackupPosition =
        Objects.requireNonNull(latestBackupPosition, "latestBackupPosition");
    this.storedCheckpoint = Objects.requireNonNull(storedCheckpoint, "storedCheckpoint");
    this.latestSnapshotIndex = Objects.requireNonNull(latestSnapshotIndex, "latestSnapshotIndex");
    this.readerSupplier = Objects.requireNonNull(readerSupplier, "readerSupplier");
  }

  @Override
  public synchronized InitialUploadStart get() {
    final long backupPosition = latestBackupPosition.getAsLong();
    if (resolved == null || resolved.backupPosition() != backupPosition) {
      // An unverified checkpoint cannot supersede a gap. Request index 1 so a compacted
      // journal starts a non-contiguous range at its head instead of claiming full coverage.
      final var start =
          backupPosition > 0 && !storedCheckpoint.test(backupPosition)
              ? new InitialUploadStart(1L, 0L)
              : resolve(backupPosition, latestSnapshotIndex.getAsLong(), readerSupplier);
      resolved = new ResolvedStart(backupPosition, start);
    }
    return resolved.start();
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
      if (checkpointIndex < journalFirstIndex) {
        return new InitialUploadStart(journalFirstIndex, checkpointIndex);
      }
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
    // the checkpoint was compacted too.
    return journalFirstIndex > 1L ? journalFirstIndex - 1L : 0L;
  }

  private record ResolvedStart(long backupPosition, InitialUploadStart start) {}
}

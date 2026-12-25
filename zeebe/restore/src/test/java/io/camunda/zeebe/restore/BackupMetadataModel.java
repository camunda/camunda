/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.processing.CheckpointBackupConfirmedApplier;
import io.camunda.zeebe.backup.processing.CheckpointBackupDeletedApplier;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * One partition's checkpoint and backup range state, mirroring {@link
 * CheckpointBackupConfirmedApplier} and {@link CheckpointBackupDeletedApplier}: a backup extends
 * the range of the latest backup if it was verified to continue it, or, if its continuity was not
 * verified, if its log starts at most one position after it, and starts a new range otherwise; a
 * deleted backup shrinks or splits the range containing it and drops the checkpoints before the
 * first remaining range.
 */
final class BackupMetadataModel {

  private static final Instant LAST_UPDATED = Instant.parse("2025-01-01T00:00:00Z");
  // CheckpointRecord.NOT_CONTIGUOUS, which this module does not depend on
  private static final long NOT_CONTIGUOUS = 0L;

  private final int partitionId;
  private final TreeMap<Long, CheckpointEntry> checkpoints = new TreeMap<>();
  private final TreeMap<Long, Long> ranges = new TreeMap<>();

  BackupMetadataModel(final int partitionId) {
    this.partitionId = partitionId;
  }

  void record(final CheckpointEntry checkpoint) {
    if (checkpoint.checkpointType().shouldCreateBackup()) {
      recordRange(checkpoint, checkpoint.isExplicitlyContiguous(), false);
    }
    checkpoints.put(checkpoint.checkpointId(), checkpoint);
  }

  /**
   * Records a backup whose confirmation recorded {@code contiguousWithBackupPosition}, as the
   * confirmed backup applier does: verified to continue the latest backup, it extends that range
   * and is recorded as explicitly contiguous; verified not to continue it, it starts a new range
   * even if its log starts right after the latest backup; unverified, its first log position
   * decides.
   */
  void recordConfirmedBackup(
      final CheckpointEntry backup, final long contiguousWithBackupPosition) {
    final var continuity =
        continuityWithLatestBackup(contiguousWithBackupPosition, backup.checkpointPosition());
    final var verifiedContiguous = continuity == Continuity.VERIFIED_CONTIGUOUS;
    recordRange(backup, verifiedContiguous, continuity == Continuity.VERIFIED_NOT_CONTIGUOUS);
    checkpoints.put(
        backup.checkpointId(),
        new CheckpointEntry(
            backup.checkpointId(),
            backup.checkpointPosition(),
            backup.checkpointTimestamp(),
            backup.checkpointType(),
            backup.firstLogPosition(),
            verifiedContiguous ? Optional.of(true) : Optional.empty()));
  }

  private void recordRange(
      final CheckpointEntry backup, final boolean verifiedContiguous, final boolean verifiedGap) {
    final var latest = latestBackup();
    final var range = latest == null ? null : rangeContaining(latest.checkpointId());
    final long firstLogPosition = backup.getFirstLogPositionOrDefault();
    if (latest != null
        && range != null
        && !verifiedGap
        && (verifiedContiguous
            || (firstLogPosition > 0 && firstLogPosition <= latest.checkpointPosition()))) {
      ranges.put(range.start(), backup.checkpointId());
    } else {
      ranges.put(backup.checkpointId(), backup.checkpointId());
    }
  }

  /**
   * Whether a backup at {@code checkpointPosition} confirmed as continuing the backup at {@code
   * contiguousWithBackupPosition} continues the latest backup, as the confirmed backup applier
   * checks.
   */
  boolean isVerifiedContinuation(
      final long contiguousWithBackupPosition, final long checkpointPosition) {
    return continuityWithLatestBackup(contiguousWithBackupPosition, checkpointPosition)
        == Continuity.VERIFIED_CONTIGUOUS;
  }

  /**
   * Continuity with the latest backup, as the confirmed backup applier derives it: a negative
   * position records none, so the first log position decides. A positive one holds for the backup
   * it was verified against and any backup confirmed in between, as the log was verified from that
   * backup up to this checkpoint; if that backup was deleted after the verification, the latest
   * backup is an older one it was never verified against, which is a verified gap, like {@link
   * #NOT_CONTIGUOUS}.
   */
  private Continuity continuityWithLatestBackup(
      final long contiguousWithBackupPosition, final long checkpointPosition) {
    final var latest = latestBackup();
    if (latest == null || contiguousWithBackupPosition < 0) {
      return Continuity.UNVERIFIED;
    }
    final var latestPosition = latest.checkpointPosition();
    return contiguousWithBackupPosition != NOT_CONTIGUOUS
            && contiguousWithBackupPosition <= latestPosition
            && latestPosition <= checkpointPosition
        ? Continuity.VERIFIED_CONTIGUOUS
        : Continuity.VERIFIED_NOT_CONTIGUOUS;
  }

  void deleteBackup(final long checkpointId) {
    checkpoints.remove(checkpointId);
    final var range = rangeContaining(checkpointId);
    if (range == null) {
      return;
    }
    final var predecessor = backupBefore(checkpointId);
    final var successor = backupAfter(checkpointId);
    final var isStart = range.start() == checkpointId;
    final var isEnd = range.end() == checkpointId;
    if (isStart && isEnd) {
      ranges.remove(range.start());
    } else if (isStart) {
      ranges.remove(range.start());
      if (successor != null) {
        ranges.put(successor, range.end());
      }
    } else if (isEnd) {
      if (predecessor != null) {
        ranges.put(range.start(), predecessor);
      } else {
        ranges.remove(range.start());
      }
    } else if (predecessor != null && successor != null) {
      ranges.put(range.start(), predecessor);
      ranges.put(successor, range.end());
    }
    if (!ranges.isEmpty()) {
      final var firstLog = checkpoints.get(ranges.firstKey()).getFirstLogPositionOrDefault();
      while (!checkpoints.isEmpty()
          && checkpoints.firstEntry().getValue().getFirstLogPositionOrDefault() < firstLog) {
        checkpoints.pollFirstEntry();
      }
    }
  }

  BackupMetadata metadata() {
    return new BackupMetadata(
        BackupMetadata.VERSION,
        partitionId,
        LAST_UPDATED,
        List.copyOf(checkpoints.values()),
        ranges.entrySet().stream()
            .map(range -> new RangeEntry(range.getKey(), range.getValue()))
            .toList());
  }

  /** The latest backup that was not deleted, which a new backup continues. */
  private @Nullable CheckpointEntry latestBackup() {
    return checkpoints.descendingMap().values().stream()
        .filter(checkpoint -> checkpoint.checkpointType().shouldCreateBackup())
        .findFirst()
        .orElse(null);
  }

  private @Nullable RangeEntry rangeContaining(final long checkpointId) {
    final var range = ranges.floorEntry(checkpointId);
    return range != null && range.getValue() >= checkpointId
        ? new RangeEntry(range.getKey(), range.getValue())
        : null;
  }

  private @Nullable Long backupBefore(final long checkpointId) {
    return checkpoints.headMap(checkpointId, false).descendingMap().values().stream()
        .filter(checkpoint -> checkpoint.checkpointType().shouldCreateBackup())
        .map(CheckpointEntry::checkpointId)
        .findFirst()
        .orElse(null);
  }

  private @Nullable Long backupAfter(final long checkpointId) {
    return checkpoints.tailMap(checkpointId, false).values().stream()
        .filter(checkpoint -> checkpoint.checkpointType().shouldCreateBackup())
        .map(CheckpointEntry::checkpointId)
        .findFirst()
        .orElse(null);
  }

  private enum Continuity {
    VERIFIED_CONTIGUOUS,
    VERIFIED_NOT_CONTIGUOUS,
    UNVERIFIED
  }
}

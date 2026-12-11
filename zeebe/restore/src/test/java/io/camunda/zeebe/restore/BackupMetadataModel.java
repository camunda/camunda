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
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * One partition's checkpoint and backup range state, mirroring {@link
 * CheckpointBackupConfirmedApplier} and {@link CheckpointBackupDeletedApplier}: a backup extends the
 * range of the latest backup if it was verified to continue it, or its log starts at most one
 * position after it, and starts a new range otherwise; a deleted backup shrinks or splits the range
 * containing it and drops the checkpoints before the first remaining range.
 */
final class BackupMetadataModel {

  private static final Instant LAST_UPDATED = Instant.parse("2025-01-01T00:00:00Z");

  private final int partitionId;
  private final TreeMap<Long, CheckpointEntry> checkpoints = new TreeMap<>();
  private final TreeMap<Long, Long> ranges = new TreeMap<>();

  BackupMetadataModel(final int partitionId) {
    this.partitionId = partitionId;
  }

  void record(final CheckpointEntry checkpoint) {
    if (checkpoint.checkpointType().shouldCreateBackup()) {
      final var latest = latestBackup();
      final var range = latest == null ? null : rangeContaining(latest.checkpointId());
      if (latest != null
          && range != null
          && (checkpoint.isExplicitlyContiguous()
              || checkpoint.getFirstLogPositionOrDefault() <= latest.checkpointPosition() + 1)) {
        ranges.put(range.start(), checkpoint.checkpointId());
      } else {
        ranges.put(checkpoint.checkpointId(), checkpoint.checkpointId());
      }
    }
    checkpoints.put(checkpoint.checkpointId(), checkpoint);
  }

  /**
   * Whether a backup confirmed as continuing the backup at {@code contiguousWithBackupPosition}
   * continues the latest backup, as the confirmed backup applier checks: a backup deleted after the
   * confirmation was verified leaves a latest backup it was never verified against.
   */
  boolean isVerifiedContinuation(final long contiguousWithBackupPosition) {
    final var latest = latestBackup();
    return latest != null
        && contiguousWithBackupPosition > 0
        && contiguousWithBackupPosition == latest.checkpointPosition();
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
}

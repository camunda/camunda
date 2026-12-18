/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;

public class CheckpointBackupConfirmedApplier {

  /**
   * Event record version at which {@link CheckpointRecord#getContiguousWithBackupPosition()} is
   * honored: to extend a continuous backup range even when {@code firstLogPosition} reflects a
   * newer standalone snapshot boundary, and to start a new range when it is {@link
   * CheckpointRecord#NOT_CONTIGUOUS} even when {@code firstLogPosition} is adjacent. Older v1
   * events keep legacy boundary-only range semantics for deterministic replay.
   */
  public static final int CONTIGUOUS_RECORD_VERSION = 2;

  private final CheckpointState checkpointState;
  private final DbCheckpointMetadataState checkpointMetadataState;
  private final DbBackupRangeState backupRangeState;
  private final boolean trackBackupMetadata;

  public CheckpointBackupConfirmedApplier(
      final CheckpointState checkpointState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final DbBackupRangeState backupRangeState,
      final boolean trackBackupMetadata) {
    this.checkpointState = checkpointState;
    this.checkpointMetadataState = checkpointMetadataState;
    this.backupRangeState = backupRangeState;
    this.trackBackupMetadata = trackBackupMetadata;
  }

  /**
   * Applies a {@code CONFIRMED_BACKUP} event to checkpoint and range state.
   *
   * @return {@code true} if backup metadata tracking is enabled and this backup started a new
   *     backup range after an existing previous backup (a range split across a gap)
   */
  public boolean apply(
      final CheckpointRecord checkpointRecord,
      final long recordTimestamp,
      final int recordVersion) {
    final var checkpointId = checkpointRecord.getCheckpointId();
    final var firstLogPosition = checkpointRecord.getFirstLogPosition();

    // Read pre-update state for contiguity check
    final var latestBackupId = checkpointState.getLatestBackupId();
    final var latestBackupPosition = checkpointState.getLatestBackupPosition();
    final var continuity =
        continuityWithLatestBackup(
            checkpointRecord, recordVersion, latestBackupId, latestBackupPosition);
    final boolean explicitContiguous = continuity == Continuity.VERIFIED_CONTIGUOUS;

    final boolean rangeSplit =
        trackBackupMetadata
            && updateRangeState(
                latestBackupId, firstLogPosition, latestBackupPosition, checkpointId, continuity);

    final var checkpointPosition = checkpointRecord.getCheckpointPosition();
    final var checkpointType = checkpointRecord.getCheckpointType();
    // The scheduler measures intervals from confirmation, even after a slow upload.
    checkpointState.setLatestBackupInfo(
        checkpointId, checkpointPosition, recordTimestamp, checkpointType, firstLogPosition);
    if (trackBackupMetadata) {
      // Restore orders and filters checkpoints by creation time.
      final var checkpointTimestamp = checkpointRecord.checkpointTimestampOr(recordTimestamp);
      if (checkpointRecord.getCheckpointTimestamp() >= 0) {
        checkpointMetadataState.boundEarlierMarkerTimes(checkpointId, checkpointTimestamp);
      }
      checkpointMetadataState.addBackupCheckpoint(
          checkpointId,
          checkpointPosition,
          checkpointTimestamp,
          checkpointType,
          firstLogPosition,
          explicitContiguous);
    }
    return rangeSplit;
  }

  /**
   * Continuity is only unverified for events that do not record it: events before {@link
   * #CONTIGUOUS_RECORD_VERSION}, and backups taken without verifying the log, which record a
   * negative position. Explicit continuity holds for the predecessor it was verified against, and
   * for any backup confirmed in between, since the log was verified to be free of gaps from the
   * predecessor up to this checkpoint. If the predecessor was deleted after verification, the
   * latest backup rolled back to an older one whose continuity with this backup was never checked:
   * the log between them may lack entries without records that {@code firstLogPosition} cannot
   * show, so this backup starts a new range rather than falling back to the legacy boundary check.
   * A verified gap after the predecessor is also a gap after any older backup, so it holds
   * regardless.
   */
  private static Continuity continuityWithLatestBackup(
      final CheckpointRecord checkpointRecord,
      final int recordVersion,
      final long latestBackupId,
      final long latestBackupPosition) {
    final long verifiedPosition = checkpointRecord.getContiguousWithBackupPosition();
    if (recordVersion < CONTIGUOUS_RECORD_VERSION
        || latestBackupId == CheckpointState.NO_CHECKPOINT
        || verifiedPosition < 0) {
      return Continuity.UNVERIFIED;
    }
    if (verifiedPosition == CheckpointRecord.NOT_CONTIGUOUS) {
      return Continuity.VERIFIED_NOT_CONTIGUOUS;
    }
    return verifiedPosition <= latestBackupPosition
            && latestBackupPosition <= checkpointRecord.getCheckpointPosition()
        ? Continuity.VERIFIED_CONTIGUOUS
        : Continuity.VERIFIED_NOT_CONTIGUOUS;
  }

  private boolean updateRangeState(
      final long latestBackupId,
      final long firstLogPosition,
      final long latestBackupPosition,
      final long checkpointId,
      final Continuity continuity) {
    final boolean contiguous =
        switch (continuity) {
          case VERIFIED_CONTIGUOUS -> true;
          case VERIFIED_NOT_CONTIGUOUS -> false;
          case UNVERIFIED -> firstLogPosition <= latestBackupPosition + 1;
        };
    // Update range state: extend existing range or start a new one
    if (latestBackupId != CheckpointState.NO_CHECKPOINT && contiguous) {
      // Contiguous with previous backup — find and extend the range that contains the latest
      // backup
      final var existingRange = backupRangeState.findRangeContaining(latestBackupId);
      if (existingRange.isPresent()) {
        backupRangeState.updateRangeEnd(existingRange.get().start(), checkpointId);
        return false;
      } else {
        // Range not found — start a new one
        backupRangeState.startNewRange(checkpointId);
        return true;
      }
    } else {
      backupRangeState.startNewRange(checkpointId);
      return latestBackupId != CheckpointState.NO_CHECKPOINT;
    }
  }

  /** Whether a confirmed backup continues the latest backup, as recorded in its event. */
  private enum Continuity {
    VERIFIED_CONTIGUOUS,
    VERIFIED_NOT_CONTIGUOUS,
    /**
     * Not recorded for the latest backup, so it is derived from {@code firstLogPosition} as for
     * legacy backups.
     */
    UNVERIFIED
  }
}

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
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;

public class CheckpointBackupConfirmedApplier {

  /**
   * Event record version at which {@link CheckpointRecord#getContiguousWithBackupPosition()} is
   * honored to extend a continuous backup range even when {@code firstLogPosition} reflects a newer
   * standalone snapshot boundary. Older v1 events keep legacy boundary-only range semantics for
   * deterministic replay.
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

  public void apply(final CheckpointRecord checkpointRecord, final long checkpointTimestamp) {
    apply(checkpointRecord, checkpointTimestamp, RecordMetadata.DEFAULT_RECORD_VERSION);
  }

  public void apply(
      final CheckpointRecord checkpointRecord,
      final long checkpointTimestamp,
      final int recordVersion) {
    final var checkpointId = checkpointRecord.getCheckpointId();
    final var firstLogPosition = checkpointRecord.getFirstLogPosition();

    // Read pre-update state for contiguity check
    final var latestBackupId = checkpointState.getLatestBackupId();
    final var latestBackupPosition = checkpointState.getLatestBackupPosition();
    final boolean explicitContiguous =
        isVerifiedContiguousWithLatestBackup(
            checkpointRecord, recordVersion, latestBackupId, latestBackupPosition);

    if (trackBackupMetadata) {
      updateRangeState(
          latestBackupId, firstLogPosition, latestBackupPosition, checkpointId, explicitContiguous);
    }

    // Update the existing checkpoint state (2-entry DEFAULT CF)
    final var checkpointPosition = checkpointRecord.getCheckpointPosition();
    final var checkpointType = checkpointRecord.getCheckpointType();
    checkpointState.setLatestBackupInfo(
        checkpointId, checkpointPosition, checkpointTimestamp, checkpointType, firstLogPosition);
    if (trackBackupMetadata) {
      checkpointMetadataState.addBackupCheckpoint(
          checkpointId,
          checkpointPosition,
          checkpointTimestamp,
          checkpointType,
          firstLogPosition,
          explicitContiguous);
    }
  }

  /**
   * Explicit continuity only holds for the predecessor it was verified against. If that backup was
   * deleted after verification, the latest backup rolled back to an older one whose continuity with
   * this backup was never checked, so the legacy boundary check applies instead.
   */
  private static boolean isVerifiedContiguousWithLatestBackup(
      final CheckpointRecord checkpointRecord,
      final int recordVersion,
      final long latestBackupId,
      final long latestBackupPosition) {
    final long verifiedPosition = checkpointRecord.getContiguousWithBackupPosition();
    return recordVersion >= CONTIGUOUS_RECORD_VERSION
        && latestBackupId != CheckpointState.NO_CHECKPOINT
        && verifiedPosition > 0
        && verifiedPosition == latestBackupPosition;
  }

  private void updateRangeState(
      final long latestBackupId,
      final long firstLogPosition,
      final long latestBackupPosition,
      final long checkpointId,
      final boolean explicitContiguous) {
    // Update range state: extend existing range or start a new one
    if (latestBackupId != CheckpointState.NO_CHECKPOINT
        && (explicitContiguous || firstLogPosition <= latestBackupPosition + 1)) {
      // Contiguous with previous backup — find and extend the range that contains the latest
      // backup
      final var existingRange = backupRangeState.findRangeContaining(latestBackupId);
      if (existingRange.isPresent()) {
        backupRangeState.updateRangeEnd(existingRange.get().start(), checkpointId);
      } else {
        // Range not found — start a new one
        backupRangeState.startNewRange(checkpointId);
      }
    } else {
      backupRangeState.startNewRange(checkpointId);
    }
  }
}

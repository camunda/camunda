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
import io.camunda.zeebe.backup.upload.UploadProgress;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies STATE_CLEARED events during both processing and replay. Clears all backup runtime state:
 * latest checkpoint info, latest backup info, all checkpoint metadata entries, backup range
 * entries, and local {@link UploadProgress}.
 */
public final class CheckpointStateClearedApplier {

  private static final Logger LOG = LoggerFactory.getLogger(CheckpointStateClearedApplier.class);

  private final CheckpointState checkpointState;
  private final DbCheckpointMetadataState checkpointMetadataState;
  private final DbBackupRangeState backupRangeState;
  private final UploadProgress uploadProgress;

  public CheckpointStateClearedApplier(
      final CheckpointState checkpointState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final DbBackupRangeState backupRangeState) {
    this(checkpointState, checkpointMetadataState, backupRangeState, UploadProgress.empty());
  }

  public CheckpointStateClearedApplier(
      final CheckpointState checkpointState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final DbBackupRangeState backupRangeState,
      final UploadProgress uploadProgress) {
    this.checkpointState = checkpointState;
    this.checkpointMetadataState = checkpointMetadataState;
    this.backupRangeState = backupRangeState;
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
  }

  /**
   * Clears all backup runtime state for the {@code CLEAR_STATE} command at {@code clearPosition}
   * and records it as a monotonic watermark in both RocksDB and {@link UploadProgress}. Replaying
   * an older clear never wipes upload progress recorded after a newer clear.
   */
  public void apply(final long clearPosition) {
    clearDbState();
    checkpointState.updateLastClearedPosition(clearPosition);
    uploadProgress.clearAt(clearPosition);
    LOG.info("Backup runtime state has been cleared at position {}", clearPosition);
  }

  private void clearDbState() {
    LOG.info(
        "Clearing all backup runtime state. "
            + "Current state: latestCheckpointId={}, latestCheckpointPosition={}, "
            + "latestBackupId={}, latestBackupPosition={}",
        checkpointState.getLatestCheckpointId(),
        checkpointState.getLatestCheckpointPosition(),
        checkpointState.getLatestBackupId(),
        checkpointState.getLatestBackupPosition());

    // Clear latest checkpoint and backup info from the DEFAULT column family
    checkpointState.clearLatestCheckpointInfo();
    checkpointState.clearLatestBackupInfo();

    // Clear all checkpoint metadata entries from the CHECKPOINTS column family
    checkpointMetadataState.clearAll();

    // Clear all backup range entries from the BACKUP_RANGES column family
    backupRangeState.clearAll();
  }
}

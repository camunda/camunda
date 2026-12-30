/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.logstreams.state;

import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.exporter.stream.ExportersState;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.db.ZeebeDb;
import java.util.Objects;
import java.util.function.Predicate;

public final class DbPositionSupplier implements StatePositionSupplier {

  private final boolean continuousBackup;
  private final UploadProgress uploadProgress;
  private final Predicate<UploadedPosition> isOfActiveHistory;
  private final ExportersState exporterState;
  private final DbCheckpointState checkpointState;

  /** Trusts upload progress of any history, e.g. where no history switch can happen. */
  public DbPositionSupplier(
      final ZeebeDb zeebeDb, final BackupCfg backupCfg, final UploadProgress uploadProgress) {
    this(zeebeDb, backupCfg, uploadProgress, progress -> true);
  }

  /**
   * Only trusts upload progress of the {@code activeHistory}. Progress of another history does not
   * cover the active history's log, e.g. on a follower that did not yet receive the leader's
   * progress after a history switch, so compaction falls back to the latest backup position. While
   * the active history is unknown, no progress is trusted.
   */
  public DbPositionSupplier(
      final ZeebeDb zeebeDb,
      final BackupCfg backupCfg,
      final UploadProgress uploadProgress,
      final HistorySupplier activeHistory) {
    this(
        zeebeDb,
        backupCfg,
        uploadProgress,
        progress ->
            activeHistory
                .current()
                .filter(history -> history.historyId().toString().equals(progress.historyId()))
                .isPresent());
  }

  private DbPositionSupplier(
      final ZeebeDb zeebeDb,
      final BackupCfg backupCfg,
      final UploadProgress uploadProgress,
      final Predicate<UploadedPosition> isOfActiveHistory) {
    continuousBackup = backupCfg.isContinuous();
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
    this.isOfActiveHistory = isOfActiveHistory;
    final var context = zeebeDb.createContext();
    exporterState = new ExportersState(zeebeDb, context);
    checkpointState = new DbCheckpointState(zeebeDb, context);
  }

  @Override
  public long getLowestExportedPosition() {
    if (exporterState.hasExporters()) {
      return exporterState.getLowestPosition();
    } else {
      return Long.MAX_VALUE;
    }
  }

  @Override
  public long getHighestExportedPosition() {
    return exporterState.getHighestPosition();
  }

  @Override
  public long getHighestBackupPosition() {
    if (continuousBackup) {
      // Local progress recorded before the last backup state clear (e.g. after installing a
      // snapshot past STATE_CLEARED) is stale until the clear reaches it.
      final long lastClearedPosition = checkpointState.getLastClearedPosition();
      if (uploadProgress.clearedAtPosition() >= lastClearedPosition) {
        final var uploaded = uploadProgress.verified().filter(isOfActiveHistory);
        if (uploaded.isPresent() && uploaded.get().position().isPresent()) {
          return uploaded.get().position().getAsLong();
        }
      }
      // Until verification, cap compaction at the last confirmed checkpoint (-1 if none), not
      // at a potentially newer inherited cursor. Processing and exporters can limit it further.
      // The checkpoint may belong to the previous store: it proves neither durability nor
      // continuity in the active store, which must establish its own upload start.
      return checkpointState.getLatestBackupPosition();
    } else {
      // When continuous backups are disabled, act as if everything is backed up. Ensures
      // that backups do not control compaction.
      return Long.MAX_VALUE;
    }
  }
}

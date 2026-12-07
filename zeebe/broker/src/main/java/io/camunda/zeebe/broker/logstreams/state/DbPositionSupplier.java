/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.logstreams.state;

import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.broker.exporter.stream.ExportersState;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.db.ZeebeDb;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

public final class DbPositionSupplier implements StatePositionSupplier {

  private final boolean continuousBackup;
  private final boolean logUploadEnabled;
  private final UploadProgress uploadProgress;
  private final ExportersState exporterState;
  private final DbCheckpointState checkpointState;

  public DbPositionSupplier(final ZeebeDb zeebeDb, final boolean continuousBackup) {
    this(zeebeDb, continuousBackup, false, UploadProgress.empty());
  }

  public DbPositionSupplier(
      final ZeebeDb zeebeDb,
      final boolean continuousBackup,
      final boolean logUploadEnabled,
      final @Nullable UploadProgress uploadProgress) {
    this.continuousBackup = continuousBackup;
    this.logUploadEnabled = logUploadEnabled;
    this.uploadProgress = uploadProgress != null ? uploadProgress : UploadProgress.empty();
    final var context = zeebeDb.createContext();
    exporterState = new ExportersState(zeebeDb, context);
    checkpointState = new DbCheckpointState(zeebeDb, context);
  }

  /**
   * Shared factory used by both {@code ZeebePartitionFactory} and {@code
   * SnapshotDirectorPartitionTransitionStep} so compaction capping stays consistent across every
   * snapshot-position reader.
   */
  public static DbPositionSupplier create(
      final ZeebeDb zeebeDb,
      final BackupCfg backupCfg,
      final @Nullable UploadProgress uploadProgress) {
    Objects.requireNonNull(backupCfg, "backupCfg");
    return new DbPositionSupplier(
        zeebeDb,
        backupCfg.isContinuous(),
        backupCfg.getLogUploadInterval() != null,
        uploadProgress);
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
    if (logUploadEnabled) {
      final var uploaded = uploadProgress.current();
      if (uploaded.isPresent() && uploaded.get().position().isPresent()) {
        return uploaded.get().position().getAsLong();
      }
      // Fall back to latestBackupPosition while UploadProgress is absent (startup before clusterId,
      // new follower before first broadcast, or rolling restart while leader lacks log upload).
      return checkpointState.getLatestBackupPosition();
    }
    if (continuousBackup) {
      return checkpointState.getLatestBackupPosition();
    } else {
      // When continuous backups are disabled, act as if everything is backed up. Ensures
      // that backups do not control compaction.
      return Long.MAX_VALUE;
    }
  }
}

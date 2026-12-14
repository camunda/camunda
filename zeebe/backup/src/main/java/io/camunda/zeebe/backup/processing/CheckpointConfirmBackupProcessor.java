/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.metrics.CheckpointMetrics;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.stream.api.ProcessingResult;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CheckpointConfirmBackupProcessor {

  private static final Logger LOG = LoggerFactory.getLogger(CheckpointConfirmBackupProcessor.class);
  private final CheckpointState checkpointState;
  private final DbCheckpointMetadataState checkpointMetadataState;
  private final DbBackupRangeState backupRangeState;
  private final CheckpointBackupConfirmedApplier backupConfirmedApplier;
  private final BackupManager backupManager;
  private final CheckpointMetrics metrics;

  public CheckpointConfirmBackupProcessor(
      final CheckpointState checkpointState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final DbBackupRangeState backupRangeState,
      final BackupManager backupManager,
      final CheckpointMetrics metrics,
      final CheckpointBackupConfirmedApplier backupConfirmedApplier) {
    this.checkpointState = checkpointState;
    this.checkpointMetadataState = checkpointMetadataState;
    this.backupRangeState = backupRangeState;
    this.backupManager = backupManager;
    this.metrics = metrics;
    this.backupConfirmedApplier = backupConfirmedApplier;
  }

  public ProcessingResult process(
      final TypedRecord<CheckpointRecord> record, final ProcessingResultBuilder resultBuilder) {
    final var checkpointRecord = record.getValue();
    final var checkpointId = checkpointRecord.getCheckpointId();
    final var latestBackupId = checkpointState.getLatestBackupId();
    if (latestBackupId < checkpointId) {
      LOG.debug("Confirming backup for checkpoint {}", checkpointId);
      final int recordVersion = confirmedBackupRecordVersion(checkpointRecord);
      final boolean rangeSplit =
          backupConfirmedApplier.apply(checkpointRecord, record.getTimestamp(), recordVersion);
      if (rangeSplit) {
        LOG.warn(
            "Backup {} started a new backup range after previous backup {} (checkpointPosition={}, firstLogPosition={}, contiguousWithBackupPosition={}); point-in-time restore cannot cross this gap",
            checkpointId,
            latestBackupId,
            checkpointRecord.getCheckpointPosition(),
            checkpointRecord.getFirstLogPosition(),
            checkpointRecord.getContiguousWithBackupPosition());
        metrics.backupRangeSplit();
      }
      resultBuilder.appendRecord(
          record.getKey(),
          checkpointRecord,
          new RecordMetadata()
              .recordType(RecordType.EVENT)
              .valueType(ValueType.CHECKPOINT)
              .intent(CheckpointIntent.CONFIRMED_BACKUP)
              .recordVersion(recordVersion));

      final var checkpoints = checkpointMetadataState.getAllCheckpoints();
      final var ranges = backupRangeState.getAllRanges();
      resultBuilder.appendPostCommitTask(() -> backupManager.syncMetadata(checkpoints, ranges));
    } else {
      LOG.debug(
          "Ignoring backup for checkpoint {} as it is older than the latest backup {}",
          checkpointId,
          latestBackupId);
      resultBuilder.appendRecord(
          record.getKey(),
          checkpointRecord,
          new RecordMetadata()
              .recordType(RecordType.COMMAND_REJECTION)
              .valueType(ValueType.CHECKPOINT)
              .intent(record.getIntent()));
    }

    return resultBuilder.build();
  }

  /**
   * Returns the record version of the {@code CONFIRMED_BACKUP} event for {@code command}. Replicas
   * that predate {@link CheckpointRecord#getContiguousWithBackupPosition()} ignore the record
   * version and replay every confirmation with the legacy {@code firstLogPosition} boundary check.
   * Only a confirmation whose continuity was verified, either way, is therefore written as {@link
   * CheckpointBackupConfirmedApplier#CONTIGUOUS_RECORD_VERSION}; only streaming backups verify it,
   * and they must only be taken once every replica of the partition supports them. Every other
   * confirmation is written as version 1 and replays the same on every replica.
   */
  static int confirmedBackupRecordVersion(final CheckpointRecord command) {
    return command.getContiguousWithBackupPosition() >= CheckpointRecord.NOT_CONTIGUOUS
        ? CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION
        : RecordMetadata.DEFAULT_RECORD_VERSION;
  }
}

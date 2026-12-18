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
import io.camunda.zeebe.backup.upload.BackupFormatGate;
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
  private final BackupMetadataMirror metadataMirror;
  private final CheckpointBackupConfirmedApplier backupConfirmedApplier;
  private final BackupManager backupManager;
  private final CheckpointMetrics metrics;
  private final BackupFormatGate formatGate;

  CheckpointConfirmBackupProcessor(
      final CheckpointState checkpointState,
      final BackupMetadataMirror metadataMirror,
      final BackupManager backupManager,
      final CheckpointMetrics metrics,
      final CheckpointBackupConfirmedApplier backupConfirmedApplier,
      final BackupFormatGate formatGate) {
    this.formatGate = formatGate;
    this.checkpointState = checkpointState;
    this.metadataMirror = metadataMirror;
    this.backupManager = backupManager;
    this.metrics = metrics;
    this.backupConfirmedApplier = backupConfirmedApplier;
  }

  public ProcessingResult process(
      final TypedRecord<CheckpointRecord> record, final ProcessingResultBuilder resultBuilder) {
    final var command = record.getValue();
    final var checkpointId = command.getCheckpointId();
    final var latestBackupId = checkpointState.getLatestBackupId();
    if (latestBackupId < checkpointId) {
      LOG.debug("Confirming backup for checkpoint {}", checkpointId);
      final int recordVersion = confirmedBackupRecordVersion(command);
      final var checkpointRecord = confirmationEvent(command, latestBackupId, recordVersion);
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

      final var metadata = metadataMirror.reload();
      resultBuilder.appendPostCommitTask(() -> backupManager.syncMetadata(metadata));
    } else {
      LOG.debug(
          "Ignoring backup for checkpoint {} as it is older than the latest backup {}",
          checkpointId,
          latestBackupId);
      resultBuilder.appendRecord(
          record.getKey(),
          command,
          new RecordMetadata()
              .recordType(RecordType.COMMAND_REJECTION)
              .valueType(ValueType.CHECKPOINT)
              .intent(record.getIntent()));
    }

    return resultBuilder.build();
  }

  /**
   * Record the split explicitly: earlier v2 replicas still join adjacent positions on replay, but
   * adjacency can hide compacted Raft entries without records. A reused legacy manifest may not
   * even supply a first position.
   */
  private CheckpointRecord confirmationEvent(
      final CheckpointRecord command, final long latestBackupId, final int recordVersion) {
    if (recordVersion < CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION
        || command.getContiguousWithBackupPosition() >= CheckpointRecord.NOT_CONTIGUOUS
        || latestBackupId == CheckpointState.NO_CHECKPOINT) {
      return command;
    }
    final long firstLogPosition = command.getFirstLogPosition();
    if (firstLogPosition > 0 && firstLogPosition <= checkpointState.getLatestBackupPosition()) {
      return command;
    }
    final var copy = new CheckpointRecord();
    copy.copyFrom(command);
    return copy.setContiguousWithBackupPosition(CheckpointRecord.NOT_CONTIGUOUS);
  }

  /**
   * Streaming backups already passed the version gate when verifying continuity. For unverified
   * backups, keep writing v1 until every replica understands v2: older replicas ignore the record
   * version and always join adjacent positions.
   */
  private int confirmedBackupRecordVersion(final CheckpointRecord command) {
    return command.getContiguousWithBackupPosition() >= CheckpointRecord.NOT_CONTIGUOUS
            || formatGate.allReplicasSupport811Records()
        ? CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION
        : RecordMetadata.DEFAULT_RECORD_VERSION;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static io.camunda.zeebe.backup.processing.CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION;

import io.camunda.zeebe.backup.api.CheckpointListener;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Entry;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.util.Set;
import java.util.UUID;

/**
 * Applies catalog decisions in the checkpoint transaction, in command order. Positions and
 * timestamps belong to the source commands, not their later events. No wire dispatch yet: legacy
 * CREATED does not establish eligibility, even for a backup.
 */
final class CheckpointCatalogApplier {
  private final DbBackupCatalog catalog;
  private final DbCheckpointState checkpoints;
  private final CheckpointCreatedEventApplier created;
  private final CheckpointBackupConfirmedApplier confirmed;
  private final CheckpointBackupDeletedApplier deleted;

  CheckpointCatalogApplier(
      final ZeebeDb<ZbColumnFamilies> db,
      final TransactionContext context,
      final Set<CheckpointListener> listeners) {
    catalog = new DbBackupCatalog(db, context);
    checkpoints = new DbCheckpointState(db, context);
    final var metadata = new DbCheckpointMetadataState(db, context);
    final var ranges = new DbBackupRangeState(db, context);
    created = new CheckpointCreatedEventApplier(checkpoints, metadata, listeners, true);
    confirmed = new CheckpointBackupConfirmedApplier(checkpoints, metadata, ranges, true);
    deleted = new CheckpointBackupDeletedApplier(metadata, ranges, checkpoints);
  }

  void apply(final Decision decision) {
    switch (decision) {
      case Created event -> create(event);
      case Cancelled event -> catalog.cancel(event.id, event.checkpointPosition);
      case Confirmed event -> {
        final var checkpoint = catalog.confirm(event.entry, event.contiguousWithBackupPosition);
        confirmed.apply(checkpoint, event.timestamp, CONTIGUOUS_RECORD_VERSION);
      }
      case Deleted event -> {
        catalog.delete(event.position, event.id);
        deleted.apply(new CheckpointRecord().setCheckpointId(event.id));
      }
    }
  }

  private void create(final Created event) {
    final long latestId = Math.max(0, checkpoints.getLatestCheckpointId());
    final long latestPosition = Math.max(0, checkpoints.getLatestCheckpointPosition());
    if (event.id <= latestId || event.position <= latestPosition) {
      throw new IllegalArgumentException(
          "Checkpoint %d at %d must follow checkpoint %d at %d"
              .formatted(event.id, event.position, latestId, latestPosition));
    }
    final var checkpoint =
        new CheckpointRecord()
            .setCheckpointId(event.id)
            .setCheckpointPosition(event.position)
            .setCheckpointType(event.type)
            .setCheckpointTimestamp(event.timestamp)
            .setNumberOfPartitions(event.partitions);
    if (event.type.shouldCreateBackup() && event.partitions > 0) {
      catalog.open(event.logId, event.history, checkpoint, checkpoints.getLatestBackupPosition());
    }
    created.apply(checkpoint, event.timestamp);
  }

  sealed interface Decision {}

  /** Only a successful backup CREATE opens an attempt. Markers and scaling failures do not. */
  record Created(
      long id,
      long position,
      long timestamp,
      CheckpointType type,
      int partitions,
      LogId logId,
      UUID history)
      implements Decision {}

  record Cancelled(long id, long checkpointPosition) implements Decision {}

  record Confirmed(Entry entry, long timestamp, long contiguousWithBackupPosition)
      implements Decision {
    static Confirmed from(
        final long position, final long timestamp, final PreparedBackup proposal) {
      return new Confirmed(
          Entry.from(position, proposal), timestamp, proposal.contiguousWithBackupPosition());
    }
  }

  record Deleted(long position, long id) implements Decision {}
}

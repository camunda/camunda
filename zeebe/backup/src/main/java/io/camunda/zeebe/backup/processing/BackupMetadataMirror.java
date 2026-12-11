/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import java.util.List;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The partition's checkpoints and backup ranges as of the record the stream processor processed
 * last, kept as an immutable {@link BackupMetadataSnapshot} whose revision increases with every
 * change. Handing the snapshot to a post-commit task publishes exactly the committed state of that
 * record, without the backup actor reading the live state.
 *
 * <p>A created marker is appended to the previous snapshot with one point lookup, sharing its
 * checkpoints and ranges, so frequent markers neither scan nor copy the retained checkpoints; they
 * are only put together when the snapshot is written. Rarer changes, which may rewrite ranges, read
 * the whole state again. Confined to the stream processor.
 *
 * <p>The previous snapshot reflects the last processed record, which is only committed if its
 * transaction is. The stream processor offers no hook on rollback, but it hands every failed
 * checkpoint command to the checkpoint processor's {@code onProcessingError} after rolling back,
 * and checkpoint commands are processed alone, never batched with commands that could fail in their
 * place. The processor then {@link #invalidate() invalidates} the mirror, so the next change reads
 * the state again instead of building on a snapshot that was rolled back.
 */
final class BackupMetadataMirror {

  private final DbCheckpointMetadataState checkpointMetadataState;
  private final DbBackupRangeState backupRangeState;
  private final LongSupplier nextRevision;
  private @Nullable BackupMetadataSnapshot current;

  /**
   * @param nextRevision returns a higher revision on every call, also across mirrors replacing this
   *     one, so the backup manager never takes a newer state for an older one
   */
  BackupMetadataMirror(
      final DbCheckpointMetadataState checkpointMetadataState,
      final DbBackupRangeState backupRangeState,
      final LongSupplier nextRevision) {
    this.checkpointMetadataState = checkpointMetadataState;
    this.backupRangeState = backupRangeState;
    this.nextRevision = nextRevision;
  }

  /** Reads the whole state again, after a change that may have rewritten any of it. */
  BackupMetadataSnapshot reload() {
    return publish(
        checkpointMetadataState.getAllCheckpoints(), List.copyOf(backupRangeState.getAllRanges()));
  }

  /** Appends the newly added checkpoint {@code checkpointId}, which has the highest ID. */
  BackupMetadataSnapshot addCheckpoint(final long checkpointId) {
    final var previous = current;
    if (previous == null) {
      return reload();
    }
    final var added =
        checkpointMetadataState
            .findCheckpoint(checkpointId)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Expected checkpoint %d to be added, but it is not in the state"
                            .formatted(checkpointId)));
    return publish(previous.withCheckpoint(nextRevision.getAsLong(), added));
  }

  /**
   * Forgets the previous snapshot, which may hold changes of a rolled back transaction, so the next
   * change reads the whole state again.
   */
  void invalidate() {
    current = null;
  }

  private BackupMetadataSnapshot publish(
      final List<Checkpoint> checkpoints, final List<BackupRange> ranges) {
    return publish(new BackupMetadataSnapshot(nextRevision.getAsLong(), checkpoints, ranges));
  }

  private BackupMetadataSnapshot publish(final BackupMetadataSnapshot snapshot) {
    current = snapshot;
    return snapshot;
  }
}

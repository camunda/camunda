/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.util.Either;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A log stream writer that keeps the backup confirmations a backup service writes, by checkpoint
 * id, so a test can check what a backup was confirmed with instead of predicting it.
 */
public final class BackupConfirmationRecorder implements LogStreamWriter {

  private final Map<Long, BackupConfirmation> confirmations = new ConcurrentHashMap<>();
  private long position;

  @Override
  public synchronized Either<WriteFailure, Long> tryWrite(
      final WriteContext context,
      final List<LogAppendEntry> appendEntries,
      final long sourcePosition) {
    for (final var entry : appendEntries) {
      if (entry.recordMetadata().getIntent() == CheckpointIntent.CONFIRM_BACKUP) {
        final var record = (CheckpointRecord) entry.recordValue();
        confirmations.put(
            record.getCheckpointId(),
            new BackupConfirmation(
                record.getCheckpointId(),
                record.getFirstLogPosition(),
                record.getContiguousWithBackupPosition()));
      }
    }
    position += appendEntries.size();
    return Either.right(position);
  }

  public Optional<BackupConfirmation> confirmation(final long checkpointId) {
    return Optional.ofNullable(confirmations.get(checkpointId));
  }

  /**
   * A confirmed backup.
   *
   * @param contiguousWithBackupPosition the checkpoint position of the backup this one was verified
   *     to continue, or a non-positive value if it was not verified to continue any
   */
  public record BackupConfirmation(
      long checkpointId, long firstLogPosition, long contiguousWithBackupPosition) {}
}

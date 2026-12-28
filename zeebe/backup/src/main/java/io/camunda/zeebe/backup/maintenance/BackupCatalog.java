/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.segment.LogId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Ordered partition decisions for one uninterrupted streaming root. The partition must supply the
 * current attempt and process decisions in log order, including on replay. Never resume from the
 * bucket: a published projection can lag the partition by arbitrarily many decisions.
 *
 * <p>A sweep protects the live entries it sees. Every later confirmation needs only snapshots and
 * segment ends at or above the last confirmation's bounds, even after deleting the last live entry.
 * This relies on immutable snapshot identities and on no other writer granting restore rights.
 */
final class BackupCatalog {
  private final LogId logId;
  private final UUID history;
  private final Map<Long, Entry> live = new LinkedHashMap<>();
  private long revision;
  private @Nullable Entry lastConfirmed;

  BackupCatalog(final LogId logId, final UUID history) {
    this.logId = logId;
    this.history = history;
  }

  void confirm(final long position, final PreparedBackup proposal) {
    final var backup = proposal.backup();
    final var entry =
        new Entry(
            position,
            BackupIdentifierImpl.from(backup.id()),
            BackupDescriptorImpl.from(backup.descriptor()),
            proposal.snapshotIndex(),
            proposal
                .requiredSegmentEnd()
                .orElseThrow(
                    () -> new IllegalArgumentException("Missing standalone replay proof")));
    entry.validate(logId, history, lastConfirmed);
    if (position <= revision
        || proposal.firstLogPosition() != entry.descriptor.firstLogPosition().orElseThrow()) {
      throw new IllegalArgumentException("Invalid confirmation at " + position);
    }
    live.put(entry.id.checkpointId(), entry);
    lastConfirmed = entry;
    revision = position;
  }

  void delete(final long position, final long checkpointId) {
    if (position <= revision || !live.containsKey(checkpointId)) {
      throw new IllegalArgumentException("Invalid deletion at " + position);
    }
    live.remove(checkpointId);
    revision = position;
  }

  /**
   * Capture at the decision position; only publish after commit. No projection before first backup.
   */
  Projection projection() {
    if (lastConfirmed == null) {
      throw new IllegalStateException("No confirmed backup");
    }
    return new Projection(logId, history, revision, lastConfirmed, List.copyOf(live.values()));
  }

  record Projection(
      LogId logId, UUID history, long revision, Entry lastConfirmed, List<Entry> live) {
    Projection {
      live = List.copyOf(live);
      Entry previous = null;
      for (final var entry : live) {
        entry.validate(logId, history, previous);
        previous = entry;
      }
      if (!lastConfirmed.equals(previous)) {
        lastConfirmed.validate(logId, history, previous);
        if (revision == lastConfirmed.position) {
          throw new IllegalArgumentException("Latest confirmation missing from live backups");
        }
      }
      if (revision < lastConfirmed.position) {
        throw new IllegalArgumentException("Confirmation newer than projection");
      }
    }
  }

  record Entry(
      long position,
      BackupIdentifierImpl id,
      BackupDescriptorImpl descriptor,
      long snapshotIndex,
      long requiredSegmentEnd) {
    private void validate(final LogId logId, final UUID history, final @Nullable Entry previous) {
      final long checkpoint = descriptor.checkpointPosition();
      final long first = descriptor.firstLogPosition().orElse(0);
      if (id.checkpointId() <= 0
          || id.partitionId() != logId.partitionId()
          || !descriptor.clusterId().equals(Optional.of(logId.clusterId()))
          || !descriptor.tenantId().equals(Optional.of(logId.tenantId()))
          || !descriptor.historyId().equals(Optional.of(history))
          || descriptor.checkpointType() == null
          || !descriptor.checkpointType().shouldCreateBackup()
          || descriptor.numberOfPartitions() <= 0
          || descriptor.brokerVersion() == null
          || descriptor.brokerVersion().isBlank()
          || descriptor.checkpointTimestamp() == null
          || checkpoint >= position
          || first < 1
          || first > checkpoint
          || snapshotIndex < 0
          || snapshotIndex == Long.MAX_VALUE
          || requiredSegmentEnd < 1
          || requiredSegmentEnd > snapshotIndex + 1) {
        throw new IllegalArgumentException("Invalid streaming backup " + id);
      }
      final var snapshot = descriptor.snapshotId().map(SnapshotInventory::parseId);
      if (snapshot.isPresent() != descriptor.snapshotId().isPresent()
          || snapshot.map(s -> s.getIndex()).orElse(0L) != snapshotIndex
          || (snapshot.map(s -> s.getExportedPosition()).orElse(0L) == 0
              && (first != 1 || requiredSegmentEnd != 1))) {
        throw new IllegalArgumentException("Invalid snapshot dependency for " + id);
      }
      if (previous != null
          && (position <= previous.position
              || id.checkpointId() <= previous.id.checkpointId()
              || checkpoint <= previous.descriptor.checkpointPosition()
              || snapshotIndex < previous.snapshotIndex
              || requiredSegmentEnd < previous.requiredSegmentEnd)) {
        throw new IllegalArgumentException("Regressing backup confirmation " + id);
      }
    }
  }
}

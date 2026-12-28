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
import java.util.List;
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
public record BackupCatalog(
    LogId logId, UUID history, long revision, @Nullable Entry lastConfirmed) {

  public BackupCatalog(final LogId logId, final UUID history) {
    this(logId, history, 0, null);
  }

  public BackupCatalog confirm(final Entry entry) {
    entry.validate(logId, history, lastConfirmed);
    requireNewPosition(entry.position, entry.id.checkpointId());
    return new BackupCatalog(logId, history, entry.position, entry);
  }

  public BackupCatalog delete(final long position, final long checkpointId, final boolean live) {
    requireNewPosition(position, checkpointId);
    if (!live) {
      throw new IllegalArgumentException("Backup " + checkpointId + " is not live at " + position);
    }
    return new BackupCatalog(logId, history, position, lastConfirmed);
  }

  private void requireNewPosition(final long position, final long checkpointId) {
    if (position <= revision) {
      throw new IllegalArgumentException(
          "Backup %d: decision position %d must exceed revision %d"
              .formatted(checkpointId, position, revision));
    }
  }

  private static IllegalArgumentException invalid(
      final BackupIdentifierImpl id, final String reason) {
    return new IllegalArgumentException(
        "Backup " + id.checkpointId() + " (partition " + id.partitionId() + "): " + reason);
  }

  /**
   * Capture at the decision position; only publish after commit. No projection before first backup.
   */
  public Projection projection(final List<Entry> live) {
    if (lastConfirmed == null) {
      throw new IllegalStateException("No confirmed backup");
    }
    return new Projection(logId, history, revision, lastConfirmed, live);
  }

  public record Projection(
      LogId logId, UUID history, long revision, Entry lastConfirmed, List<Entry> live) {
    public Projection {
      live = List.copyOf(live);
      Entry previous = null;
      for (final var entry : live) {
        entry.validate(logId, history, previous);
        previous = entry;
      }
      if (!lastConfirmed.equals(previous)) {
        lastConfirmed.validate(logId, history, previous);
        lastConfirmed.require(
            revision != lastConfirmed.position,
            "Latest confirmation at %d missing from live backups",
            revision);
      }
      lastConfirmed.require(
          revision >= lastConfirmed.position,
          "Confirmation at %d newer than projection revision %d",
          lastConfirmed.position,
          revision);
    }
  }

  public record Entry(
      long position,
      BackupIdentifierImpl id,
      BackupDescriptorImpl descriptor,
      long snapshotIndex,
      long requiredSegmentEnd) {
    public static Entry from(final long position, final PreparedBackup proposal) {
      final var backup = proposal.backup();
      final var id = BackupIdentifierImpl.from(backup.id());
      final var entry =
          new Entry(
              position,
              id,
              BackupDescriptorImpl.from(backup.descriptor()),
              proposal.snapshotIndex(),
              proposal
                  .requiredSegmentEnd()
                  .orElseThrow(() -> invalid(id, "Missing standalone replay proof")));

      final long first =
          entry
              .descriptor
              .firstLogPosition()
              .orElseThrow(() -> invalid(id, "Missing firstLogPosition"));
      entry.require(
          proposal.firstLogPosition() == first,
          "proposal firstLogPosition %d does not match descriptor value %d",
          proposal.firstLogPosition(),
          first);
      return entry;
    }

    private void validate(final LogId logId, final UUID history, final @Nullable Entry previous) {
      validateDescriptor();
      validateCatalog(logId, history);
      validateReplay();
      if (previous != null) {
        validateAfter(previous);
      }
    }

    private void validateDescriptor() {
      require(id.checkpointId() > 0, "checkpointId must be positive, got %d", id.checkpointId());
      final var type = descriptor.checkpointType();
      require(
          type != null && type.shouldCreateBackup(),
          "checkpointType must create a backup, got %s",
          type);
      require(
          descriptor.numberOfPartitions() > 0,
          "numberOfPartitions must be positive, got %d",
          descriptor.numberOfPartitions());
      final var version = descriptor.brokerVersion();
      require(version != null && !version.isBlank(), "Missing or blank brokerVersion");
      require(descriptor.checkpointTimestamp() != null, "Missing checkpointTimestamp");
      final long checkpoint = descriptor.checkpointPosition();
      require(
          checkpoint < position,
          "checkpointPosition %d must precede confirmation position %d",
          checkpoint,
          position);
    }

    private void validateCatalog(final LogId logId, final UUID history) {
      require(
          id.partitionId() == logId.partitionId(),
          "partitionId %d does not match catalog partition %d",
          id.partitionId(),
          logId.partitionId());
      require(
          descriptor.clusterId().equals(Optional.of(logId.clusterId())),
          "clusterId does not match catalog");
      require(
          descriptor.tenantId().equals(Optional.of(logId.tenantId())),
          "tenantId does not match catalog");
      require(
          descriptor.historyId().equals(Optional.of(history)), "historyId does not match catalog");
    }

    private void validateReplay() {
      final long first =
          descriptor.firstLogPosition().orElseThrow(() -> invalid(id, "Missing firstLogPosition"));
      requireInRange("firstLogPosition", first, 1, descriptor.checkpointPosition());
      requireInRange("snapshotIndex", snapshotIndex, 0, Long.MAX_VALUE - 1);
      requireInRange("requiredSegmentEnd", requiredSegmentEnd, 1, snapshotIndex + 1);

      final var snapshot = descriptor.snapshotId().map(SnapshotInventory::parseCatalogId);
      require(snapshot.isPresent() == descriptor.snapshotId().isPresent(), "Malformed snapshotId");
      final long index = snapshot.map(s -> s.getIndex()).orElse(0L);
      require(
          snapshotIndex == index,
          "snapshotIndex %d does not match snapshot ID index %d",
          snapshotIndex,
          index);
      if (snapshot.map(s -> s.getExportedPosition()).orElse(0L) == 0) {
        require(
            first == 1, "firstLogPosition must be 1 without an exported position, got %d", first);
        require(
            requiredSegmentEnd == 1,
            "requiredSegmentEnd must be 1 without an exported position, got %d",
            requiredSegmentEnd);
      }
    }

    private void validateAfter(final Entry previous) {
      requireIncrease("confirmation position", position, previous.position);
      requireIncrease("checkpointId", id.checkpointId(), previous.id.checkpointId());
      requireIncrease(
          "checkpointPosition",
          descriptor.checkpointPosition(),
          previous.descriptor.checkpointPosition());
      requireNoDecrease("snapshotIndex", snapshotIndex, previous.snapshotIndex);
      requireNoDecrease("requiredSegmentEnd", requiredSegmentEnd, previous.requiredSegmentEnd);
    }

    private void requireIncrease(final String field, final long value, final long previous) {
      require(value > previous, "Regressing %s: %d <= %d", field, value, previous);
    }

    private void requireNoDecrease(final String field, final long value, final long previous) {
      require(value >= previous, "Regressing %s: %d < %d", field, value, previous);
    }

    private void requireInRange(
        final String field, final long value, final long min, final long max) {
      require(value >= min && value <= max, "%s %d outside [%d, %d]", field, value, min, max);
    }

    private void require(final boolean condition, final String message, final Object... args) {
      if (!condition) {
        throw invalid(id, message.formatted(args));
      }
    }
  }
}

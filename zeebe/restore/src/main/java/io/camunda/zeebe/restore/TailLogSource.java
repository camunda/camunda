/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.restore.RestoreFailure.InvalidState;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;

/**
 * The uploaded log a partition's restore streams from past its last backup's checkpoint, up to a
 * marker taken after that backup. For a streaming backup, it is the log the backup names. For a
 * backup in the legacy layout, it is the log the partition uploads continuously once enabled, which
 * starts at the last backup's checkpoint.
 *
 * <p>Both the restore validation, which reads how far this log reaches, and the restore, which
 * streams it, resolve it here, so they always read the same log.
 *
 * @param logId the cluster, tenant and partition the log was uploaded under
 * @param historyId the history of the log
 */
@NullMarked
public record TailLogSource(LogId logId, UUID historyId) {

  /**
   * Resolves the log uploaded past the given backup, the last of a partition's range, under the
   * cluster and tenant named by the partition's backup metadata or the backup.
   *
   * @return empty if neither names a cluster and tenant
   * @throws InvalidState if the backup metadata and the backup name different clusters or tenants
   */
  public static Optional<TailLogSource> resolve(
      final int partitionId,
      final long backupId,
      final BackupMetadata metadata,
      final BackupDescriptor descriptor) {
    final var clusterId =
        agreedIdentity(
            "cluster", metadata.clusterId(), descriptor.clusterId(), partitionId, backupId);
    final var tenantId =
        agreedIdentity("tenant", metadata.tenantId(), descriptor.tenantId(), partitionId, backupId);
    if (clusterId.isEmpty() || tenantId.isEmpty()) {
      return Optional.empty();
    }
    // A backup in the legacy layout names no history: the log uploaded after it is in the one
    // history every broker derives from the cluster and tenant
    final var historyId =
        descriptor
            .historyId()
            .orElseGet(
                () -> DeterministicHistorySupplier.historyId(clusterId.get(), tenantId.get()));
    return Optional.of(
        new TailLogSource(new LogId(clusterId.get(), tenantId.get(), partitionId), historyId));
  }

  private static Optional<String> agreedIdentity(
      final String field,
      final Optional<String> fromMetadata,
      final Optional<String> fromBackup,
      final int partitionId,
      final long backupId) {
    if (fromMetadata.isPresent() && fromBackup.isPresent() && !fromMetadata.equals(fromBackup)) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "Cannot restore partition %d past backup %d: its backup metadata names %s '%s', but the backup names %s '%s'"
              .formatted(
                  partitionId, backupId, field, fromMetadata.get(), field, fromBackup.get()));
    }
    return fromMetadata.or(() -> fromBackup);
  }
}

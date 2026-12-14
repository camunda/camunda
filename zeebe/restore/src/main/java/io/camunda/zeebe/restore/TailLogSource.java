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
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The uploaded log a partition's restore streams from past its last backup's checkpoint, up to a
 * marker taken after that backup. For a streaming backup, it is the log the backup names. For a
 * backup in the legacy layout, it is the log the partition uploads continuously once enabled, which
 * starts at the last backup's checkpoint.
 *
 * <p>A legacy (pre-8.11) backup names no cluster, tenant, or history. Its cluster and tenant are
 * then taken from the partition's backup metadata, which brokers stamp with the cluster and tenant
 * of their configured {@link DeterministicHistorySupplier}, and its history is the one that
 * supplier derives from them. Until history forks (#71721), a cluster and tenant have this single
 * deterministic history, so it is the history the log after the legacy backup was uploaded in.
 *
 * <p>Both the restore validation, which reads how far this log reaches, and the restore, which
 * streams it, resolve it here, so they always read the same log.
 *
 * @param logId the cluster, tenant and partition the log was uploaded under
 * @param historyId the history of the log
 */
@NullMarked
public record TailLogSource(LogId logId, UUID historyId) {

  private static final Logger LOG = LoggerFactory.getLogger(TailLogSource.class);

  /**
   * Resolves the log uploaded past the given backup, the last of a partition's range, under the
   * cluster and tenant named by the partition's backup metadata or the backup.
   *
   * <p>The metadata names another cluster than the backup once the backup was restored into a new
   * cluster, such as a standalone restore without a configured cluster ID, which generates a new
   * one: that cluster uploads its log under its own name, starting where the restore ended, while
   * the backup's log continued in the source cluster. Neither log is proven to continue the backup
   * as the partition did, so there is no log to restore past the backup from, and the backup itself
   * stays restorable.
   *
   * @return empty if neither names a cluster and tenant, or they name different ones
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
      LOG.info(
          "Not restoring partition {} past backup {}: its backup metadata names {} '{}', but the backup names {} '{}'",
          partitionId,
          backupId,
          field,
          fromMetadata.get(),
          field,
          fromBackup.get());
      return Optional.empty();
    }
    return fromMetadata.or(() -> fromBackup);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static io.camunda.zeebe.util.Unit.unit;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.BackupRangeStatus;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.metrics.BackupManagerMetrics;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Objects;
import java.util.SequencedCollection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Backup manager that takes and manages backup asynchronously */
public final class BackupService extends Actor implements BackupManager {
  private static final Logger LOG = LoggerFactory.getLogger(BackupService.class);
  private final JournalInfoProvider journalInfoProvider;
  private final BrokerMemberId brokerMemberId;
  private final PartitionId partitionId;
  private final BackupServiceImpl internalBackupManager;
  private final PersistedSnapshotStore snapshotStore;
  private final Path segmentsDirectory;
  private final BackupManagerMetrics metrics;
  private final StreamingBackupSupport streamingSupport;

  public BackupService(
      final BrokerMemberId brokerMemberId,
      final PartitionId partitionId,
      final BackupStore backupStore,
      final PersistedSnapshotStore snapshotStore,
      final Path segmentsDirectory,
      final JournalInfoProvider raftMetadataProvider,
      final MeterRegistry partitionRegistry,
      final LogStreamWriter logStreamWriter,
      final DbBackupRangeState backupRangeState,
      final DbCheckpointMetadataState checkpointMetadataState) {
    this(
        brokerMemberId,
        partitionId,
        backupStore,
        snapshotStore,
        segmentsDirectory,
        raftMetadataProvider,
        partitionRegistry,
        logStreamWriter,
        backupRangeState,
        checkpointMetadataState,
        StreamingBackupSupport.disabled());
  }

  public BackupService(
      final BrokerMemberId brokerMemberId,
      final PartitionId partitionId,
      final BackupStore backupStore,
      final PersistedSnapshotStore snapshotStore,
      final Path segmentsDirectory,
      final JournalInfoProvider raftMetadataProvider,
      final MeterRegistry partitionRegistry,
      final LogStreamWriter logStreamWriter,
      final DbBackupRangeState backupRangeState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final StreamingBackupSupport streamingSupport) {
    super("BackupService", partitionId);
    this.brokerMemberId = brokerMemberId;
    this.partitionId = partitionId;
    this.snapshotStore = snapshotStore;
    this.segmentsDirectory = segmentsDirectory;
    this.streamingSupport = Objects.requireNonNull(streamingSupport, "streamingSupport");
    metrics = new BackupManagerMetrics(partitionRegistry);
    internalBackupManager =
        new BackupServiceImpl(
            backupStore,
            logStreamWriter,
            backupRangeState,
            checkpointMetadataState,
            partitionId.number(),
            partitionRegistry,
            actor,
            streamingSupport);
    journalInfoProvider = raftMetadataProvider;
  }

  @Override
  protected void onActorClosing() {
    final ActorFuture<Void> drained = internalBackupManager.closeAsync(actor);
    actor.runOnCompletionBlockingCurrentPhase(
        drained,
        (ignored, err) -> {
          internalBackupManager.closeResources();
          // checkpoints written but not yet processed will not find their reservation once a new
          // backup manager is installed, so nothing needs the snapshots reserved for them anymore
          snapshotStore.releaseAllReservations();
          metrics.close();
          // Completed directly by the streaming support's background tasks, since the closing
          // actor no longer runs externally submitted jobs.
          final ActorFuture<Void> streamingClosed = new CompletableActorFuture<>();
          streamingSupport
              .closeAsync()
              .whenCompleteAsync(
                  (none, error) -> {
                    if (error != null) {
                      streamingClosed.completeExceptionally(error);
                    } else {
                      streamingClosed.complete(unit());
                    }
                  },
                  Runnable::run);
          actor.runOnCompletionBlockingCurrentPhase(streamingClosed, (none, error) -> {});
        });
  }

  @Override
  public ActorFuture<Void> takeBackup(
      final long checkpointId, final BackupDescriptor backupDescriptor) {
    final ActorFuture<Void> result = createFuture();
    actor.run(
        () -> {
          final InProgressBackupImpl inProgressBackup =
              new InProgressBackupImpl(
                  snapshotStore,
                  getBackupId(checkpointId),
                  backupDescriptor,
                  actor,
                  segmentsDirectory,
                  journalInfoProvider);

          final var opMetrics = metrics.startTakingBackup();
          final var backupResult = internalBackupManager.takeBackup(inProgressBackup, actor);
          backupResult.onComplete(opMetrics::complete);

          backupResult.onComplete(
              (ignore, error) -> {
                if (error != null) {
                  LOG.atWarn()
                      .addKeyValue("backup", inProgressBackup.id())
                      .addKeyValue(
                          "position", inProgressBackup.backupDescriptor().checkpointPosition())
                      .setCause(error)
                      .setMessage("Failed to take backup")
                      .log();
                } else {
                  LOG.atInfo()
                      .addKeyValue("backup", inProgressBackup.id())
                      .addKeyValue(
                          "position", inProgressBackup.backupDescriptor().checkpointPosition())
                      .addKeyValue(
                          "partitions", inProgressBackup.backupDescriptor().numberOfPartitions())
                      .setMessage("Completed backup")
                      .log();
                }
              });
          backupResult.onComplete(result);
        });
    return result;
  }

  @Override
  public ActorFuture<Void> requestBackupDeletion(final long checkpointId) {
    return internalBackupManager.writeBackupDeletionCommand(checkpointId, actor);
  }

  @Override
  public ActorFuture<Void> deleteBackup(final long checkpointId) {
    final var operationMetrics = metrics.startDeleting();

    final var backupDeleted =
        internalBackupManager.deleteBackupIfExists(partitionId.number(), checkpointId, actor);
    backupDeleted.onComplete(operationMetrics::complete);
    backupDeleted.onComplete(
        (ignore, error) -> {
          if (error != null) {
            LOG.warn("Failed to delete backup {}", checkpointId, error);
          }
        });
    return backupDeleted;
  }

  @Override
  public void failInProgressBackup(final long lastCheckpointId) {
    internalBackupManager.failInProgressBackups(partitionId.number(), lastCheckpointId, actor);
  }

  @Override
  public void createFailedBackup(
      final long checkpointId,
      final BackupDescriptor backupDescriptor,
      final String failureReason) {
    actor.run(
        () -> {
          backupDescriptor
              .snapshotId()
              .ifPresent(snapshotId -> snapshotStore.releaseReservation(checkpointId, snapshotId));
          final var backupId = getBackupId(checkpointId);
          internalBackupManager.createFailedBackup(
              backupId, backupDescriptor.checkpointPosition(), failureReason, actor);
        });
  }

  @Override
  public ActorFuture<Collection<BackupRangeStatus>> syncMetadata(
      final SequencedCollection<Checkpoint> checkpoints,
      final SequencedCollection<BackupRange> ranges) {
    return internalBackupManager.syncMetadata(checkpoints, ranges, actor);
  }

  @Override
  public ActorFuture<Collection<BackupRangeStatus>> syncMetadata() {
    return internalBackupManager.syncMetadata(actor);
  }

  @Override
  public ActorFuture<Void> requestStateClear() {
    return internalBackupManager.writeClearStateCommand(actor);
  }

  @Override
  public ActorFuture<BackupStatus> getBackupStatus(final long checkpointId) {
    final var operationMetrics = metrics.startQueryingStatus();

    final var future = new CompletableActorFuture<BackupStatus>();
    internalBackupManager
        .getBackupStatus(partitionId.number(), checkpointId, actor)
        .onComplete(
            (backupStatus, throwable) -> {
              if (throwable != null) {
                LOG.warn("Failed to query status of backup {}", checkpointId, throwable);
                future.completeExceptionally(throwable);
              } else {
                if (backupStatus.isEmpty()) {
                  future.complete(BackupStatusImpl.doesNotExist(getBackupId(checkpointId)));
                } else {
                  future.complete(backupStatus.get());
                }
              }
            });
    future.onComplete(operationMetrics::complete);
    return future;
  }

  @Override
  public ActorFuture<Collection<BackupStatus>> listBackups(final String pattern) {
    final var operationMetrics = metrics.startListingBackups();
    final var resultFuture =
        internalBackupManager.listBackups(partitionId.number(), pattern, actor);
    resultFuture.onComplete(operationMetrics::complete);
    resultFuture.onComplete(
        (ignore, error) -> {
          if (error != null) {
            LOG.warn("Failed to list backups", error);
          }
        });
    return resultFuture;
  }

  @Override
  public ActorFuture<Collection<BackupRangeStatus>> getBackupRangeStatus() {
    return internalBackupManager.getBackupRangeStatus(actor);
  }

  private BackupIdentifierImpl getBackupId(final long checkpointId) {
    return new BackupIdentifierImpl(
        brokerMemberId.nodeIdx(), brokerMemberId.zone(), partitionId.number(), checkpointId);
  }

  @Override
  public void releaseSnapshotReservation(final long checkpointId, final String snapshotId) {
    snapshotStore.releaseReservation(checkpointId, snapshotId);
  }
}

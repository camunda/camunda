/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static io.camunda.zeebe.util.Unit.unit;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.BackupRangeStatus;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PrepareHandle;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.processing.state.CheckpointMetadataValue;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.Either;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.SequencedCollection;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class BackupServiceImpl {
  private static final Logger LOG = LoggerFactory.getLogger(BackupServiceImpl.class);

  /** Most backups checked for being in progress after a leader change. */
  private static final int IN_PROGRESS_SCAN_LIMIT = 1000;

  private final Set<InProgressBackup> backupsInProgress = new HashSet<>();
  private final Set<PrepareHandle> inFlightStreamingPrepares = new HashSet<>();
  private final BackupStore backupStore;
  private final LogStreamWriter logStreamWriter;
  private final DbBackupRangeState backupRangeState;
  private final DbCheckpointMetadataState checkpointMetadataState;
  private final BackupMetadataSyncer metadataSyncer;
  private final BackupStoreQueries storeQueries;
  private final StreamingBackupSupport streamingSupport;
  private final int partitionId;
  private @Nullable ConcurrencyControl concurrencyControl;
  private boolean closed;

  BackupServiceImpl(
      final BackupStore backupStore,
      final LogStreamWriter logStreamWriter,
      final DbBackupRangeState backupRangeState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final int partitionId,
      final MeterRegistry meterRegistry,
      final ConcurrencyControl actor) {
    this(
        backupStore,
        logStreamWriter,
        backupRangeState,
        checkpointMetadataState,
        partitionId,
        meterRegistry,
        actor,
        StreamingBackupSupport.disabled());
  }

  BackupServiceImpl(
      final BackupStore backupStore,
      final LogStreamWriter logStreamWriter,
      final DbBackupRangeState backupRangeState,
      final DbCheckpointMetadataState checkpointMetadataState,
      final int partitionId,
      final MeterRegistry meterRegistry,
      final ConcurrencyControl actor,
      final StreamingBackupSupport streamingSupport) {
    this.backupStore = backupStore;
    this.logStreamWriter = logStreamWriter;
    this.backupRangeState = backupRangeState;
    this.checkpointMetadataState = checkpointMetadataState;
    this.partitionId = partitionId;
    this.streamingSupport = Objects.requireNonNull(streamingSupport, "streamingSupport");
    metadataSyncer =
        new BackupMetadataSyncer(
            partitionId, backupStore, meterRegistry, streamingSupport.historySupplier(), actor);
    storeQueries = new BackupStoreQueries(backupStore);
  }

  /**
   * Cancels in-flight backups and returns a future that completes once every streaming preparation
   * worker has exited. The future is completed directly by the exiting worker rather than through
   * {@code executor}, because a closing actor no longer runs externally submitted jobs; await it
   * with a closing-phase subscription and then call {@link #closeResources()}.
   */
  ActorFuture<Void> closeAsync(final ConcurrencyControl executor) {
    LOG.atDebug()
        .addKeyValue("inProgress", backupsInProgress.size())
        .addKeyValue("inFlightStreaming", inFlightStreamingPrepares.size())
        .setMessage("Closing backup service")
        .log();
    closed = true;
    backupsInProgress.forEach(InProgressBackup::close);
    final var pending = new ArrayList<>(inFlightStreamingPrepares);
    inFlightStreamingPrepares.clear();
    pending.forEach(PrepareHandle::cancel);
    if (pending.isEmpty()) {
      return CompletableActorFuture.completed(unit());
    }
    final ActorFuture<Void> drained = executor.createFuture();
    CompletableFuture.allOf(
            pending.stream().map(PrepareHandle::workerExited).toArray(CompletableFuture[]::new))
        .whenCompleteAsync((ignored, err) -> drained.complete(unit()), Runnable::run);
    return drained;
  }

  /** Releases resources owned by this service; call on the actor after {@link #closeAsync}. */
  void closeResources() {
    metadataSyncer.close();
  }

  ActorFuture<Void> takeBackup(
      final InProgressBackup inProgressBackup, final ConcurrencyControl concurrencyControl) {
    LOG.atInfo().addKeyValue("backup", inProgressBackup.id()).setMessage("Taking backup").log();

    this.concurrencyControl = concurrencyControl;

    backupsInProgress.add(inProgressBackup);
    LOG.atDebug()
        .addKeyValue("backup", inProgressBackup.id())
        .setMessage("Querying existing backup status")
        .log();

    final var checkCurrentBackup =
        backupStore.list(
            new BackupIdentifierWildcardImpl(
                Optional.empty(),
                Optional.of(inProgressBackup.id().partitionId()),
                CheckpointPattern.of(inProgressBackup.id().checkpointId())));

    final ActorFuture<Void> backupSaved = concurrencyControl.createFuture();
    final AtomicReference<ConfirmationInfo> confirmationInfo = new AtomicReference<>();

    checkCurrentBackup.whenCompleteAsync(
        (availableBackups, error) -> {
          if (error != null) {
            backupSaved.completeExceptionally(error);
          } else {
            takeBackupIfDoesNotExist(
                availableBackups,
                inProgressBackup,
                concurrencyControl,
                backupSaved,
                confirmationInfo);
          }
        },
        concurrencyControl);

    backupSaved.onComplete((ignore, error) -> closeInProgressBackup(inProgressBackup));
    backupSaved.onSuccess(ignore -> confirmBackup(inProgressBackup, confirmationInfo.get()));

    return backupSaved;
  }

  private void takeBackupIfDoesNotExist(
      final Collection<BackupStatus> availableBackups,
      final InProgressBackup inProgressBackup,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<Void> backupSaved,
      final AtomicReference<ConfirmationInfo> confirmationInfo) {

    final BackupStatus highestStatus =
        availableBackups.isEmpty()
            ? null
            : Collections.max(availableBackups, BackupStatusCode.BY_STATUS);
    final BackupStatusCode existingBackupStatus =
        highestStatus == null ? BackupStatusCode.DOES_NOT_EXIST : highestStatus.statusCode();
    switch (existingBackupStatus) {
      case COMPLETED -> {
        final BackupStatus existing = requireNonNull(highestStatus, "highestStatus");
        final var existingDescriptor =
            existing.descriptor().filter(d -> isSameCheckpoint(d, inProgressBackup));
        if (existingDescriptor.isEmpty()) {
          LOG.atWarn()
              .addKeyValue("backup", inProgressBackup.id())
              .addKeyValue("existing", existing.id())
              .setMessage(
                  "Backup is already completed for another checkpoint position or type, will not"
                      + " reuse it")
              .log();
          backupSaved.completeExceptionally(
              new BackupAlreadyExistsException(inProgressBackup.id(), BackupStatusCode.COMPLETED));
          return;
        }
        LOG.atDebug()
            .addKeyValue("backup", inProgressBackup.id())
            .setMessage("Backup is already completed, will not take a new one")
            .log();
        confirmIfReplicated(
            existing.id(),
            backupSaved,
            () -> recordReusedConfirmation(existingDescriptor.get(), confirmationInfo),
            concurrencyControl);
      }
      case FAILED, IN_PROGRESS -> {
        LOG.atWarn()
            .addKeyValue("backup", inProgressBackup.id())
            .addArgument(existingBackupStatus)
            .setMessage("Backup already exists with status {}, will not take a new one")
            .log();
        backupSaved.completeExceptionally(
            new BackupAlreadyExistsException(inProgressBackup.id(), existingBackupStatus));
      }
      case DOES_NOT_EXIST -> {
        LOG.atDebug()
            .addKeyValue("backup", inProgressBackup.id())
            .setMessage("No existing backup found, taking a new backup")
            .log();
        if (usesStreamingLayout(inProgressBackup)) {
          takeStreamingBackup(inProgressBackup, concurrencyControl, backupSaved, confirmationInfo);
        } else {
          inProgressBackup
              .reserveSnapshot()
              .andThen(inProgressBackup::findSegmentFiles, concurrencyControl)
              .andThen(ok -> inProgressBackup.findSnapshotFiles(), concurrencyControl)
              .onComplete(
                  (result, error) -> {
                    if (error != null) {
                      failBackup(inProgressBackup, backupSaved, error);
                    } else {
                      saveBackup(inProgressBackup, backupSaved);
                    }
                  },
                  concurrencyControl);
        }
      }
      default -> LOG.warn("Invalid case on BackupStatus {}", existingBackupStatus);
    }
  }

  /**
   * Whether a completed backup with this attempt's ID was taken at the same checkpoint. A
   * checkpoint ID can be reused at another position or with another type, for example after a
   * restore, and confirming such a backup would blend its manifest into this checkpoint's
   * confirmation.
   */
  private static boolean isSameCheckpoint(
      final BackupDescriptor existing, final InProgressBackup inProgressBackup) {
    final var expected = inProgressBackup.backupDescriptor();
    return existing.checkpointPosition() == expected.checkpointPosition()
        && existing.checkpointType() == expected.checkpointType();
  }

  /**
   * A checkpoint that carries a reserved snapshot was written after the checkpoint snapshot
   * reservation chose the legacy layout, so it stays legacy even if the shared format gate opened
   * since then; otherwise the reserved snapshot would be pinned for nothing.
   */
  private boolean usesStreamingLayout(final InProgressBackup inProgressBackup) {
    return inProgressBackup.backupDescriptor().snapshotId().isEmpty()
        && streamingSupport.formatGate().useNewLayout();
  }

  private void takeStreamingBackup(
      final InProgressBackup inProgressBackup,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<Void> backupSaved,
      final AtomicReference<ConfirmationInfo> confirmationInfo) {
    final StreamingBackupCoordinator coordinator = streamingSupport.coordinator();
    if (coordinator == null) {
      // the leader is tearing down its log uploads, so the checkpoint may not be committed yet
      failBeforeSavingInProgress(
          inProgressBackup,
          backupSaved,
          new IllegalStateException(
              "Streaming backup coordinator is not available for partition " + partitionId));
      return;
    }

    if (closed) {
      backupSaved.completeExceptionally(new CancellationException("BackupService is closing"));
      return;
    }

    // The checkpoint descriptor's firstLogPosition carries the previous backup's checkpoint
    // position for preparation; this backup's own restore boundary is only known once prepared.
    final var descriptor = inProgressBackup.backupDescriptor();
    final var initialBackup =
        new BackupImpl(
            inProgressBackup.id(),
            new BackupDescriptorImpl(
                descriptor.snapshotId(),
                OptionalLong.empty(),
                descriptor.checkpointPosition(),
                descriptor.numberOfPartitions(),
                descriptor.brokerVersion(),
                descriptor.checkpointTimestamp(),
                descriptor.checkpointType(),
                descriptor.historyId(),
                descriptor.clusterId(),
                descriptor.tenantId()),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    final PrepareHandle handle = coordinator.startPrepare(inProgressBackup.id(), descriptor);
    inFlightStreamingPrepares.add(handle);
    // Only worker exit releases the handle: result() settles as soon as preparation is cancelled,
    // while the worker may still read a reserved snapshot that closeAsync() must wait for.
    handle
        .workerExited()
        .whenCompleteAsync(
            (ignored, error) -> inFlightStreamingPrepares.remove(handle), concurrencyControl);

    // Persist the IN_PROGRESS manifest only once the checkpoint is committed: a checkpoint lost
    // in a leader change would otherwise leave a manifest above the new leader's latest checkpoint,
    // which its failover scan never marks as failed. Status queries see IN_PROGRESS during the
    // remaining preparation (log flush, fallback snapshot upload, replication wait).
    final CompletableFuture<Void> inProgressSaved =
        handle
            .checkpointCommitted()
            .thenComposeAsync(
                committed ->
                    closed
                        ? CompletableFuture.failedFuture(
                            new CancellationException("BackupService is closing"))
                        : backupStore.saveInProgress(initialBackup),
                concurrencyControl);

    // A manifest that could not be written (even if the write landed remotely) must not wait for
    // the whole preparation before being marked failed.
    inProgressSaved.whenCompleteAsync(
        (ignored, saveError) -> {
          if (saveError != null) {
            handle.cancel();
          }
        },
        concurrencyControl);

    CompletableFuture.allOf(inProgressSaved, handle.result())
        .whenCompleteAsync(
            (ignored, ignoredError) -> {
              if (closed) {
                backupSaved.completeExceptionally(
                    new CancellationException("BackupService is closing"));
                return;
              }
              final @Nullable Throwable commitError = failureOf(handle.checkpointCommitted());
              if (commitError != null) {
                failBeforeSavingInProgress(
                    inProgressBackup, backupSaved, unwrapCompletionException(commitError));
                return;
              }
              final @Nullable Throwable saveError = failureOf(inProgressSaved);
              if (saveError != null) {
                failToSaveInProgress(
                    inProgressBackup, backupSaved, unwrapCompletionException(saveError));
                return;
              }
              final @Nullable Throwable prepareError = failureOf(handle.result());
              if (prepareError != null) {
                failBackupIfStillInProgress(
                    inProgressBackup, backupSaved, unwrapCompletionException(prepareError));
                return;
              }
              completeStreamingBackup(
                  inProgressBackup,
                  handle.result().join(),
                  concurrencyControl,
                  backupSaved,
                  confirmationInfo);
            },
            concurrencyControl);
  }

  /**
   * Fails a backup whose checkpoint was not proven committed, so no {@code IN_PROGRESS} manifest
   * was written. It is not marked failed either: the checkpoint may never have been committed, and
   * a {@code FAILED} manifest would then block a later attempt at the same backup after a failover.
   */
  private static void failBeforeSavingInProgress(
      final InProgressBackup inProgressBackup,
      final ActorFuture<Void> backupSaved,
      final Throwable commitError) {
    LOG.atWarn()
        .addKeyValue("backup", inProgressBackup.id())
        .setCause(commitError)
        .setMessage("Backup failed before its checkpoint was committed, writing no manifest")
        .log();
    backupSaved.completeExceptionally(commitError);
  }

  /**
   * A manifest that already existed belongs to another attempt at the same backup, which must not
   * be marked as failed by this one. Any other failure leaves it unknown whether this attempt's
   * write landed, so a manifest still in progress is marked failed rather than left without an
   * owner, while one that was deleted, completed, or failed since is left as it is.
   */
  private void failToSaveInProgress(
      final InProgressBackup inProgressBackup,
      final ActorFuture<Void> backupSaved,
      final Throwable saveError) {
    if (saveError instanceof ManifestAlreadyExistsException) {
      LOG.atWarn()
          .addKeyValue("backup", inProgressBackup.id())
          .setCause(saveError)
          .setMessage("Backup manifest was created by another attempt, leaving it as it is")
          .log();
      backupSaved.completeExceptionally(saveError);
    } else {
      failBackupIfStillInProgress(inProgressBackup, backupSaved, saveError);
    }
  }

  private void completeStreamingBackup(
      final InProgressBackup inProgressBackup,
      final PreparedBackup prepared,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<Void> backupSaved,
      final AtomicReference<ConfirmationInfo> confirmationInfo) {
    LOG.atDebug()
        .addKeyValue("backup", inProgressBackup.id())
        .setMessage("Completing lightweight streaming backup manifest")
        .log();
    backupStore
        .completeInProgress(prepared.backup())
        .whenCompleteAsync(
            (ignore, saveError) -> {
              if (closed) {
                backupSaved.completeExceptionally(
                    new CancellationException("BackupService is closing"));
                return;
              }
              if (saveError != null) {
                confirmIfCompletedOrFail(
                    inProgressBackup,
                    prepared,
                    backupSaved,
                    confirmationInfo,
                    unwrapCompletionException(saveError),
                    concurrencyControl);
              } else {
                confirmationInfo.set(
                    new ConfirmationInfo(
                        prepared.firstLogPosition(), prepared.contiguousWithBackupPosition()));
                backupSaved.complete(unit());
              }
            },
            concurrencyControl);
  }

  /**
   * A failed completion may still have published the {@code COMPLETED} manifest, for example if
   * only its response was lost. If the manifest describes the prepared backup, the backup is
   * confirmed as if the completion had succeeded, so it enters the restorable backup ranges.
   */
  private void confirmIfCompletedOrFail(
      final InProgressBackup inProgressBackup,
      final PreparedBackup prepared,
      final ActorFuture<Void> backupSaved,
      final AtomicReference<ConfirmationInfo> confirmationInfo,
      final Throwable completionError,
      final ConcurrencyControl concurrencyControl) {
    backupStore
        .getStatus(inProgressBackup.id())
        .whenCompleteAsync(
            (status, statusError) -> {
              if (closed) {
                backupSaved.completeExceptionally(
                    new CancellationException("BackupService is closing"));
              } else if (statusError == null && isCompletionOf(status, prepared)) {
                LOG.atInfo()
                    .addKeyValue("backup", inProgressBackup.id())
                    .setCause(completionError)
                    .setMessage("Completing backup failed, but its manifest was completed")
                    .log();
                confirmIfReplicated(
                    inProgressBackup.id(),
                    backupSaved,
                    () ->
                        confirmationInfo.set(
                            new ConfirmationInfo(
                                prepared.firstLogPosition(),
                                prepared.contiguousWithBackupPosition())),
                    concurrencyControl);
              } else {
                failBackupIfStillInProgress(inProgressBackup, backupSaved, completionError);
              }
            },
            concurrencyControl);
  }

  /**
   * A reused backup's manifest does not record whether the log continued the previous backup
   * without a gap. A streaming backup is confirmed as not contiguous, so that a non-application gap
   * between adjacent record positions never merges ranges. Legacy backups keep reporting no
   * continuity, so their firstLogPosition boundary check still extends the range.
   */
  private static void recordReusedConfirmation(
      final BackupDescriptor existingDescriptor,
      final AtomicReference<ConfirmationInfo> confirmationInfo) {
    final long contiguousWithBackupPosition =
        existingDescriptor.historyId().isPresent() ? CheckpointRecord.NOT_CONTIGUOUS : -1L;
    existingDescriptor
        .firstLogPosition()
        .ifPresent(
            firstLogPos ->
                confirmationInfo.set(
                    new ConfirmationInfo(firstLogPos, contiguousWithBackupPosition)));
  }

  /**
   * Completes {@code backupSaved}, so that the backup is confirmed, only once the store verified
   * that the {@code COMPLETED} manifest of {@code completedId} is replicated: a manifest found
   * completed, rather than completed by this attempt, does not prove that.
   */
  private void confirmIfReplicated(
      final BackupIdentifier completedId,
      final ActorFuture<Void> backupSaved,
      final Runnable recordConfirmation,
      final ConcurrencyControl concurrencyControl) {
    backupStore
        .awaitManifestReplication(completedId)
        .whenCompleteAsync(
            (ignored, replicationError) -> {
              if (closed) {
                backupSaved.completeExceptionally(
                    new CancellationException("BackupService is closing"));
              } else if (replicationError != null) {
                LOG.atWarn()
                    .addKeyValue("backup", completedId)
                    .setCause(replicationError)
                    .setMessage("Backup manifest is completed, but not verified as replicated")
                    .log();
                backupSaved.completeExceptionally(unwrapCompletionException(replicationError));
              } else {
                recordConfirmation.run();
                backupSaved.complete(unit());
              }
            },
            concurrencyControl);
  }

  private static boolean isCompletionOf(final BackupStatus status, final PreparedBackup prepared) {
    if (status.statusCode() != BackupStatusCode.COMPLETED || status.descriptor().isEmpty()) {
      return false;
    }
    final var completed = status.descriptor().get();
    final var expected = prepared.backup().descriptor();
    return completed.checkpointPosition() == expected.checkpointPosition()
        && completed.firstLogPosition().equals(expected.firstLogPosition())
        && completed.snapshotId().equals(expected.snapshotId())
        && completed.historyId().equals(expected.historyId());
  }

  /**
   * Marks the backup as failed only if the {@code IN_PROGRESS} manifest this leader wrote still is.
   * The backup may have been deleted, or failed or completed by another leader, while it was
   * prepared or completed; marking it failed then would resurrect a deleted backup as {@code
   * FAILED} or overwrite a completed one. The store checks the stored manifest and writes the
   * failure in one conditional step, so it cannot race with such a change.
   */
  private void failBackupIfStillInProgress(
      final InProgressBackup inProgressBackup,
      final ActorFuture<Void> backupSaved,
      final Throwable error) {
    LOG.atWarn()
        .addKeyValue("backup", inProgressBackup.id())
        .setCause(error)
        .setMessage("Marking backup as failed if its manifest is still in progress")
        .log();
    backupSaved.completeExceptionally(error);
    backupStore
        .markFailedIfInProgress(inProgressBackup.id(), failureReason(error))
        .exceptionallyAsync(
            failed -> {
              LOG.atWarn()
                  .addKeyValue("backup", inProgressBackup.id())
                  .setCause(failed)
                  .setMessage("Failed to mark backup as failed if still in progress")
                  .log();
              return null;
            },
            Runnable::run);
  }

  private static @Nullable Throwable failureOf(final CompletableFuture<?> completed) {
    return switch (completed.state()) {
      case FAILED -> completed.exceptionNow();
      case CANCELLED -> new CancellationException();
      case SUCCESS, RUNNING -> null;
    };
  }

  private static Throwable unwrapCompletionException(final Throwable error) {
    if (error instanceof final CompletionException ce && ce.getCause() != null) {
      return ce.getCause();
    }
    return error;
  }

  private void saveBackup(
      final InProgressBackup inProgressBackup, final ActorFuture<Void> backupSaved) {
    saveBackup(inProgressBackup)
        .onComplete(
            proceed(
                error -> failBackup(inProgressBackup, backupSaved, error),
                () -> backupSaved.complete(unit())));
  }

  private ActorFuture<Void> saveBackup(final InProgressBackup inProgressBackup) {
    final var executor = concurrencyControl;
    if (executor == null) {
      return CompletableActorFuture.completedExceptionally(
          new IllegalStateException("concurrencyControl must be set before saving a backup"));
    }
    final ActorFuture<Void> future = executor.createFuture();
    final var backup = inProgressBackup.createBackup();
    LOG.atDebug().addKeyValue("backup", inProgressBackup.id()).setMessage("Saving backup").log();
    inProgressBackup
        .reserveSnapshotFiles()
        .onComplete(
            (reservation, reserveError) -> {
              if (reserveError != null) {
                future.completeExceptionally("Failed to reserve snapshot of backup", reserveError);
                return;
              }
              SnapshotReservations.holdWhile(reservation, () -> backupStore.save(backup))
                  .whenCompleteAsync(
                      (ignore, error) -> {
                        if (error == null) {
                          future.complete(unit());
                        } else {
                          future.completeExceptionally("Failed to save backup", error);
                        }
                      },
                      executor);
            },
            // not the actor: if it closes meanwhile, the reservation must still reach holdWhile
            Runnable::run);
    return future;
  }

  private void failBackup(
      final InProgressBackup inProgressBackup,
      final ActorFuture<Void> backupSaved,
      final Throwable error) {
    LOG.atWarn()
        .addKeyValue("backup", inProgressBackup.id())
        .setCause(error)
        .setMessage("Marking backup as failed")
        .log();
    backupSaved.completeExceptionally(error);
    backupStore
        .markFailed(inProgressBackup.id(), failureReason(error))
        .exceptionallyAsync(
            failed -> {
              LOG.atWarn()
                  .addKeyValue("backup", inProgressBackup.id())
                  .setCause(failed)
                  .setMessage("Failed to mark backup as failed")
                  .log();
              return null;
            },
            Runnable::run);
  }

  private static String failureReason(final Throwable error) {
    return error.getMessage() != null ? error.getMessage() : error.toString();
  }

  private void closeInProgressBackup(final InProgressBackup inProgressBackup) {
    backupsInProgress.remove(inProgressBackup);
    inProgressBackup.close();
  }

  private void confirmBackup(
      final InProgressBackup inProgressBackup, final @Nullable ConfirmationInfo confirmationInfo) {
    final var checkpointId = inProgressBackup.id().checkpointId();
    LOG.atDebug()
        .addKeyValue("backup", inProgressBackup.id())
        .log("Confirming backup for checkpoint");
    final var descriptor = inProgressBackup.backupDescriptor();
    final long firstLogPosition =
        confirmationInfo != null
            ? confirmationInfo.firstLogPosition()
            : inProgressBackup.getFirstLogPosition().orElse(-1L);
    final long contiguousWithBackupPosition =
        confirmationInfo != null ? confirmationInfo.contiguousWithBackupPosition() : -1L;
    final var confirmation =
        new CheckpointRecord()
            .setCheckpointId(checkpointId)
            .setCheckpointPosition(descriptor.checkpointPosition())
            .setCheckpointType(descriptor.checkpointType())
            .setFirstLogPosition(firstLogPosition)
            .setContiguousWithBackupPosition(contiguousWithBackupPosition);
    if (streamingSupport.formatGate().supportsCheckpointTimestamp()) {
      confirmation.setCheckpointTimestamp(descriptor.checkpointTimestamp().toEpochMilli());
    }
    final var confirmationWritten =
        logStreamWriter.tryWrite(
            WriteContext.internal(),
            LogAppendEntry.of(
                new RecordMetadata()
                    .recordType(RecordType.COMMAND)
                    .valueType(ValueType.CHECKPOINT)
                    .intent(CheckpointIntent.CONFIRM_BACKUP),
                confirmation));
    switch (confirmationWritten) {
      case Either.Left(final var error) ->
          LOG.atWarn()
              .addKeyValue("backup", inProgressBackup.id())
              .addKeyValue("error", error)
              .setMessage("Could not confirm backup")
              .log();
      case final Either.Right<WriteFailure, Long> position ->
          LOG.atDebug()
              .addKeyValue("backup", inProgressBackup.id())
              .addKeyValue("position", position.value())
              .setMessage("Confirmed backup")
              .log();
    }
  }

  private BiConsumer<Void, @Nullable Throwable> proceed(
      final Consumer<Throwable> onError, final Runnable nextStep) {
    return (ignore, error) -> {
      if (error != null) {
        onError.accept(error);
      } else {
        nextStep.run();
      }
    };
  }

  ActorFuture<Optional<BackupStatus>> getBackupStatus(
      final int partitionId, final long checkpointId, final ConcurrencyControl executor) {
    return storeQueries.getBackupStatus(partitionId, checkpointId, executor);
  }

  /**
   * Marks backups a previous leader left in progress as failed. Reading every manifest of the
   * partition takes minutes on a large store, so only the newest backups are scanned: anything
   * older was left behind by a leader change that an earlier scan already cleaned up.
   */
  void failInProgressBackups(
      final int partitionId, final long lastCheckpointId, final ConcurrencyControl executor) {
    if (lastCheckpointId == CheckpointState.NO_CHECKPOINT) {
      return;
    }
    // The store call is deferred into executor.run below so a store that is shutting down (a
    // racing leadership change) fails the returned future asynchronously instead of throwing
    // RejectedExecutionException synchronously on the caller's thread.
    executor.run(
        () ->
            backupStore
                .list(
                    new BackupIdentifierWildcardImpl(
                        Optional.empty(), Optional.of(partitionId), CheckpointPattern.any()),
                    ListOptions.newestFirst(
                        OptionalLong.empty(), OptionalInt.of(IN_PROGRESS_SCAN_LIMIT)))
                .thenAcceptAsync(
                    backups ->
                        backups.stream()
                            .filter(backup -> backup.id().checkpointId() <= lastCheckpointId)
                            .forEach(backup -> failInProgressBackup(backup, executor)),
                    executor)
                .exceptionallyAsync(
                    failure -> {
                      LOG.warn("Failed to list backups that should be marked as failed", failure);
                      return null;
                    },
                    executor));
  }

  private void failInProgressBackup(
      final BackupStatus backupStatus, final ConcurrencyControl executor) {
    if (backupStatus.statusCode() != BackupStatusCode.IN_PROGRESS) {
      return;
    }

    LOG.info(
        "The backup {} initiated by previous leader is still in progress. Marking it as failed.",
        backupStatus.id());

    backupStore
        .markFailedIfInProgress(backupStatus.id(), "Backup is cancelled due to leader change.")
        .thenAcceptAsync(
            ignore -> LOG.trace("Marked backup {} as failed if in progress.", backupStatus.id()),
            executor)
        .exceptionallyAsync(
            failed -> {
              LOG.warn("Failed to mark backup {} as failed", backupStatus.id(), failed);
              return null;
            },
            executor);
  }

  ActorFuture<Void> writeBackupDeletionCommand(
      final long checkpointId, final ConcurrencyControl executor) {
    final ActorFuture<Void> deleteCompleted = executor.createFuture();
    final var deleteWritten =
        logStreamWriter.tryWrite(
            WriteContext.internal(),
            LogAppendEntry.of(
                new RecordMetadata()
                    .recordType(RecordType.COMMAND)
                    .valueType(ValueType.CHECKPOINT)
                    .intent(CheckpointIntent.DELETE_BACKUP),
                new CheckpointRecord().setCheckpointId(checkpointId)));
    switch (deleteWritten) {
      case Either.Left(final var error) ->
          deleteCompleted.completeExceptionally(
              new RuntimeException("Failed to write DELETE_BACKUP command: " + error));
      case final Either.Right<WriteFailure, Long> ignoredPosition ->
          deleteCompleted.complete(unit());
    }
    return deleteCompleted;
  }

  ActorFuture<Void> writeClearStateCommand(final ConcurrencyControl executor) {
    final ActorFuture<Void> clearCompleted = executor.createFuture();
    final var clearWritten =
        logStreamWriter.tryWrite(
            WriteContext.internal(),
            LogAppendEntry.of(
                new RecordMetadata()
                    .recordType(RecordType.COMMAND)
                    .valueType(ValueType.CHECKPOINT)
                    .intent(CheckpointIntent.CLEAR_STATE),
                new CheckpointRecord()));
    switch (clearWritten) {
      case Either.Left(final var error) ->
          clearCompleted.completeExceptionally(
              new RuntimeException("Failed to write CLEAR_STATE command: " + error));
      case final Either.Right<WriteFailure, Long> ignoredPosition ->
          clearCompleted.complete(unit());
    }
    return clearCompleted;
  }

  ActorFuture<Void> deleteBackupIfExists(
      final int partitionId, final long checkpointId, final ConcurrencyControl executor) {
    final var result = executor.<Void>createFuture();
    final var pattern =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(checkpointId));

    backupStore
        .list(pattern)
        .thenComposeAsync(
            backups ->
                CompletableFuture.allOf(
                    backups.stream()
                        .map(
                            backup ->
                                backupStore
                                    .markDeleted(backup.id())
                                    .thenComposeAsync(
                                        ignored -> backupStore.delete(backup.id()), executor))
                        .toArray(CompletableFuture[]::new)),
            executor)
        .exceptionallyAsync(
            error -> {
              LOG.warn(
                  "Failed to delete backup for checkpoint {} from backup store",
                  checkpointId,
                  error);
              return null;
            },
            executor)
        .whenCompleteAsync(result, executor);
    return result;
  }

  ActorFuture<Collection<BackupStatus>> listBackups(
      final int partitionId, final String pattern, final ConcurrencyControl executor) {
    return storeQueries.listBackups(partitionId, pattern, executor);
  }

  ActorFuture<Collection<BackupRangeStatus>> getBackupRangeStatus(
      final ConcurrencyControl executor) {
    LOG.atDebug().setMessage("Listing backup ranges").log();
    final ActorFuture<Collection<BackupRangeStatus>> future = executor.createFuture();
    executor.run(
        () -> {
          try {
            final var ranges = backupRangeState.getAllRanges();
            buildRangeStatuses(future, ranges);
          } catch (final Exception e) {
            LOG.atError()
                .setMessage("Failed to read backup ranges from column families")
                .setCause(e)
                .log();
            future.completeExceptionally(e);
          }
        });
    return future;
  }

  private static BackupRangeStatus.CheckpointInfo toCheckpointInfo(
      final long checkpointId, final CheckpointMetadataValue meta) {
    return new BackupRangeStatus.CheckpointInfo(
        checkpointId,
        meta.getCheckpointPosition(),
        meta.getCheckpointTimestamp(),
        requireNonNull(meta.getCheckpointType()),
        meta.getFirstLogPosition());
  }

  void createFailedBackup(
      final BackupIdentifier backupId,
      final long checkpointPosition,
      final String failureReason,
      final ConcurrencyControl executor) {
    executor.run(
        () -> {
          LOG.debug(
              "Creating failed backup {} at position {} due to: {}",
              backupId,
              checkpointPosition,
              failureReason);

          // Directly mark the backup as failed - this will create the backup entry with failed
          // status
          backupStore
              .markFailed(backupId, failureReason)
              .thenAcceptAsync(
                  ignore -> LOG.trace("Successfully created failed backup {}", backupId), executor)
              .exceptionallyAsync(
                  error -> {
                    LOG.debug("Failed to create failed backup {}", backupId, error);
                    return null;
                  },
                  executor);
        });
  }

  /**
   * Writes {@code snapshot}, committed by the stream processor, in the background, unless a newer
   * one was recorded, which is then written instead; see {@link
   * BackupMetadataSyncer#storeInBackground}.
   */
  void syncMetadata(final BackupMetadataSnapshot snapshot) {
    LOG.atDebug().setMessage("Syncing backup metadata").log();
    metadataSyncer.storeInBackground(snapshot);
  }

  void recordMetadata(final BackupMetadataSnapshot snapshot) {
    metadataSyncer.record(snapshot);
  }

  /** Writes the latest snapshot recorded from the stream processor. */
  ActorFuture<Collection<BackupRangeStatus>> syncMetadata(final ConcurrencyControl executor) {
    return rangeStatusesOnceWritten(metadataSyncer.storeLatest(), executor);
  }

  private ActorFuture<Collection<BackupRangeStatus>> rangeStatusesOnceWritten(
      final CompletableFuture<BackupMetadataSnapshot> written, final ConcurrencyControl executor) {
    final var future = executor.<Collection<BackupRangeStatus>>createFuture();
    written.whenCompleteAsync(
        (snapshot, error) -> {
          if (error != null) {
            future.completeExceptionally(error);
          } else {
            future.complete(rangeStatuses(snapshot));
          }
        },
        executor);
    return future;
  }

  /**
   * Resolves the boundaries of the snapshot's ranges from the snapshot's own checkpoints, so the
   * response describes exactly the metadata written, even if the state changed since.
   */
  private static List<BackupRangeStatus> rangeStatuses(final BackupMetadataSnapshot snapshot) {
    final var checkpoints = new HashMap<Long, Checkpoint>();
    snapshot
        .checkpoints()
        .forEach(checkpoint -> checkpoints.put(checkpoint.checkpointId(), checkpoint));
    final var result = new ArrayList<BackupRangeStatus>(snapshot.ranges().size());
    for (final var range : snapshot.ranges()) {
      final var first = checkpoints.get(range.start());
      final var last = checkpoints.get(range.end());
      if (first == null || last == null) {
        LOG.atWarn()
            .addKeyValue("rangeStart", range.start())
            .addKeyValue("rangeEnd", range.end())
            .addKeyValue("firstMetaPresent", first != null)
            .addKeyValue("lastMetaPresent", last != null)
            .setMessage("Checkpoint metadata missing for range boundary, skipping range")
            .log();
        continue;
      }
      result.add(new BackupRangeStatus(toCheckpointInfo(first), toCheckpointInfo(last)));
    }
    return result;
  }

  private static BackupRangeStatus.CheckpointInfo toCheckpointInfo(final Checkpoint checkpoint) {
    return new BackupRangeStatus.CheckpointInfo(
        checkpoint.checkpointId(),
        checkpoint.checkpointPosition(),
        checkpoint.checkpointTimestamp(),
        checkpoint.checkpointType(),
        checkpoint.firstLogPosition());
  }

  private void buildRangeStatuses(
      final ActorFuture<Collection<BackupRangeStatus>> future,
      final SequencedCollection<BackupRange> ranges) {
    final var result = new ArrayList<BackupRangeStatus>(ranges.size());
    for (final var range : ranges) {
      // IMPORTANT: getCheckpoint() returns a shared mutable flyweight from the column
      // family. We must extract data into an immutable record immediately after each
      // call, before the next call overwrites the flyweight's internal buffer.
      final var firstMeta = checkpointMetadataState.getCheckpoint(range.start());
      final var first = firstMeta == null ? null : toCheckpointInfo(range.start(), firstMeta);
      final var lastMeta = checkpointMetadataState.getCheckpoint(range.end());
      final var last = lastMeta == null ? null : toCheckpointInfo(range.end(), lastMeta);
      if (first == null || last == null) {
        LOG.atWarn()
            .addKeyValue("rangeStart", range.start())
            .addKeyValue("rangeEnd", range.end())
            .addKeyValue("firstMetaPresent", first != null)
            .addKeyValue("lastMetaPresent", last != null)
            .setMessage("Checkpoint metadata missing for range boundary, skipping range")
            .log();
        continue;
      }
      result.add(new BackupRangeStatus(first, last));
    }
    future.complete(result);
  }

  private record ConfirmationInfo(long firstLogPosition, long contiguousWithBackupPosition) {}
}

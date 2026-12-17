/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.api.CheckpointListener;
import io.camunda.zeebe.backup.metrics.CheckpointMetrics;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.stream.api.ProcessingResult;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.RecordProcessor;
import io.camunda.zeebe.stream.api.RecordProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.scheduling.ProcessingScheduleService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Process and replays records related to Checkpoint. */
public final class CheckpointRecordsProcessor
    implements RecordProcessor, StreamProcessorLifecycleAware {

  private static final Logger LOG = LoggerFactory.getLogger(CheckpointRecordsProcessor.class);

  private final BackupManager backupManager;
  private final boolean trackBackupMetadata;
  private final boolean syncMetadataOnMarker;

  @SuppressWarnings("NullAway.Init")
  private CheckpointCreateProcessor checkpointCreateProcessor;

  @SuppressWarnings("NullAway.Init")
  private CheckpointConfirmBackupProcessor checkpointConfirmBackupProcessor;

  @SuppressWarnings("NullAway.Init")
  private CheckpointDeleteBackupProcessor checkpointDeleteBackupProcessor;

  @SuppressWarnings("NullAway.Init")
  private CheckpointClearStateProcessor checkpointClearStateProcessor;

  @SuppressWarnings("NullAway.Init")
  private CheckpointCreatedEventApplier checkpointCreatedEventApplier;

  @SuppressWarnings("NullAway.Init")
  private CheckpointBackupConfirmedApplier checkpointBackupConfirmedApplier;

  @SuppressWarnings("NullAway.Init")
  private CheckpointBackupDeletedApplier checkpointBackupDeletedApplier;

  @SuppressWarnings("NullAway.Init")
  private CheckpointStateClearedApplier checkpointStateClearedApplier;

  //  Can be accessed concurrently by other threads to add new listeners. Hence we have to use a
  // thread safe collection
  private final Set<CheckpointListener> checkpointListeners = new CopyOnWriteArraySet<>();
  private final CheckpointMetrics metrics;
  private final UploadProgress uploadProgress;
  private final BackupFormatGate formatGate;
  private @Nullable DbCheckpointState checkpointState;
  private @Nullable DbCheckpointMetadataState checkpointMetadataState;
  private @Nullable DbBackupRangeState backupRangeState;
  private @Nullable BackupMetadataMirror metadataMirror;
  private long metadataRevision;
  private @Nullable ProcessingScheduleService executor;
  private @Nullable ScalingStatusSupplier scalingInProgressSupplier;
  private @Nullable PartitionCountSupplier partitionCountSupplier;

  public CheckpointRecordsProcessor(
      final BackupManager backupManager,
      final MeterRegistry registry,
      final boolean trackBackupMetadata) {
    this(backupManager, registry, trackBackupMetadata, UploadProgress.empty());
  }

  public CheckpointRecordsProcessor(
      final BackupManager backupManager,
      final MeterRegistry registry,
      final boolean trackBackupMetadata,
      final UploadProgress uploadProgress) {
    this(backupManager, registry, trackBackupMetadata, uploadProgress, false);
  }

  public CheckpointRecordsProcessor(
      final BackupManager backupManager,
      final MeterRegistry registry,
      final boolean trackBackupMetadata,
      final UploadProgress uploadProgress,
      final boolean syncMetadataOnMarker) {
    this(
        backupManager,
        registry,
        trackBackupMetadata,
        uploadProgress,
        syncMetadataOnMarker,
        BackupFormatGate.alwaysLegacy());
  }

  /**
   * @param syncMetadataOnMarker whether creating a marker checkpoint writes the backup metadata;
   *     only takes effect with {@code trackBackupMetadata}, which records markers in it
   */
  public CheckpointRecordsProcessor(
      final BackupManager backupManager,
      final MeterRegistry registry,
      final boolean trackBackupMetadata,
      final UploadProgress uploadProgress,
      final boolean syncMetadataOnMarker,
      final BackupFormatGate formatGate) {
    this.formatGate = formatGate;
    this.backupManager = backupManager;
    this.trackBackupMetadata = trackBackupMetadata;
    this.syncMetadataOnMarker = trackBackupMetadata && syncMetadataOnMarker;
    metrics = new CheckpointMetrics(registry);
    this.uploadProgress = requireNonNull(uploadProgress, "uploadProgress");
  }

  public void setScalingInProgressSupplier(final ScalingStatusSupplier scalingInProgressSupplier) {
    this.scalingInProgressSupplier = scalingInProgressSupplier;
  }

  /**
   * Sets the supplier that provides the current partition count from routing information. This must
   * be called before init() is called.
   *
   * @param partitionCountSupplier supplier that returns current partition count
   */
  public void setPartitionCountSupplier(final PartitionCountSupplier partitionCountSupplier) {
    this.partitionCountSupplier = partitionCountSupplier;
  }

  @Override
  public void init(final RecordProcessorContext recordProcessorContext) {
    executor = recordProcessorContext.getScheduleService();
    checkpointState =
        new DbCheckpointState(
            recordProcessorContext.getZeebeDb(), recordProcessorContext.getTransactionContext());

    checkpointMetadataState =
        new DbCheckpointMetadataState(
            recordProcessorContext.getZeebeDb(), recordProcessorContext.getTransactionContext());
    backupRangeState =
        new DbBackupRangeState(
            recordProcessorContext.getZeebeDb(), recordProcessorContext.getTransactionContext());

    if (scalingInProgressSupplier == null) {
      throw new IllegalStateException("Scaling in progress supplier is not initialized.");
    }
    if (partitionCountSupplier == null) {
      throw new IllegalStateException("Partition count supplier is not initialized.");
    }
    checkpointCreatedEventApplier =
        new CheckpointCreatedEventApplier(
            checkpointState, checkpointMetadataState, checkpointListeners, trackBackupMetadata);
    checkpointBackupConfirmedApplier =
        new CheckpointBackupConfirmedApplier(
            checkpointState, checkpointMetadataState, backupRangeState, trackBackupMetadata);
    checkpointBackupDeletedApplier =
        new CheckpointBackupDeletedApplier(
            checkpointMetadataState, backupRangeState, checkpointState);
    checkpointStateClearedApplier =
        new CheckpointStateClearedApplier(
            checkpointState, checkpointMetadataState, backupRangeState, uploadProgress);

    metadataMirror =
        new BackupMetadataMirror(
            checkpointMetadataState, backupRangeState, () -> ++metadataRevision);

    checkpointCreateProcessor =
        new CheckpointCreateProcessor(
            checkpointState,
            metadataMirror,
            backupManager,
            scalingInProgressSupplier,
            partitionCountSupplier,
            metrics,
            checkpointCreatedEventApplier,
            trackBackupMetadata,
            syncMetadataOnMarker,
            formatGate);

    checkpointConfirmBackupProcessor =
        new CheckpointConfirmBackupProcessor(
            checkpointState,
            metadataMirror,
            backupManager,
            metrics,
            checkpointBackupConfirmedApplier,
            formatGate);

    checkpointDeleteBackupProcessor =
        new CheckpointDeleteBackupProcessor(
            checkpointMetadataState,
            backupRangeState,
            checkpointState,
            backupManager,
            metadataMirror);

    checkpointClearStateProcessor =
        new CheckpointClearStateProcessor(
            metadataMirror, backupManager, checkpointStateClearedApplier);

    // Heal local upload progress left behind by a snapshot installed past a STATE_CLEARED event
    final long lastClearedPosition = checkpointState.getLastClearedPosition();
    if (lastClearedPosition >= 0L) {
      uploadProgress.clearAt(lastClearedPosition);
    }

    final long checkpointId = checkpointState.getLatestCheckpointId();
    final var checkpointType = checkpointState.getLatestCheckpointType();
    if (checkpointId != CheckpointState.NO_CHECKPOINT && checkpointType != null) {
      checkpointListeners.forEach(
          listener -> listener.onNewCheckpointCreated(checkpointId, checkpointType));
      metrics.setCheckpointId(checkpointId, checkpointState.getLatestCheckpointPosition());
    }

    recordProcessorContext.addLifecycleListeners(List.of(this));
  }

  @Override
  public boolean accepts(final ValueType valueType) {
    return valueType == ValueType.CHECKPOINT;
  }

  @Override
  public void replay(final TypedRecord record) {
    if (record.getValueType() != ValueType.CHECKPOINT) {
      // Should never reach here. StreamProcessor must choose the right processor always.
      throw new IllegalArgumentException("Unknown record");
    }
    if (!record.getIntent().isEvent()) {
      throw new IllegalArgumentException(
          "Expected to replay event but got non-event with intent: %s"
              .formatted(record.getIntent()));
    }

    final CheckpointIntent intent = (CheckpointIntent) record.getIntent();
    switch (intent) {
      case CREATED ->
          checkpointCreatedEventApplier.apply(
              (CheckpointRecord) record.getValue(), record.getTimestamp());
      case CONFIRMED_BACKUP ->
          checkpointBackupConfirmedApplier.apply(
              (CheckpointRecord) record.getValue(),
              record.getTimestamp(),
              record.getRecordVersion());
      case DELETED_BACKUP ->
          checkpointBackupDeletedApplier.apply((CheckpointRecord) record.getValue());
      case STATE_CLEARED ->
          // The leader recorded the CLEAR_STATE command position, which is this event's source
          checkpointStateClearedApplier.apply(
              record.getSourceRecordPosition() >= 0
                  ? record.getSourceRecordPosition()
                  : record.getPosition());
      case IGNORED -> {}
      default ->
          throw new IllegalStateException(
              "Unknown checkpoint intent: %s".formatted(record.getIntent()));
    }
  }

  @Override
  public ProcessingResult process(
      final TypedRecord record, final ProcessingResultBuilder resultBuilder) {
    if (record.getValueType() != ValueType.CHECKPOINT) {
      throw new IllegalArgumentException(
          "Unknown value type %s for record %s".formatted(record.getValueType(), record));
    }

    if (!(record.getIntent() instanceof final CheckpointIntent checkpointIntent)) {
      throw new IllegalArgumentException(
          "Unknown checkpoint intent %s".formatted(record.getIntent()));
    }

    return switch (checkpointIntent) {
      case CheckpointIntent.CREATE -> checkpointCreateProcessor.process(record, resultBuilder);
      case CheckpointIntent.CONFIRM_BACKUP ->
          checkpointConfirmBackupProcessor.process(record, resultBuilder);
      case CheckpointIntent.DELETE_BACKUP ->
          checkpointDeleteBackupProcessor.process(record, resultBuilder);
      case CheckpointIntent.CLEAR_STATE ->
          checkpointClearStateProcessor.process(record, resultBuilder);
      default ->
          throw new IllegalArgumentException(
              "Unknown checkpoint intent %s".formatted(record.getIntent()));
    };
  }

  @Override
  public ProcessingResult onProcessingError(
      final Throwable processingException,
      final TypedRecord record,
      final ProcessingResultBuilder processingResultBuilder) {
    LOG.error("Could not process checkpoint record {}.", record.getValue(), processingException);
    // the transaction was rolled back, so the mirror may hold changes the state no longer has
    if (metadataMirror != null) {
      metadataMirror.invalidate();
    }
    // There is no correct way to handle this error. If processing checkpoint create failed, and we
    // continue with processing, it can violate the consistency guarantees provided by the
    // checkpointing algorithm. The only way to guarantee correctness is preventing StreamProcessor
    // from making progress.
    throw new RuntimeException(processingException);
  }

  /**
   * Registers a listener. If a checkpoint exists, then the listener will be immediately notified
   * with the current checkpointId.
   *
   * @param checkpointListener
   */
  public void addCheckpointListener(final CheckpointListener checkpointListener) {
    checkpointListeners.add(checkpointListener);
    // Can read the checkpoint only after init() is called.
    if (executor != null) {
      executor.runDelayed(
          Duration.ZERO,
          () -> {
            final var state = requireNonNull(checkpointState);
            final var checkpointId = state.getLatestCheckpointId();
            final var checkpointType = state.getLatestCheckpointType();
            if (checkpointId != CheckpointState.NO_CHECKPOINT && checkpointType != null) {
              checkpointListener.onNewCheckpointCreated(checkpointId, checkpointType);
            }
          });
    }
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    // After a leader change, the new leader will not continue taking the backup initiated by
    // previous leader. So mark them as failed, so that the users do not wait forever for it to be
    // completed.
    final var state = requireNonNull(checkpointState);
    backupManager.failInProgressBackup(state.getLatestCheckpointId());
    // The recovered state is committed, so it is the first snapshot a manual sync can write.
    final var metadata = requireNonNull(metadataMirror).reload();
    // Only recorded, not written: after an in-place restore into the same store, writing at once
    // would replace metadata.json before the operator verified or finished the recovery (until
    // #71721 history forks and #73305 fencing). The next backup, marker, or manual sync writes it.
    backupManager.recordMetadata(metadata);
  }
}

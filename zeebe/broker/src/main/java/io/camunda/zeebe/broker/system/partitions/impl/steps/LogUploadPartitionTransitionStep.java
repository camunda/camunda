/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.metrics.MeteredObjectStore;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.broker.backup.upload.LogUploadService;
import io.camunda.zeebe.broker.backup.upload.RaftJournalReaderAdapter;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Installs a one-shot {@link LogUploadService} actor on partition leadership when {@code
 * log-upload-interval} is configured and a {@link BackupStore} is active. Without {@code
 * log-upload-interval} (the default), it never touches the object store, so no {@code .seg} or
 * history manifest objects are written.
 *
 * <p>Ordered after {@link BackupStoreTransitionStep}, {@link UploadProgressTransitionStep}, and
 * {@link BackupServiceTransitionStep} so leader startup has store, progress replication, and backup
 * state ready, and step-down tears down and drains {@link LogUploadService} before closing the
 * scoped backup store.
 */
public final class LogUploadPartitionTransitionStep implements PartitionTransitionStep {

  static final String SCRATCH_DIR_NAME = "backup-upload-scratch";
  static final Tags METRIC_TAGS = Tags.of("component", "log-uploader");

  private static final Logger LOG = LoggerFactory.getLogger(LogUploadPartitionTransitionStep.class);

  private final BackupReadRateLimiter readRateLimiter;

  public LogUploadPartitionTransitionStep(final BackupReadRateLimiter readRateLimiter) {
    this.readRateLimiter = Objects.requireNonNull(readRateLimiter, "readRateLimiter");
  }

  @Override
  public void onNewRaftRole(final PartitionTransitionContext context, final Role newRole) {
    final var service = context.getLogUploadService();
    if (service != null) {
      service.cancelInFlight();
    }
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var service = context.getLogUploadService();
    if (service != null) {
      context.setLogUploadService(null);
      return service.closeAsync();
    }
    return CompletableActorFuture.completed(null);
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var logUploadInterval =
        context.getBrokerCfg().getData().getBackup().getLogUploadInterval();
    final BackupStore backupStore = context.getBackupStore();
    if (logUploadInterval == null || targetRole != Role.LEADER || backupStore == null) {
      return CompletableActorFuture.completed(null);
    }

    final BackupCompressor compressor = context.getBackupCompressor();
    if (compressor == null) {
      return CompletableActorFuture.completedExceptionally(
          new IllegalStateException(
              "BackupCompressor must be configured when log-upload-interval is set"));
    }

    final var meterRegistry = context.getPartitionTransitionMeterRegistry();
    final LayeredObjectStore objectStore;
    try {
      objectStore = LayeredObjectStore.open(backupStore, meterRegistry, context.getOpenTelemetry());
    } catch (final UnsupportedOperationException e) {
      LOG.warn(
          "Skipping continuous log uploader on partition {}: backup store does not expose an ObjectStore",
          context.getPartitionId(),
          e);
      return CompletableActorFuture.completed(null);
    }
    final var meteredStore = objectStore.metrics();

    final Path scratchDirectory =
        context.getRaftPartition().dataDirectory().toPath().resolve(SCRATCH_DIR_NAME);
    cleanStaleScratchFiles(scratchDirectory);

    final Supplier<Optional<String>> clusterIdSupplier =
        () -> {
          final var configService = context.getClusterConfigurationService();
          if (configService == null) {
            return Optional.empty();
          }
          return configService.getCurrentClusterConfiguration().clusterId();
        };
    final var historySupplier =
        new DeterministicHistorySupplier(clusterIdSupplier, context.partitionId().group());

    final Supplier<JournalReader> readerSupplier =
        () ->
            new RaftJournalReaderAdapter(
                context.getRaftPartition().getServer().openReader(), readRateLimiter);

    final long initialBackupPosition = readInitialBackupPosition(context);
    final LongSupplier initialStartIndexSupplier =
        () -> resolveInitialStartIndex(initialBackupPosition, readerSupplier);

    final var metrics = new LogUploadMetrics(meterRegistry, InstantSource.system());
    final var progressBroadcaster = context.getUploadProgressBroadcaster();
    final var uploader =
        new LogUploader(
            context.getPartitionId(),
            objectStore.store(),
            readerSupplier,
            context.getUploadProgress(),
            ignored -> progressBroadcaster.broadcastCurrent(),
            historySupplier,
            initialStartIndexSupplier,
            compressor,
            scratchDirectory,
            metrics,
            LogUploader.Options.DEFAULT);

    final var service =
        new LogUploadService(
            context.getPartitionId(),
            uploader,
            metrics,
            logUploadInterval,
            () -> context.getRaftPartition().getServer().getCommitIndex(),
            meteredStore);

    final var submitted =
        context.getActorSchedulingService().submitActor(service, SchedulingHints.ioBound());
    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();
    submitted.onComplete(
        (ignored, err) -> {
          if (err != null) {
            closeQuietly(meteredStore);
            installed.completeExceptionally(err);
          } else {
            context.setLogUploadService(service);
            installed.complete(null);
          }
        });
    return installed;
  }

  @Override
  public String getName() {
    return "LogUploader";
  }

  private static long readInitialBackupPosition(final PartitionTransitionContext context) {
    final var zeebeDb = context.getZeebeDb();
    if (zeebeDb == null) {
      return -1L;
    }
    try {
      final var checkpointState = new DbCheckpointState(zeebeDb, zeebeDb.createContext());
      return checkpointState.getLatestBackupPosition();
    } catch (final RuntimeException e) {
      LOG.warn(
          "Failed to read latest backup position on partition {}; starting log upload from journal head",
          context.getPartitionId(),
          e);
      return -1L;
    }
  }

  static long resolveInitialStartIndex(
      final long initialBackupPosition, final Supplier<JournalReader> readerSupplier) {
    if (initialBackupPosition <= 0L) {
      return 0L;
    }
    try (final JournalReader reader = readerSupplier.get()) {
      final long journalFirstIndex = reader.seekToFirst();
      reader.seekToAsqn(initialBackupPosition);
      // Verify that a retained application entry actually covers initialBackupPosition.
      // seekToAsqn() falls back to journalFirstIndex when no retained entry has ASQN <= target;
      // treating that fallback as contiguous would silently drop records after the backup.
      while (reader.hasNext()) {
        final var record = reader.next();
        final long asqn = record.asqn();
        if (asqn < 0L) {
          continue;
        }
        if (asqn <= initialBackupPosition) {
          return record.index();
        }
        // First retained application entry already starts past initialBackupPosition -> compacted.
        return journalFirstIndex > 1L ? journalFirstIndex - 1L : 0L;
      }
      // Empty journal or only non-application entries remain; if already compacted past index 1,
      // signal a pre-head start index so LogUploader flags a gap unless upload progress or store
      // segments already cover past journalFirstIndex.
      return journalFirstIndex > 1L ? journalFirstIndex - 1L : 0L;
    }
  }

  private static void cleanStaleScratchFiles(final Path scratchDirectory) {
    if (!Files.isDirectory(scratchDirectory)) {
      return;
    }
    try (final var entries = Files.list(scratchDirectory)) {
      entries
          .filter(Files::isRegularFile)
          .filter(
              p -> {
                final String name = p.getFileName().toString();
                return name.startsWith(LogUploader.STAGING_FILE_PREFIX)
                    && name.endsWith(LogUploader.STAGING_FILE_SUFFIX);
              })
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (final IOException e) {
                  LOG.debug("Failed to delete stale backup scratch file {}", p, e);
                }
              });
    } catch (final IOException e) {
      LOG.debug("Failed to scan stale backup scratch directory {}", scratchDirectory, e);
    }
  }

  private static void closeQuietly(final MeteredObjectStore store) {
    try {
      store.close();
    } catch (final RuntimeException e) {
      LOG.debug("Failed to close MeteredObjectStore after failed actor startup", e);
    }
  }

  /**
   * The partition's view of the shared object store for log uploads: {@link MeteredObjectStore} and
   * {@link TracingObjectStore} are placed inside the store's own concurrency limiting via {@link
   * BackupStore#objectStore(io.camunda.zeebe.backup.api.ObjectStoreLayer)}, so metrics measure
   * backend latency without permit wait. {@link #metrics()} only owns the partition's meters;
   * closing it never closes the store shared by the physical tenant.
   */
  record LayeredObjectStore(ObjectStore store, MeteredObjectStore metrics) {

    static LayeredObjectStore open(
        final BackupStore backupStore,
        final MeterRegistry meterRegistry,
        final OpenTelemetry openTelemetry) {
      final var metered = new AtomicReference<MeteredObjectStore>();
      final ObjectStore store =
          backupStore.objectStore(
              raw -> {
                final var meteredStore = new MeteredObjectStore(raw, meterRegistry, METRIC_TAGS);
                metered.set(meteredStore);
                return new TracingObjectStore(meteredStore, openTelemetry);
              });
      return new LayeredObjectStore(
          store,
          Objects.requireNonNull(metered.get(), "Expected the backup store to apply the layer"));
    }
  }
}

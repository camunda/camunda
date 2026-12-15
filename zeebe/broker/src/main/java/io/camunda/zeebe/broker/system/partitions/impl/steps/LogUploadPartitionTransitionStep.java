/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.metrics.MeteredObjectStore;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.broker.backup.upload.ClusterHistorySupplier;
import io.camunda.zeebe.broker.backup.upload.LogUploadService;
import io.camunda.zeebe.broker.backup.upload.RaftJournalReaderAdapter;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Installs a one-shot {@link LogUploadService} actor on partition leadership when {@code
 * log-upload-interval} is configured and a {@link BackupStore} is active. Without {@code
 * log-upload-interval} (the default), it never touches the object store, so no {@code .seg} or
 * history manifest objects are written. With it, the object store is only opened by the first
 * upload, so a backup store that is unavailable never fails the transition to leader.
 *
 * <p>Ordered after {@link BackupStoreTransitionStep} and {@link UploadProgressTransitionStep} so
 * leader startup has store and progress replication ready, and step-down tears down and drains
 * {@link LogUploadService} before closing the scoped backup store. Ordered before {@link
 * BackupServiceTransitionStep}, so the uploader already runs when the backup service starts taking
 * backups on the leader.
 *
 * <p>Every transition, whatever the role, deletes the staging files a previous process left in the
 * scratch directory, e.g. after crashing while uploading. It runs off the partition actor so a slow
 * disk never delays a transition, and only deletes files last modified before this step was
 * created, so it never races with the staging of an uploader this step installed.
 */
public final class LogUploadPartitionTransitionStep implements PartitionTransitionStep {

  static final String SCRATCH_DIR_NAME = "backup-upload-scratch";
  static final Tags METRIC_TAGS = Tags.of("component", "log-uploader");

  private static final Logger LOG = LoggerFactory.getLogger(LogUploadPartitionTransitionStep.class);

  private final BackupReadRateLimiter readRateLimiter;
  private final UnaryOperator<Duration> initialTickDelay;
  private final Executor scratchCleanupExecutor;
  // Margin avoids treating a freshly created staging file as stale when filesystem mtimes use a
  // coarser clock than Instant.now() (e.g. Linux CLOCK_REALTIME_COARSE vs CLOCK_REALTIME).
  private final Instant scratchFilesStaleBefore = Instant.now().minusSeconds(1);

  public LogUploadPartitionTransitionStep(final BackupReadRateLimiter readRateLimiter) {
    this(
        readRateLimiter,
        LogUploadService.INITIAL_JITTER,
        cleanup -> Thread.ofVirtual().name("zeebe-backup-scratch-cleanup").start(cleanup));
  }

  /**
   * @param initialTickDelay maps the upload interval to the delay before the first periodic upload
   * @param scratchCleanupExecutor runs the stale scratch file cleanup off the partition actor
   */
  LogUploadPartitionTransitionStep(
      final BackupReadRateLimiter readRateLimiter,
      final UnaryOperator<Duration> initialTickDelay,
      final Executor scratchCleanupExecutor) {
    this.readRateLimiter = Objects.requireNonNull(readRateLimiter, "readRateLimiter");
    this.initialTickDelay = Objects.requireNonNull(initialTickDelay, "initialTickDelay");
    this.scratchCleanupExecutor =
        Objects.requireNonNull(scratchCleanupExecutor, "scratchCleanupExecutor");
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
    final Path scratchDirectory =
        context.getRaftPartition().dataDirectory().toPath().resolve(SCRATCH_DIR_NAME);
    scratchCleanupExecutor.execute(
        () -> cleanStaleScratchFiles(scratchDirectory, scratchFilesStaleBefore));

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
    final var openTelemetry = context.getOpenTelemetry();
    final var objectStore =
        new LazyLayeredObjectStore(
            context.getPartitionId(),
            () -> LayeredObjectStore.open(backupStore, meterRegistry, openTelemetry));

    final var historySupplier =
        ClusterHistorySupplier.of(
            context::getClusterConfigurationService, context.partitionId().group());

    final Supplier<JournalReader> readerSupplier =
        () ->
            new RaftJournalReaderAdapter(
                context.getRaftPartition().getServer().openReader(), readRateLimiter);

    final var initialStart = initialUploadStart(context, backupStore, readerSupplier);

    final var metrics = new LogUploadMetrics(meterRegistry, InstantSource.system());
    final var progressBroadcaster = context.getUploadProgressBroadcaster();
    final var uploader =
        new LogUploader(
            context.getPartitionId(),
            objectStore,
            readerSupplier,
            context.getUploadProgress(),
            ignored -> progressBroadcaster.broadcastCurrent(),
            historySupplier,
            initialStart,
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
            initialTickDelay,
            objectStore);

    final var submitted =
        context.getActorSchedulingService().submitActor(service, SchedulingHints.ioBound());
    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();
    submitted.onComplete(
        (ignored, err) -> {
          if (err != null) {
            metrics.close();
            closeQuietly(objectStore);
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

  static Supplier<LogUploader.InitialUploadStart> initialUploadStart(
      final PartitionTransitionContext context,
      final BackupStore backupStore,
      final Supplier<JournalReader> readerSupplier) {
    final ZeebeDb<ZbColumnFamilies> zeebeDb = context.getZeebeDb();
    if (zeebeDb == null) {
      return () -> LogUploader.InitialUploadStart.FROM_HEAD;
    }
    final var latest = new LatestBackupPosition(zeebeDb);
    final int partitionId = context.getPartitionId();
    return new InitialUploadStartIndex(
        latest,
        position -> latest.isStored(backupStore, partitionId, position),
        latestSnapshotIndex(context),
        readerSupplier);
  }

  /** Reads the latest snapshot's index without going through the snapshot store's actor. */
  private static LongSupplier latestSnapshotIndex(final PartitionTransitionContext context) {
    final var snapshotStore = context.getPersistedSnapshotStore();
    if (snapshotStore == null) {
      return () -> 0L;
    }
    return () -> snapshotStore.getLatestSnapshot().map(PersistedSnapshot::getIndex).orElse(0L);
  }

  private static void cleanStaleScratchFiles(
      final Path scratchDirectory, final Instant staleBefore) {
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
                    && name.endsWith(LogUploader.STAGING_FILE_SUFFIX)
                    && lastModifiedBefore(p, staleBefore);
              })
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (final IOException e) {
                  LOG.debug("Failed to delete stale backup scratch file {}", p, e);
                }
              });
    } catch (final IOException | UncheckedIOException e) {
      LOG.debug("Failed to scan stale backup scratch directory {}", scratchDirectory, e);
    }
  }

  private static boolean lastModifiedBefore(final Path file, final Instant instant) {
    try {
      return Files.getLastModifiedTime(file).toInstant().isBefore(instant);
    } catch (final IOException e) {
      LOG.debug("Failed to read the modification time of backup scratch file {}", file, e);
      return false;
    }
  }

  private static void closeQuietly(final LazyLayeredObjectStore store) {
    try {
      store.close();
    } catch (final RuntimeException e) {
      LOG.debug("Failed to close the log upload object store after failed actor startup", e);
    }
  }

  /**
   * Reads the latest backup's checkpoint position on every call, so a failed read is retried. All
   * reads share one transaction context, created by the first read: a context holds native RocksDB
   * resources until the database closes, so one per read would leak them on every upload run. The
   * enclosing InitialUploadStartIndex serializes reads of the non-thread-safe context.
   */
  static final class LatestBackupPosition implements LongSupplier {
    private final ZeebeDb<ZbColumnFamilies> zeebeDb;
    private @Nullable DbCheckpointState checkpointState;

    LatestBackupPosition(final ZeebeDb<ZbColumnFamilies> zeebeDb) {
      this.zeebeDb = zeebeDb;
    }

    @Override
    public long getAsLong() {
      return state().getLatestBackupPosition();
    }

    // Run on the upload worker once per new checkpoint, never on a compaction or actor thread.
    private boolean isStored(final BackupStore store, final int partitionId, final long position) {
      final long id = state().getLatestBackupId();
      if (id < 0) {
        return false;
      }
      final var wildcard =
          new BackupIdentifierWildcardImpl(
              Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(id));
      try {
        return store.list(wildcard).get().stream()
            .anyMatch(
                status ->
                    status.statusCode() == BackupStatusCode.COMPLETED
                        && status
                            .descriptor()
                            .filter(d -> d.checkpointPosition() == position)
                            .isPresent());
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted verifying the latest backup", e);
      } catch (final ExecutionException e) {
        throw new IllegalStateException("Failed to verify the latest backup", e.getCause());
      }
    }

    private DbCheckpointState state() {
      var state = checkpointState;
      if (state == null) {
        state = new DbCheckpointState(zeebeDb, zeebeDb.createContext());
        checkpointState = state;
      }
      return state;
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

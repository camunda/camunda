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
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploadMetrics;
import io.camunda.zeebe.backup.upload.SnapshotUploadPolicy;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Installs a one-shot {@link LogUploadService} actor on partition leadership when {@code
 * log-upload-interval} is configured and a {@link BackupStore} is active, together with a
 * background {@link SnapshotUploader} listening for new local snapshots. Without {@code
 * log-upload-interval} (the default), it never touches the object store, so no {@code .seg},
 * history manifest, or snapshot objects are written. With it, the log upload object store is only
 * opened by the first upload, so an unavailable backup store fails that upload instead of the
 * transition to leader. The snapshot uploader opens its object store view during the transition,
 * because its {@link SnapshotArchive} coordinates uploads on the underlying store, and is skipped
 * if the backup store does not expose an object store.
 *
 * <p>Snapshot uploads run on a per-partition virtual-thread-per-task executor. Resource bound per
 * broker: at most one active snapshot upload thread per led partition ({@link SnapshotUploader}'s
 * single-flight drain loop never submits a second drain while one runs), each holding at most one
 * permit of the store's shared {@code ConcurrencyLimitingObjectStore} while it does I/O, so
 * concurrent snapshot requests are {@code min(ledPartitions, storePermits)}. RocksDB {@code .sst}
 * files are uploaded verbatim, so snapshot uploads never use the {@link BackupCompressor}.
 *
 * <p>Ordered after {@link BackupStoreTransitionStep} and {@link UploadProgressTransitionStep} so
 * leader startup has store and progress replication ready, and step-down tears down and drains
 * {@link LogUploadService} before closing the scoped backup store. Ordered before {@link
 * BackupServiceTransitionStep}, so the uploader already runs when the backup service starts taking
 * backups on the leader.
 */
public final class LogUploadPartitionTransitionStep implements PartitionTransitionStep {

  static final String SCRATCH_DIR_NAME = "backup-upload-scratch";
  static final Tags METRIC_TAGS = Tags.of("component", "log-uploader");
  static final Tags SNAPSHOT_METRIC_TAGS = Tags.of("component", "snapshot-uploader");

  private static final Logger LOG = LoggerFactory.getLogger(LogUploadPartitionTransitionStep.class);

  private final BackupReadRateLimiter readRateLimiter;
  private final UnaryOperator<Duration> initialTickDelay;

  public LogUploadPartitionTransitionStep(final BackupReadRateLimiter readRateLimiter) {
    this(readRateLimiter, LogUploadService.INITIAL_JITTER);
  }

  /**
   * @param initialTickDelay maps the upload interval to the delay before the first periodic upload
   */
  LogUploadPartitionTransitionStep(
      final BackupReadRateLimiter readRateLimiter, final UnaryOperator<Duration> initialTickDelay) {
    this.readRateLimiter = Objects.requireNonNull(readRateLimiter, "readRateLimiter");
    this.initialTickDelay = Objects.requireNonNull(initialTickDelay, "initialTickDelay");
  }

  @Override
  public void onNewRaftRole(final PartitionTransitionContext context, final Role newRole) {
    final var service = context.getLogUploadService();
    if (service != null) {
      service.cancelInFlight();
    }
    final var snapshotUploader = context.getSnapshotUploader();
    if (snapshotUploader != null) {
      snapshotUploader.closeAsync();
    }
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var service = context.getLogUploadService();
    final var snapshotUploader = context.getSnapshotUploader();
    context.setLogUploadService(null);
    context.setSnapshotUploader(null);

    final CompletableFuture<Void> snapshotClosed;
    if (snapshotUploader != null) {
      final var snapshotStore = context.getPersistedSnapshotStore();
      if (snapshotStore != null) {
        snapshotStore.removeSnapshotListener(snapshotUploader);
      }
      snapshotClosed = snapshotUploader.closeAsync();
    } else {
      snapshotClosed = CompletableFuture.completedFuture(null);
    }

    if (service == null && snapshotUploader == null) {
      return CompletableActorFuture.completed(null);
    }

    final ActorFuture<Void> serviceClosed =
        service != null ? service.closeAsync() : CompletableActorFuture.completed(null);
    final ActorFuture<Void> allClosed = context.getConcurrencyControl().createFuture();
    serviceClosed.onComplete(
        (ignored, serviceErr) ->
            snapshotClosed.whenCompleteAsync(
                (ignoredSnap, snapErr) -> {
                  if (serviceErr != null) {
                    allClosed.completeExceptionally(serviceErr);
                  } else if (snapErr != null) {
                    allClosed.completeExceptionally(snapErr);
                  } else {
                    allClosed.complete(null);
                  }
                },
                context.getConcurrencyControl()));
    return allClosed;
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
    final var openTelemetry = context.getOpenTelemetry();
    final var objectStore =
        new LazyLayeredObjectStore(
            context.getPartitionId(),
            () -> LayeredObjectStore.open(backupStore, meterRegistry, openTelemetry, METRIC_TAGS));

    final Path scratchDirectory =
        context.getRaftPartition().dataDirectory().toPath().resolve(SCRATCH_DIR_NAME);
    cleanStaleScratchFiles(scratchDirectory);

    final var historySupplier =
        ClusterHistorySupplier.of(
            context::getClusterConfigurationService, context.partitionId().group());

    final Supplier<JournalReader> readerSupplier =
        () ->
            new RaftJournalReaderAdapter(
                context.getRaftPartition().getServer().openReader(), readRateLimiter);

    final var initialStart =
        new InitialUploadStartIndex(
            latestBackupPosition(context), latestSnapshotIndex(context), readerSupplier);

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

    final var snapshotStore = context.getPersistedSnapshotStore();
    final SnapshotUploader snapshotUploader =
        snapshotStore != null
            ? createSnapshotUploader(context, backupStore, meterRegistry, historySupplier)
            : null;

    final var submitted =
        context.getActorSchedulingService().submitActor(service, SchedulingHints.ioBound());
    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();
    submitted.onComplete(
        (ignored, err) -> {
          if (err != null) {
            metrics.close();
            closeQuietly(objectStore);
            if (snapshotUploader != null) {
              snapshotUploader.closeAsync();
            }
            installed.completeExceptionally(err);
          } else if (snapshotUploader != null) {
            context.setLogUploadService(service);
            context.setSnapshotUploader(snapshotUploader);
            // Await asynchronous listener registration before querying getLatestSnapshot() so a
            // snapshot persisted concurrently cannot slip between the two calls, and propagate
            // registration failures cleanly.
            final ActorFuture<Boolean> registered;
            try {
              registered =
                  Objects.requireNonNull(
                      snapshotStore.addSnapshotListener(snapshotUploader),
                      "addSnapshotListener returned null future");
            } catch (final Throwable t) {
              closeThenFail(context, service, snapshotUploader, installed, t);
              return;
            }
            registered.onComplete(
                (added, listenerErr) -> {
                  if (listenerErr != null) {
                    closeThenFail(context, service, snapshotUploader, installed, listenerErr);
                  } else {
                    snapshotStore.getLatestSnapshot().ifPresent(snapshotUploader::onNewSnapshot);
                    installed.complete(null);
                  }
                },
                context.getConcurrencyControl());
          } else {
            context.setLogUploadService(service);
            installed.complete(null);
          }
        });
    return installed;
  }

  /**
   * Fails the installation only once the already started uploaders closed, so neither keeps
   * uploading into the teardown that follows a failed transition.
   */
  private static void closeThenFail(
      final PartitionTransitionContext context,
      final LogUploadService service,
      final SnapshotUploader snapshotUploader,
      final ActorFuture<Void> installed,
      final Throwable error) {
    context.setLogUploadService(null);
    context.setSnapshotUploader(null);
    final var concurrencyControl = context.getConcurrencyControl();
    final CompletableFuture<Void> snapshotUploaderClosed = snapshotUploader.closeAsync();
    // Explicit executor: this may run on the closing service's own actor, which would drop a
    // callback bound to it.
    service
        .closeAsync()
        .onComplete(
            (ignored, serviceError) ->
                snapshotUploaderClosed.whenCompleteAsync(
                    (ignoredSnapshot, snapshotError) -> installed.completeExceptionally(error),
                    concurrencyControl),
            concurrencyControl);
  }

  @Override
  public String getName() {
    return "LogUploader";
  }

  /**
   * Builds the partition's background snapshot uploader on its own {@link LayeredObjectStore} (so
   * snapshot I/O is metered and traced inside the store's concurrency limit, tagged separately from
   * log uploads) and its own virtual-thread-per-task executor. Closing the uploader shuts the
   * executor down and removes only the uploader's meters; it never closes the shared backup store.
   * Returns {@code null} if the backup store does not expose an object store.
   */
  private static @Nullable SnapshotUploader createSnapshotUploader(
      final PartitionTransitionContext context,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final HistorySupplier historySupplier) {
    final LayeredObjectStore objectStore;
    try {
      objectStore =
          LayeredObjectStore.open(
              backupStore, meterRegistry, context.getOpenTelemetry(), SNAPSHOT_METRIC_TAGS);
    } catch (final UnsupportedOperationException e) {
      LOG.warn(
          "Skipping background snapshot uploads on partition {}: backup store does not expose an ObjectStore",
          context.getPartitionId(),
          e);
      return null;
    }
    final var metrics = new SnapshotUploadMetrics(meterRegistry, InstantSource.system());
    final var executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual()
                .name("zeebe-snapshot-upload-p" + context.getPartitionId() + "-", 0)
                .factory());
    return new SnapshotUploader(
        context.getPartitionId(),
        new SnapshotArchive(objectStore.store(), InstantSource.system()),
        historySupplier,
        BackupFormatGate.alwaysNewLayout(),
        SnapshotUploadPolicy.uploadEverySnapshot(),
        executor,
        InstantSource.system(),
        metrics,
        () -> {
          // shutdown(), not close(): this callback may run on the executor's last worker thread
          executor.shutdown();
          metrics.close();
          closeQuietly(objectStore.metrics());
        });
  }

  private static LongSupplier latestBackupPosition(final PartitionTransitionContext context) {
    final ZeebeDb<ZbColumnFamilies> zeebeDb = context.getZeebeDb();
    if (zeebeDb == null) {
      return () -> -1L;
    }
    return new LatestBackupPosition(zeebeDb);
  }

  /** Reads the latest snapshot's index without going through the snapshot store's actor. */
  private static LongSupplier latestSnapshotIndex(final PartitionTransitionContext context) {
    final var snapshotStore = context.getPersistedSnapshotStore();
    if (snapshotStore == null) {
      return () -> 0L;
    }
    return () -> snapshotStore.getLatestSnapshot().map(PersistedSnapshot::getIndex).orElse(0L);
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

  private static void closeQuietly(final AutoCloseable store) {
    try {
      store.close();
    } catch (final Exception e) {
      LOG.debug("Failed to close an uploader's object store meters", e);
    }
  }

  /**
   * Reads the latest backup's checkpoint position on every call, so a failed read is retried. All
   * reads share one transaction context, created by the first read: a context holds native RocksDB
   * resources until the database closes, so one per read would leak them on every upload run. The
   * context is not thread-safe, so reads are serialized.
   */
  static final class LatestBackupPosition implements LongSupplier {
    private final ZeebeDb<ZbColumnFamilies> zeebeDb;
    private @Nullable DbCheckpointState checkpointState;

    LatestBackupPosition(final ZeebeDb<ZbColumnFamilies> zeebeDb) {
      this.zeebeDb = zeebeDb;
    }

    @Override
    public synchronized long getAsLong() {
      var state = checkpointState;
      if (state == null) {
        state = new DbCheckpointState(zeebeDb, zeebeDb.createContext());
        checkpointState = state;
      }
      return state.getLatestBackupPosition();
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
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
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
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
 * history manifest, or snapshot objects are written. With it, the log and snapshot upload object
 * stores are only opened by their first upload, so an unavailable backup store fails that upload
 * instead of the transition to leader.
 *
 * <p>Snapshot uploads run on a per-partition virtual-thread-per-task executor. Resource bound per
 * broker: at most one background snapshot upload thread per led partition ({@link SnapshotUploader}
 * runs one background upload at a time), plus one per backup that uploads a snapshot on demand,
 * each holding at most one permit of the store's shared {@code ConcurrencyLimitingObjectStore}
 * while it does I/O. RocksDB {@code .sst} files are uploaded verbatim, so snapshot uploads never
 * use the {@link BackupCompressor}.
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

  private static final Logger LOG = LoggerFactory.getLogger(LogUploadPartitionTransitionStep.class);

  private final BackupReadRateLimiter readRateLimiter;
  private final UnaryOperator<Duration> initialTickDelay;
  private final Executor scratchCleanupExecutor;
  // Margin avoids treating a freshly created staging file as stale when filesystem mtimes use a
  // coarser clock than Instant.now() (e.g. Linux CLOCK_REALTIME_COARSE vs CLOCK_REALTIME).
  private final Instant scratchFilesStaleBefore = Instant.now().minusSeconds(1);

  /** The installed snapshot uploads, owned by the partition's transition actor. */
  private @Nullable SnapshotUploads snapshotUploads;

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
    final var snapshotUploader = context.getSnapshotUploader();
    if (snapshotUploader != null) {
      // stops uploading right away; prepareTransition awaits the close and releases resources
      snapshotUploader.closeAsync();
    }
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var service = context.getLogUploadService();
    final var uploads = snapshotUploads;
    context.setLogUploadService(null);
    context.setSnapshotUploader(null);
    snapshotUploads = null;
    if (service == null && uploads == null) {
      return CompletableActorFuture.completed(null);
    }

    final CompletableFuture<Void> snapshotClosed =
        uploads != null ? uploads.closeAsync() : CompletableFuture.completedFuture(null);
    final ActorFuture<Void> serviceClosed =
        service != null ? service.closeAsync() : CompletableActorFuture.completed(null);
    final var concurrencyControl = context.getConcurrencyControl();
    final ActorFuture<Void> allClosed = concurrencyControl.createFuture();
    serviceClosed.onComplete(
        (ignored, serviceError) ->
            snapshotClosed.whenCompleteAsync(
                (ignoredSnapshot, snapshotError) -> {
                  if (serviceError != null) {
                    allClosed.completeExceptionally(serviceError);
                  } else if (snapshotError != null) {
                    allClosed.completeExceptionally(snapshotError);
                  } else {
                    allClosed.complete(null);
                  }
                },
                concurrencyControl),
        concurrencyControl);
    return allClosed;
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
    final var partition = context.partitionId();
    final var objectStore =
        new LazyLayeredObjectStore(
            context.getPartitionId(),
            () ->
                LayeredObjectStore.open(
                    backupStore, meterRegistry, openTelemetry, partition, "log-uploader"));

    final var historySupplier =
        ClusterHistorySupplier.of(context::getClusterConfigurationService, partition.group());

    final Supplier<JournalReader> readerSupplier =
        () ->
            new RaftJournalReaderAdapter(
                context.getRaftPartition().getServer().openReader(), readRateLimiter);

    final var initialStart =
        new InitialUploadStartIndex(
            latestBackupPosition(context, backupStore, historySupplier),
            latestSnapshotIndex(context),
            readerSupplier);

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
            LogUploader.Options.DEFAULT,
            openTelemetry);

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
    final @Nullable SnapshotUploads uploads =
        snapshotStore != null
            ? createSnapshotUploads(context, backupStore, meterRegistry, historySupplier)
            : null;

    final var submitted =
        context.getActorSchedulingService().submitActor(service, SchedulingHints.ioBound());
    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();
    submitted.onComplete(
        (ignored, err) -> {
          if (err != null) {
            metrics.close();
            closeQuietly(objectStore);
            if (uploads != null) {
              uploads.closeAsync();
            }
            installed.completeExceptionally(err);
          } else if (uploads != null) {
            context.setLogUploadService(service);
            context.setSnapshotUploader(uploads.uploader());
            snapshotUploads = uploads;
            startSnapshotUploads(context, service, uploads, snapshotStore, installed);
          } else {
            context.setLogUploadService(service);
            installed.complete(null);
          }
        });
    return installed;
  }

  private void startSnapshotUploads(
      final PartitionTransitionContext context,
      final LogUploadService service,
      final SnapshotUploads uploads,
      final PersistedSnapshotStore snapshotStore,
      final ActorFuture<Void> installed) {
    final CompletableFuture<Void> started;
    try {
      started = uploads.uploader().start(snapshotStore);
    } catch (final RuntimeException e) {
      closeThenFail(context, service, uploads, installed, e);
      return;
    }
    started.whenCompleteAsync(
        (ignored, error) -> {
          if (error != null) {
            closeThenFail(context, service, uploads, installed, error);
          } else {
            installed.complete(null);
          }
        },
        context.getConcurrencyControl());
  }

  /**
   * Fails the installation only once the already started uploaders closed, so neither keeps
   * uploading into the teardown that follows a failed transition.
   */
  private void closeThenFail(
      final PartitionTransitionContext context,
      final LogUploadService service,
      final SnapshotUploads uploads,
      final ActorFuture<Void> installed,
      final Throwable error) {
    context.setLogUploadService(null);
    context.setSnapshotUploader(null);
    snapshotUploads = null;
    final var concurrencyControl = context.getConcurrencyControl();
    final CompletableFuture<Void> snapshotUploadsClosed = uploads.closeAsync();
    // Explicit executor: this may run on the closing service's own actor, which would drop a
    // callback bound to it.
    service
        .closeAsync()
        .onComplete(
            (ignored, serviceError) ->
                snapshotUploadsClosed.whenCompleteAsync(
                    (ignoredSnapshot, snapshotError) -> installed.completeExceptionally(error),
                    concurrencyControl),
            concurrencyControl);
  }

  @Override
  public String getName() {
    return "LogUploader";
  }

  /**
   * Builds the partition's background snapshot uploader on its own lazily opened {@link
   * LayeredObjectStore}, so snapshot I/O is metered and traced inside the store's concurrency limit
   * and tagged separately from log uploads, and on its own virtual-thread-per-task executor.
   */
  private static SnapshotUploads createSnapshotUploads(
      final PartitionTransitionContext context,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final HistorySupplier historySupplier) {
    final var openTelemetry = context.getOpenTelemetry();
    final var partition = context.partitionId();
    final var objectStore =
        new LazyLayeredObjectStore(
            context.getPartitionId(),
            () ->
                LayeredObjectStore.open(
                    backupStore, meterRegistry, openTelemetry, partition, "snapshot-uploader"));
    final var metrics = new SnapshotUploadMetrics(meterRegistry, InstantSource.system());
    final var executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual()
                .name("zeebe-snapshot-upload-p" + context.getPartitionId() + "-", 0)
                .factory());
    final var uploader =
        new SnapshotUploader(
            context.getPartitionId(),
            new SnapshotArchive(objectStore, InstantSource.system()),
            historySupplier,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            executor,
            InstantSource.system(),
            metrics);
    return new SnapshotUploads(uploader, executor, metrics, objectStore);
  }

  private static LongSupplier latestBackupPosition(
      final PartitionTransitionContext context,
      final BackupStore backupStore,
      final HistorySupplier historySupplier) {
    final ZeebeDb<ZbColumnFamilies> zeebeDb = context.getZeebeDb();
    if (zeebeDb == null) {
      return () -> -1L;
    }
    return new LatestBackupPosition(
        zeebeDb, backupStore, context.getPartitionId(), historySupplier);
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
      LOG.debug("Failed to close an uploader's object store meters", e);
    }
  }

  /**
   * A snapshot uploader together with the resources only it uses. The uploader needs its executor
   * until it closed, so they are released only then; closed once.
   */
  private record SnapshotUploads(
      SnapshotUploader uploader,
      ExecutorService executor,
      SnapshotUploadMetrics metrics,
      LazyLayeredObjectStore objectStore) {

    CompletableFuture<Void> closeAsync() {
      return uploader
          .closeAsync()
          .whenComplete(
              (ignored, error) -> {
                // shutdown(), not close(): this may run on the executor's last worker thread
                executor.shutdown();
                metrics.close();
                closeQuietly(objectStore);
              });
    }
  }

  /**
   * Reads the latest backup's checkpoint position on every call, so a failed read is retried. All
   * reads share one transaction context, created by the first read: a context holds native RocksDB
   * resources until the database closes, so one per read would leak them on every upload run. The
   * context is not thread-safe, so reads are serialized.
   */
  static final class LatestBackupPosition implements LongSupplier {
    private static final long MISS_TTL_NANOS = Duration.ofMinutes(1).toNanos();

    private final ZeebeDb<ZbColumnFamilies> zeebeDb;
    private @Nullable DbCheckpointState checkpointState;

    private final BackupStore store;
    private final int partitionId;
    private final HistorySupplier historySupplier;
    private final LongSupplier nanoTime;
    private @Nullable HistoryInfo checkedHistory;
    private long checkedPosition;
    private long confirmedPosition;
    private long lastMissNanos;

    LatestBackupPosition(
        final ZeebeDb<ZbColumnFamilies> zeebeDb,
        final BackupStore store,
        final int partitionId,
        final HistorySupplier historySupplier) {
      this(zeebeDb, store, partitionId, historySupplier, System::nanoTime);
    }

    LatestBackupPosition(
        final ZeebeDb<ZbColumnFamilies> zeebeDb,
        final BackupStore store,
        final int partitionId,
        final HistorySupplier historySupplier,
        final LongSupplier nanoTime) {
      this.nanoTime = nanoTime;
      this.historySupplier = historySupplier;
      this.store = store;
      this.partitionId = partitionId;
      this.zeebeDb = zeebeDb;
    }

    @Override
    public synchronized long getAsLong() {
      var state = checkpointState;
      if (state == null) {
        state = new DbCheckpointState(zeebeDb, zeebeDb.createContext());
        checkpointState = state;
      }
      final long position = state.getLatestBackupPosition();
      if (position <= 0L) {
        return position;
      }
      // RocksDB survives a store switch. A pending replica may complete on a later tick.
      final var history = historySupplier.current().orElseThrow();
      // A missing backup may arrive later, but avoid a LIST per tick on an empty store.
      final boolean missExpired =
          confirmedPosition < 0L && nanoTime.getAsLong() - lastMissNanos >= MISS_TTL_NANOS;
      if (position != checkedPosition || !history.equals(checkedHistory) || missExpired) {
        final var statuses = listCheckpoint(state.getLatestBackupId());
        final boolean present =
            statuses.stream()
                .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
                .flatMap(status -> status.descriptor().stream())
                .anyMatch(
                    descriptor ->
                        descriptor.checkpointPosition() == position
                            && matchesHistory(descriptor, history));
        if (!present) {
          if (statuses.stream()
              .anyMatch(status -> status.statusCode() == BackupStatusCode.IN_PROGRESS)) {
            return -1L;
          }
          lastMissNanos = nanoTime.getAsLong();
        }
        confirmedPosition = present ? position : -1L;
        checkedPosition = position;
        checkedHistory = history;
      }
      return confirmedPosition;
    }

    private static boolean matchesHistory(
        final BackupDescriptor descriptor, final HistoryInfo history) {
      // Legacy backups have no streaming identity.
      if (descriptor.historyId().isEmpty()) {
        return descriptor.clusterId().isEmpty() && descriptor.tenantId().isEmpty();
      }
      return descriptor.historyId().get().equals(history.historyId())
          && descriptor.clusterId().equals(Optional.of(history.clusterId()))
          && descriptor.tenantId().equals(Optional.of(history.tenantId()));
    }

    private List<BackupStatus> listCheckpoint(final long backupId) {
      final var wildcard =
          new BackupIdentifierWildcardImpl(
              Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(backupId));
      final var lookup = store.list(wildcard, ListOptions.all());
      try {
        return lookup.get();
      } catch (final InterruptedException e) {
        lookup.cancel(true);
        Thread.currentThread().interrupt();
        throw new CompletionException(e);
      } catch (final ExecutionException e) {
        throw new CompletionException(e.getCause());
      }
    }
  }
}

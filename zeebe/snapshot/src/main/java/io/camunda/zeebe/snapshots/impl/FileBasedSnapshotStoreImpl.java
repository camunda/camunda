/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.snapshots.impl;

import static io.camunda.zeebe.util.FileUtil.deleteFolder;
import static io.camunda.zeebe.util.FileUtil.ensureDirectoryExists;
import static io.camunda.zeebe.util.Unit.unit;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.ImmutableChecksumsSFV;
import io.camunda.zeebe.snapshots.PersistableSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.SnapshotException;
import io.camunda.zeebe.snapshots.SnapshotException.CorruptedSnapshotException;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotAlreadyExistsException;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotCopyForBootstrapException;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotFileInfoProvider;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.TransientSnapshot;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId.SnapshotParseResult.Invalid;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FileBasedSnapshotStoreImpl {
  public static final int VERSION = 1;
  public static final String SNAPSHOTS_DIRECTORY = "snapshots";
  public static final String METADATA_FILE_NAME = "zeebe.metadata";
  public static final String SNAPSHOTS_BOOTSTRAP_DIRECTORY = "bootstrap-snapshots";
  public static final String CHECKSUM_SUFFIX = ".checksum";

  private static final Logger LOGGER = LoggerFactory.getLogger(FileBasedSnapshotStoreImpl.class);

  private final int brokerId;
  // the root snapshotsDirectory where all snapshots should be stored
  private final Path snapshotsDirectory;
  private final Path bootstrapSnapshotsDirectory;
  // keeps track of all snapshot modification listeners
  private final Set<PersistedSnapshotListener> listeners = new CopyOnWriteArraySet<>();
  private final SnapshotMetrics metrics;
  private final SnapshotFileInfoProvider fileInfoProvider;
  private final ConcurrencyControl actor;

  // Use AtomicReference so that getting latest snapshot doesn't have to go through the actor
  private final AtomicReference<@Nullable FileBasedSnapshot> currentSnapshot =
      new AtomicReference<>();
  private final AtomicReference<@Nullable FileBasedSnapshot> bootstrapSnapshot =
      new AtomicReference<>();

  private final Set<PersistableSnapshot> pendingSnapshots = new HashSet<>();
  private final Set<FileBasedSnapshot> availableSnapshots = new HashSet<>();
  private final CheckpointReservations checkpointReservations = new CheckpointReservations();

  public FileBasedSnapshotStoreImpl(
      final int brokerId,
      final Path root,
      final SnapshotFileInfoProvider fileInfoProvider,
      final ConcurrencyControl actor,
      final SnapshotMetrics metrics) {
    this.brokerId = brokerId;
    this.actor = Objects.requireNonNull(actor);
    this.metrics = Objects.requireNonNull(metrics);
    this.fileInfoProvider = Objects.requireNonNull(fileInfoProvider);

    snapshotsDirectory = root.resolve(SNAPSHOTS_DIRECTORY);
    bootstrapSnapshotsDirectory = root.resolve(SNAPSHOTS_BOOTSTRAP_DIRECTORY);
    try {
      FileUtil.ensureDirectoryExists(snapshotsDirectory);
      FileUtil.ensureDirectoryExists(bootstrapSnapshotsDirectory);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to create snapshot directories", e);
    }
  }

  public void start() {
    deleteLeftoverBootstrapSnapshots();
    setLatestSnapshot(loadLatestSnapshot(snapshotsDirectory));
  }

  /**
   * A bootstrap snapshot is only tracked in memory, so one found on disk at startup was left behind
   * by a previous process (e.g. a crash during or after the copy). It is never reused, and if kept
   * it would block every later {@link #copyForBootstrap}.
   */
  private void deleteLeftoverBootstrapSnapshots() {
    try {
      if (isEmptyDirectory(bootstrapSnapshotsDirectory)) {
        return;
      }
      LOGGER.info("Deleting leftover bootstrap snapshots in {}", bootstrapSnapshotsDirectory);
      FileUtil.deleteFolderContents(bootstrapSnapshotsDirectory);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to delete leftover bootstrap snapshots", e);
    }
  }

  private static boolean isEmptyDirectory(final Path directory) throws IOException {
    try (final var stream = Files.list(directory)) {
      return stream.findAny().isEmpty();
    }
  }

  public void close() {
    LOGGER.debug("Closing snapshot store {}", snapshotsDirectory);
    listeners.clear();
    deleteBootstrapSnapshotsInternal();
  }

  private @Nullable FileBasedSnapshot loadLatestSnapshot(final Path snapshotDirectory) {
    FileBasedSnapshot latestPersistedSnapshot = null;
    try (final var stream = Files.newDirectoryStream(snapshotDirectory, Files::isDirectory)) {
      for (final var path : stream) {
        final var snapshot = collectSnapshot(path);
        if (snapshot != null) {
          if ((latestPersistedSnapshot == null)
              || snapshot.getSnapshotId().compareTo(latestPersistedSnapshot.getSnapshotId()) >= 0) {
            latestPersistedSnapshot = snapshot;
          }
        }
      }
      // Cleanup of the snapshot directory. Older or corrupted snapshots are deleted
      if (latestPersistedSnapshot != null) {
        cleanupSnapshotDirectory(snapshotDirectory, latestPersistedSnapshot);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return latestPersistedSnapshot;
  }

  private void cleanupSnapshotDirectory(
      final Path snapshotDirectory, final FileBasedSnapshot latestPersistedSnapshot)
      throws IOException {
    final var latestChecksumFile = latestPersistedSnapshot.getChecksumPath();
    final var latestDirectory = latestPersistedSnapshot.getDirectory();
    try (final var paths =
        Files.newDirectoryStream(
            snapshotDirectory, p -> !p.equals(latestDirectory) && !p.equals(latestChecksumFile))) {
      LOGGER.debug("Deleting snapshots other than {}", latestPersistedSnapshot.getId());
      paths.forEach(
          p -> {
            try {
              LOGGER.debug("Deleting {}", p);
              FileUtil.deleteFolderIfExists(p);
            } catch (final IOException e) {
              LOGGER.warn("Unable to delete {}", p, e);
            }
          });
    }
  }

  // TODO(npepinpe): using Either here would improve readability and observability, as validation
  //  can have better error messages, and the return type better expresses what we attempt to do,
  //  i.e. either it failed (with an error) or it succeeded
  private @Nullable FileBasedSnapshot collectSnapshot(final Path path) throws IOException {
    final var optionalMeta = FileBasedSnapshotId.ofPath(path);
    if (optionalMeta instanceof Invalid(final var cause)) {
      LOGGER.warn("Failed to parse snapshot id", cause);
      return null;
    }

    final var snapshotId = optionalMeta.getOrThrow();
    final var checksumPath = buildSnapshotsChecksumPath(path, snapshotId);

    if (!Files.exists(checksumPath)) {
      // checksum was not completely/successfully written, we can safely delete it and proceed
      LOGGER.debug(
          "Snapshot {} does not have a checksum file, which most likely indicates a partial write"
              + " (e.g. crash during move), and will be deleted",
          path);
      try {
        deleteFolder(path);
      } catch (final Exception e) {
        // it's fine to ignore failures to delete here, as it would constitute mostly noise
        LOGGER.debug("Failed to delete partial snapshot {}", path, e);
      }

      return null;
    }

    try {
      final var metadataBytes = readMetadataFile(path);
      final var persistedMetadata = FileBasedSnapshotMetadata.decode(metadataBytes);
      final var metadataHasTotalSize = persistedMetadata.totalSizeBytes() != 0;

      final var snapshotInfoResult =
          SnapshotInfos.of(path, fileInfoProvider, !metadataHasTotalSize);

      final var expectedChecksum = SnapshotInfos.read(checksumPath);
      final var actualChecksum = snapshotInfoResult.checksum();
      if (!actualChecksum.sameChecksums(expectedChecksum)) {
        LOGGER.warn(
            "Expected snapshot {} to have checksums {}, but the actual checksums are {}; the snapshot is most likely corrupted. The startup will fail if there is no other valid snapshot and the log has been compacted.",
            path,
            expectedChecksum.getChecksums(),
            actualChecksum.getChecksums());
        return null;
      }

      // Snapshots written before the totalSizeBytes field existed carry metadata but no size, so
      // fall back to the size we just computed from the snapshot's files.
      final SnapshotMetadata metadata;
      if (metadataHasTotalSize) {
        metadata = persistedMetadata;
      } else {
        metadata = persistedMetadata.withTotalSizeBytes(snapshotInfoResult.totalSizeInBytes());
      }

      return new FileBasedSnapshot(
          path,
          checksumPath,
          actualChecksum,
          snapshotId,
          metadata,
          metadataBytes.length,
          this::onSnapshotDeleted,
          this::onLastReservationReleased,
          actor);
    } catch (final Exception e) {
      LOGGER.warn("Could not load snapshot in {}", path, e);
      return null;
    }
  }

  private byte[] readMetadataFile(final Path path) throws IOException {
    final var metadataPath = path.resolve(METADATA_FILE_NAME);
    if (!metadataPath.toFile().exists()) {
      throw new IllegalStateException(
          "Expected snapshot %s to contain a metadata file, but none was found".formatted(path));
    }
    return Files.readAllBytes(metadataPath);
  }

  public boolean hasSnapshotId(final String id) {
    final var optLatestSnapshot = getLatestSnapshot();

    if (optLatestSnapshot.isPresent()) {
      final var snapshot = optLatestSnapshot.get();
      return snapshot.getPath().getFileName().toString().equals(id);
    }
    return false;
  }

  public Optional<PersistedSnapshot> getLatestSnapshot() {
    return Optional.ofNullable(currentSnapshot.get());
  }

  private void setLatestSnapshot(final @Nullable FileBasedSnapshot snapshot) {
    currentSnapshot.set(snapshot);
    if (snapshot != null) {
      availableSnapshots.add(snapshot);
    }
  }

  public ActorFuture<Set<PersistedSnapshot>> getAvailableSnapshots() {
    // Return an immutable copy captured on this actor so callers on other threads can iterate
    // safely even while snapshots are added or purged concurrently.
    return actor.call(() -> Set.copyOf(availableSnapshots));
  }

  public ActorFuture<Optional<String>> reserveLatestSnapshot(final long checkpointId) {
    return actor.call(
        () ->
            availableSnapshots.stream()
                .max(Comparator.comparing(FileBasedSnapshot::getSnapshotId))
                .filter(snapshot -> checkpointReservations.reserve(checkpointId, snapshot))
                .map(FileBasedSnapshot::getId));
  }

  public ActorFuture<Void> reserveSnapshot(final long checkpointId, final String snapshotId) {
    return actor.call(
        () -> {
          final var reserved =
              availableSnapshots.stream()
                  .filter(snapshot -> snapshot.getId().equals(snapshotId))
                  .findFirst()
                  .filter(snapshot -> checkpointReservations.reserve(checkpointId, snapshot));
          if (reserved.isEmpty()) {
            throw new SnapshotNotFoundException(
                "Expected to reserve snapshot %s, but it does not exist".formatted(snapshotId));
          }
          return unit();
        });
  }

  public ActorFuture<Optional<PersistedSnapshot>> getReservedSnapshot(
      final long checkpointId, final String snapshotId) {
    return actor.call(() -> checkpointReservations.get(checkpointId, snapshotId));
  }

  public void releaseReservation(final long checkpointId, final String snapshotId) {
    actor.run(() -> checkpointReservations.release(checkpointId, snapshotId));
  }

  public void releaseAllReservations() {
    actor.run(checkpointReservations::releaseAll);
  }

  public ActorFuture<Long> getCompactionBound() {
    return actor.call(this::compactionBound);
  }

  private long compactionBound() {
    return availableSnapshots.stream()
        .map(PersistedSnapshot::getCompactionBound)
        .min(Long::compareTo)
        .orElse(0L);
  }

  public ActorFuture<Void> abortPendingSnapshots() {
    final CompletableActorFuture<Void> abortFuture = new CompletableActorFuture<>();
    actor.run(
        () -> {
          final var abortedAll = pendingSnapshots.stream().map(PersistableSnapshot::abort).toList();
          actor.runOnCompletion(
              abortedAll,
              error -> {
                if (error == null) {
                  abortFuture.complete(unit());
                } else {
                  abortFuture.completeExceptionally(error);
                }
              });
        });
    return abortFuture;
  }

  public ActorFuture<Boolean> addSnapshotListener(final PersistedSnapshotListener listener) {
    return callOnActor(actor, () -> listeners.add(listener));
  }

  public ActorFuture<Boolean> removeSnapshotListener(final PersistedSnapshotListener listener) {
    return callOnActor(actor, () -> listeners.remove(listener));
  }

  /** Listener and reservation callbacks may already run on the snapshot store actor. */
  static <T extends @Nullable Object> ActorFuture<T> callOnActor(
      final ConcurrencyControl actor, final Supplier<T> action) {
    try {
      return actor.call(action::get);
    } catch (final UnsupportedOperationException e) {
      // ActorControl rejects calls from its own actor; run inline in that case.
      return CompletableActorFuture.completed(action.get());
    }
  }

  public long getCurrentSnapshotIndex() {
    return getLatestSnapshot().map(PersistedSnapshot::getIndex).orElse(0L);
  }

  public ActorFuture<Void> delete() {
    return actor.call(
        () -> {
          currentSnapshot.set(null);

          try {
            LOGGER.debug("DELETE FOLDER {}", snapshotsDirectory);
            deleteFolder(snapshotsDirectory);
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }

          return unit();
        });
  }

  public Path getPath() {
    return snapshotsDirectory;
  }

  public ActorFuture<FileBasedReceivedSnapshot> newReceivedSnapshot(final String snapshotId) {
    final var newSnapshotFuture = new CompletableActorFuture<FileBasedReceivedSnapshot>();
    final var parsedSnapshotId = FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow();

    actor.run(
        () -> {
          final var directory = buildSnapshotDirectory(parsedSnapshotId, false);
          try {
            checkAndCleanupExistingDirectory(snapshotId, parsedSnapshotId, directory);
            createReceivedSnapshot(parsedSnapshotId, directory, newSnapshotFuture);
          } catch (final Exception e) {
            newSnapshotFuture.completeExceptionally(e);
          }
        });
    return newSnapshotFuture;
  }

  private void createReceivedSnapshot(
      final FileBasedSnapshotId parsedSnapshotId,
      final Path directory,
      final CompletableActorFuture<FileBasedReceivedSnapshot> newSnapshotFuture) {
    final var newPendingSnapshot =
        new FileBasedReceivedSnapshot(parsedSnapshotId, directory, this, actor);
    addPendingSnapshot(newPendingSnapshot);
    newSnapshotFuture.complete(newPendingSnapshot);
  }

  private void checkAndCleanupExistingDirectory(
      final String snapshotId, final FileBasedSnapshotId parsedSnapshotId, final Path directory) {
    if (directory.toFile().exists()) {
      if (!buildSnapshotsChecksumPath(directory, parsedSnapshotId).toFile().exists()) {
        try {
          // old pending/incomplete received snapshots which we can delete
          FileUtil.deleteFolderIfExists(directory);
        } catch (final IOException e) {
          throw new IllegalStateException(
              "Expected to delete pending received snapshot, but failed.", e);
        }
      } else {
        // this should not happen
        // this means we persisted a snapshot - marked as valid
        // and now received the same snapshot via replication
        throw new SnapshotAlreadyExistsException(
            String.format(
                "Expected to receive snapshot with id %s, but was already persisted. This shouldn't happen.",
                snapshotId));
      }
    }
  }

  public Either<SnapshotException, TransientSnapshot> newTransientSnapshot(
      final long index,
      final long term,
      final long processedPosition,
      final long exportedPosition,
      final boolean forceSnapshot) {

    final var newSnapshotId =
        new FileBasedSnapshotId(index, term, processedPosition, exportedPosition, brokerId);

    final FileBasedSnapshot currentSnapshot = this.currentSnapshot.get();
    if (!forceSnapshot
        && currentSnapshot != null
        && currentSnapshot.getSnapshotId().compareTo(newSnapshotId) >= 0) {
      final String error =
          String.format(
              "Previous snapshot was taken for the same processed position %d and exported position %d.",
              processedPosition, exportedPosition);
      return Either.left(new SnapshotAlreadyExistsException(error));
    }
    // transient snapshots are first written to a temporary directory and then later moved to the
    // final location once the snapshot checksum is known.
    Path directory;
    do {
      directory =
          snapshotsDirectory.resolve(
              "transient-" + Long.toHexString(ThreadLocalRandom.current().nextLong()));
    } while (Files.exists(directory));
    final var newPendingSnapshot =
        new FileBasedTransientSnapshot(
            newSnapshotId, directory, this, actor, fileInfoProvider, false);
    addPendingSnapshot(newPendingSnapshot);
    return Either.right(newPendingSnapshot);
  }

  private void addPendingSnapshot(final PersistableSnapshot pendingSnapshot) {
    final Runnable action = () -> pendingSnapshots.add(pendingSnapshot);
    actor.run(action);
  }

  void removePendingSnapshot(final PersistableSnapshot pendingSnapshot) {
    pendingSnapshots.remove(pendingSnapshot);
  }

  private void observeSnapshotSize(
      final FileBasedSnapshot persistedSnapshot, final boolean isBootstrap) {
    try (final var contents = Files.newDirectoryStream(persistedSnapshot.getPath())) {
      var totalSize = 0L;
      var totalCount = 0L;
      for (final var path : contents) {
        if (Files.isRegularFile(path)) {
          final var size = Files.size(path);
          metrics.observeSnapshotFileSize(size, isBootstrap);
          totalSize += size;
          totalCount++;
        }
      }

      metrics.observeSnapshotSize(totalSize, isBootstrap);
      metrics.observeSnapshotChunkCount(totalCount, isBootstrap);
    } catch (final IOException e) {
      LOGGER.warn("Failed to observe size for snapshot {}", persistedSnapshot, e);
    }
  }

  private void abortPendingSnapshots(final SnapshotId cutoffSnapshot) {
    LOGGER.trace(
        "Search for orphaned snapshots below oldest valid snapshot with index {}",
        cutoffSnapshot.getSnapshotIdAsString());

    pendingSnapshots.stream()
        .filter(pendingSnapshot -> pendingSnapshot.snapshotId().compareTo(cutoffSnapshot) < 0)
        .forEach(PersistableSnapshot::abort);
  }

  private boolean isCurrentSnapshotNewer(final FileBasedSnapshotId snapshotId) {
    final var persistedSnapshot = currentSnapshot.get();
    return (persistedSnapshot != null
        && persistedSnapshot.getSnapshotId().compareTo(snapshotId) > 0);
  }

  FileBasedSnapshot persistNewSnapshot(
      final Path destination,
      final FileBasedSnapshotId snapshotId,
      final ImmutableChecksumsSFV immutableChecksumsSFV,
      final FileBasedSnapshotMetadata metadata,
      final long metadataSizeBytes) {
    final var isBootstrap = metadata.isBootstrap();
    final var currentPersistedSnapshot = currentSnapshot.get();

    if (!isBootstrap && currentPersistedSnapshot != null && isCurrentSnapshotNewer(snapshotId)) {
      final var currentPersistedSnapshotId = currentPersistedSnapshot.getSnapshotId();

      LOGGER.debug(
          "Snapshot is older than the latest snapshot {}. Snapshot {} won't be committed.",
          currentPersistedSnapshotId,
          snapshotId);

      abortPendingSnapshots(currentPersistedSnapshotId);
      return currentPersistedSnapshot;
    }

    try (final var ignored = metrics.startPersistTimer(isBootstrap)) {
      // it's important to persist the checksum file only after the move is finished, since we use
      // it as a marker file to guarantee the move was complete and not partial
      final var checksumPath =
          computeChecksum(destination, snapshotId, immutableChecksumsSFV, destination);

      final var newPersistedSnapshot =
          new FileBasedSnapshot(
              destination,
              checksumPath,
              immutableChecksumsSFV,
              snapshotId,
              metadata,
              metadataSizeBytes,
              this::onSnapshotDeleted,
              this::onLastReservationReleased,
              actor);

      // a copy for bootstrap must never become the latest snapshot: it only contains part of the
      // state and is deleted independently, e.g. when the partition leader steps down. A received
      // snapshot with bootstrap metadata is the full state of a scaled up partition, so it must.
      final var isCopyForBootstrap = destination.startsWith(bootstrapSnapshotsDirectory);
      if (!isCopyForBootstrap) {
        final var failed =
            !currentSnapshot.compareAndSet(currentPersistedSnapshot, newPersistedSnapshot);
        if (failed) {
          // we moved already the snapshot but we expected that this will be cleaned up by the next
          // successful snapshot
          final var errorMessage =
              "Expected that last snapshot is '%s', which should be replace with '%s', but last snapshot was '%s'.";
          throw new ConcurrentModificationException(
              String.format(
                  errorMessage,
                  currentPersistedSnapshot,
                  newPersistedSnapshot.getSnapshotId(),
                  currentSnapshot.get()));
        }
      }

      if (!isBootstrap) {
        availableSnapshots.add(newPersistedSnapshot);
      }

      LOGGER.info(
          "Committed new snapshot {}, isBoostrap: {}",
          newPersistedSnapshot.getId(),
          newPersistedSnapshot.isBootstrap());

      metrics.incrementSnapshotCount(isBootstrap);
      observeSnapshotSize(newPersistedSnapshot, isBootstrap);

      if (!isBootstrap) {
        deleteOlderSnapshots(newPersistedSnapshot);

        listeners.forEach(listener -> listener.onNewSnapshot(newPersistedSnapshot));
      }

      return newPersistedSnapshot;
    }
  }

  private Path computeChecksum(
      final Path source,
      final FileBasedSnapshotId snapshotId,
      final ImmutableChecksumsSFV immutableChecksumsSFV,
      final Path destination) {
    final var checksumPath = buildSnapshotsChecksumPath(source, snapshotId);
    final var tmpChecksumPath =
        checksumPath.resolveSibling(checksumPath.getFileName().toString() + ".tmp");
    try {
      SnapshotInfos.persist(tmpChecksumPath, immutableChecksumsSFV);
      FileUtil.moveDurably(tmpChecksumPath, checksumPath);
      return checksumPath;
    } catch (final IOException e) {
      rollbackPartialSnapshot(destination);
      throw new UncheckedIOException(e);
    }
  }

  private void deleteOlderSnapshots(final FileBasedSnapshot newPersistedSnapshot) {
    LOGGER.trace(
        "Purging snapshots older than {}",
        newPersistedSnapshot.getSnapshotId().getSnapshotIdAsString());
    final var snapshotsToDelete =
        availableSnapshots.stream()
            .filter(s -> !s.getId().equals(newPersistedSnapshot.getId()))
            .filter(s -> !s.isReserved())
            .toList();
    snapshotsToDelete.forEach(
        previousSnapshot -> {
          LOGGER.debug("Deleting previous snapshot {}", previousSnapshot.getId());
          previousSnapshot.delete();
        });
    abortPendingSnapshots(newPersistedSnapshot.getSnapshotId());
  }

  private void rollbackPartialSnapshot(final Path destination) {
    try {
      FileUtil.deleteFolderIfExists(destination);
    } catch (final IOException ioException) {
      LOGGER.debug(
          "Pending snapshot {} could not be deleted on rollback, but will be safely ignored as a "
              + "partial snapshot",
          destination,
          ioException);
    }
  }

  private Path buildSnapshotDirectory(
      final FileBasedSnapshotId snapshotId, final boolean isBootstrap) {
    final var directory = isBootstrap ? bootstrapSnapshotsDirectory : snapshotsDirectory;
    return directory.resolve(snapshotId.getSnapshotIdAsString());
  }

  private Path buildSnapshotsChecksumPath(final Path snapshotPath, final SnapshotId snapshotId) {
    return FileUtil.requireParent(snapshotPath)
        .resolve(snapshotId.getSnapshotIdAsString() + CHECKSUM_SUFFIX);
  }

  private boolean isChecksumFile(final String name) {
    return name.endsWith(CHECKSUM_SUFFIX);
  }

  SnapshotMetrics getMetrics() {
    return metrics;
  }

  void onSnapshotDeleted(final FileBasedSnapshot snapshot) {
    availableSnapshots.remove(snapshot);
  }

  /**
   * Deletes a snapshot that was superseded while reserved: {@link #deleteOlderSnapshots} skipped
   * it, and without a newer snapshot being persisted an idle partition would otherwise retain it
   * and its compaction bound indefinitely. Listeners are told when the compaction bound moves, as
   * no new snapshot notification would make them read it again.
   */
  private void onLastReservationReleased(final FileBasedSnapshot snapshot) {
    final var latest = currentSnapshot.get();
    if (latest != null
        && !latest.getId().equals(snapshot.getId())
        && availableSnapshots.contains(snapshot)) {
      LOGGER.debug("Deleting superseded snapshot {} after its last reservation", snapshot.getId());
      final long previousCompactionBound = compactionBound();
      snapshot.delete();
      if (compactionBound() != previousCompactionBound) {
        listeners.forEach(PersistedSnapshotListener::onCompactionBoundChanged);
      }
    }
  }

  @Override
  public String toString() {
    return "FileBasedSnapshotStore{"
        + "snapshotsDirectory="
        + snapshotsDirectory
        + ", listeners="
        + listeners
        + ", currentSnapshot="
        + currentSnapshot
        + ", pendingSnapshots="
        + pendingSnapshots
        + ", availableSnapshots="
        + availableSnapshots
        + "}";
  }

  public void restore(final String snapshotId, final Map<String, Path> snapshotFiles)
      throws IOException {
    final var parsedSnapshotId = FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow();
    final var snapshotPath = buildSnapshotDirectory(parsedSnapshotId, false);
    ensureDirectoryExists(snapshotPath);

    LOGGER.info("Moving snapshot {} to {}", snapshotId, snapshotPath);

    final var snapshotFileNames = snapshotFiles.keySet();
    snapshotFileNames.stream()
        .filter(name -> !isChecksumFile(name))
        .forEach(
            name ->
                moveNamedFileToDirectory(
                    name,
                    Objects.requireNonNull(
                        snapshotFiles.get(name), () -> "snapshotFiles(" + name + ")"),
                    snapshotPath));

    final var checksumFile =
        snapshotFileNames.stream()
            .filter(this::isChecksumFile)
            .findFirst()
            .map(snapshotFiles::get)
            .orElseThrow();

    moveNamedFileToDirectory(
        checksumFile.getFileName().toString(), checksumFile, snapshotsDirectory);

    // Flush directory of this snapshot as well as root snapshot directory
    FileUtil.flushDirectory(snapshotPath);
    FileUtil.flushDirectory(snapshotsDirectory);

    LOGGER.info("Moved snapshot {} to {}", snapshotId, snapshotPath);

    // verify snapshot is not corrupted
    final var snapshot = collectSnapshot(snapshotPath);
    if (snapshot == null) {
      throw new CorruptedSnapshotException(
          "Failed to open restored snapshot in %s".formatted(snapshotPath));
    }
    setLatestSnapshot(snapshot);
  }

  public ActorFuture<Void> restore(final PersistedSnapshot snapshot) {
    return actor.call(
        () -> {
          restore(snapshot.getId(), snapshot.files());
          return unit();
        });
  }

  private void moveNamedFileToDirectory(
      final String name, final Path source, final Path targetDirectory) {
    final var targetFilePath = targetDirectory.resolve(name);
    try {
      try {
        Files.move(source, targetFilePath, ATOMIC_MOVE);
      } catch (final AtomicMoveNotSupportedException e) {
        Files.move(source, targetFilePath);
        FileUtil.flush(targetFilePath);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Take a copy of the given persisted snapshot and move it to the bootstrap snapshots directory,
   * applying the {@param copySnapshot} function to the files. Only one snapshot for bootstrap can
   * be taken at a time. It will be located into the "bootstrap-snapshots" folder.
   *
   * @param persistedSnapshot to copy from
   * @param copySnapshot function to copy the files from the snapshot into the target folder: the
   *     arguments are (sourcePath, targetPath)
   * @return a future with the persisted snapshot for bootstrap.
   */
  public ActorFuture<PersistedSnapshot> copyForBootstrap(
      final PersistedSnapshot persistedSnapshot, final BiConsumer<Path, Path> copySnapshot) {
    final var snapshotPath = persistedSnapshot.getPath();
    final var zeroedSnapshotId = FileBasedSnapshotId.forBoostrap(brokerId);

    final var destinationFolder = buildSnapshotDirectory(zeroedSnapshotId, true);

    try {
      return actor
          .call(
              () -> {
                // the destination folder should not exist, as only one snapshot for bootstrap is
                // created at a time
                if (Files.exists(destinationFolder) || bootstrapSnapshot.get() != null) {
                  return CompletableActorFuture.completedExceptionally(
                      new SnapshotAlreadyExistsException(
                          String.format(
                              """
                  Destination folder already exists: %s. Only one bootstrap snapshot can be taken at a time.\
                  If the previous scaling operation has terminated successfully, please delete the folder manually and try again.\
                  If the previous operation has not terminated successfully, please wait for it to complete before trying again.\
                  """,
                              destinationFolder)));
                } else {
                  FileUtil.ensureDirectoryExists(destinationFolder);
                  return CompletableActorFuture.completed();
                }
              })
          .andThen(fut -> fut, actor)
          .andThen(
              ignored -> {
                final var transientSnapshot =
                    new FileBasedTransientSnapshot(
                        zeroedSnapshotId, destinationFolder, this, actor, fileInfoProvider, true);
                return transientSnapshot
                    .take(toPath -> copySnapshot.accept(snapshotPath, toPath))
                    .andThen(ignore -> transientSnapshot.persistInternal(), actor);
              },
              actor)
          .thenApply(
              persisted -> {
                bootstrapSnapshot.set((FileBasedSnapshot) persisted);
                return persisted;
              },
              actor);
    } catch (final Exception e) {
      throw new SnapshotCopyForBootstrapException(
          String.format(
              "Failed to copy snapshot %s to new location: sourcePath=%s, destinationPath=%s",
              zeroedSnapshotId, snapshotPath, destinationFolder),
          e);
    }
  }

  ActorFuture<Void> deleteBootstrapSnapshots() {
    return actor.call(
        () -> {
          deleteBootstrapSnapshotsInternal();
          return unit();
        });
  }

  private void deleteBootstrapSnapshotsInternal() {
    final var deletableSnapshot = bootstrapSnapshot.getAndSet(null);
    if (deletableSnapshot != null) {
      deletableSnapshot.delete();
    }
  }

  public Optional<PersistedSnapshot> getBootstrapSnapshot() {
    return Optional.ofNullable(bootstrapSnapshot.get());
  }
}

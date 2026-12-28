/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static io.camunda.zeebe.backup.common.BackupStorePaths.CONTENTS_DIRECTORY_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.MANIFESTS_DIRECTORY_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.METADATA_DIRECTORY_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.METADATA_OBJECT_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SEGMENTS_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SNAPSHOT_FILESET_NAME;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.InProgressCompletion;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link BackupStore} for local filesystem. Stores all backups in a given baseDir.
 *
 * <p>All created object keys are prefixed by the {@link BackupIdentifier}, with the following
 * scheme: {@code basePath/partitionId/checkpointId/nodeId}.
 */
public final class FilesystemBackupStore implements BackupStore {

  private static final Logger LOG = LoggerFactory.getLogger(FilesystemBackupStore.class);

  private static final String ERROR_MSG_BACKUP_NOT_FOUND =
      "Expected to restore from backup with id '%s', but does not exist.";
  private static final String ERROR_MSG_BACKUP_WRONG_STATE_TO_RESTORE =
      "Expected to restore from completed backup with id '%s', but was in state '%s'";
  private static final String RANGES_PATH = "ranges";

  /** Lets a staged metadata file be written while no one else may read it. */
  private static final Set<PosixFilePermission> OWNER_ONLY_PERMISSIONS =
      PosixFilePermissions.fromString("rw-------");

  private final ExecutorService executor;
  private final FileSetManager fileSetManager;
  private final ManifestManager manifestManager;
  private final FilesystemBackupConfig config;
  private final Path rangesDir;
  private final Path basePath;
  private final Path metadataBaseDir;
  // Directories below basePath whose own entry was flushed into their parent after creation.
  private final Set<Path> durableDirectories = ConcurrentHashMap.newKeySet();
  private final Path streamingDir;
  private final ReentrantLock objectStoreLock = new ReentrantLock();
  private final Semaphore transferPermits;
  private volatile @Nullable ObjectStores objectStore;

  FilesystemBackupStore(final FilesystemBackupConfig config) {
    this(config, Executors.newVirtualThreadPerTaskExecutor());
  }

  FilesystemBackupStore(final FilesystemBackupConfig config, final ExecutorService executor) {
    this(config, executor, new Semaphore(config.maxConcurrentTransfers(), true));
  }

  private FilesystemBackupStore(
      final FilesystemBackupConfig config,
      final ExecutorService executor,
      final Semaphore transferPermits) {
    validateConfig(config);
    this.config = config;
    this.executor = executor;

    final var contentsDir = Path.of(config.basePath()).resolve(CONTENTS_DIRECTORY_NAME);
    final var manifestsDir = Path.of(config.basePath()).resolve(MANIFESTS_DIRECTORY_NAME);
    rangesDir = Path.of(config.basePath()).resolve(RANGES_PATH);
    basePath = Path.of(config.basePath());
    metadataBaseDir = basePath.resolve(METADATA_DIRECTORY_NAME);
    streamingDir = Path.of(config.basePath()).resolve(STREAMING_DIRECTORY_NAME);
    try {
      FileUtil.ensureDirectoryExists(contentsDir);
      FileUtil.ensureDirectoryExists(manifestsDir);
      FileUtil.ensureDirectoryExists(rangesDir);
      createDirectoriesDurably(metadataBaseDir);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Unable to create backup directory structure; do you have the right permissions or configuration?",
          e);
    }

    this.transferPermits = transferPermits;
    fileSetManager = new FileSetManager(contentsDir, transferPermits);
    manifestManager = new ManifestManager(manifestsDir);
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return config.maxConcurrentTransfers();
  }

  @Override
  public ObjectStore objectStore() {
    return stores().limited();
  }

  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    return new ConcurrencyLimitingObjectStore(innerLayer.wrap(stores().raw()), transferPermits);
  }

  /**
   * Creates the object store on first use, so backup stores that never use streaming backups do not
   * create its directories or scan for stale staging files.
   */
  private ObjectStores stores() {
    final var existing = objectStore;
    if (existing != null) {
      return existing;
    }
    objectStoreLock.lock();
    try {
      var created = objectStore;
      if (created == null) {
        final var raw = createObjectStore();
        created = new ObjectStores(raw, new ConcurrencyLimitingObjectStore(raw, transferPermits));
        objectStore = created;
      }
      return created;
    } finally {
      objectStoreLock.unlock();
    }
  }

  private FilesystemObjectStore createObjectStore() {
    try {
      return new FilesystemObjectStore(streamingDir);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Unable to create streaming backup directory '%s'; do you have the right permissions or configuration?"
              .formatted(streamingDir),
          e);
    }
  }

  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return CompletableFuture.runAsync(
        () -> {
          final var manifest = manifestManager.createInitialManifest(backup);
          try {
            fileSetManager.save(backup.id(), SNAPSHOT_FILESET_NAME, backup.snapshot());
            fileSetManager.save(backup.id(), SEGMENTS_FILESET_NAME, backup.segments());
            manifestManager.completeManifest(manifest);
          } catch (final Exception e) {
            manifestManager.markAsFailed(manifest.id(), e.toString());
            throw e;
          }
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return CompletableFuture.runAsync(
        () -> {
          try {
            manifestManager.createInitialManifest(backup);
          } catch (final UnexpectedManifestState e) {
            // the create-only write fails with this exception only if a manifest already exists
            throw new ManifestAlreadyExistsException(backup.id(), e);
          }
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return InProgressCompletion.withoutFiles(
        backup,
        () ->
            CompletableFuture.runAsync(
                () -> manifestManager.completeInProgressManifest(backup), executor));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            return BackupStatusImpl.doesNotExist(id);
          }
          return Manifest.toStatus(manifest);
        },
        executor);
  }

  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    return CompletableFuture.supplyAsync(
        () ->
            manifestManager.listManifests(wildcard, options).stream()
                .map(Manifest::toStatus)
                .toList(),
        executor);
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return CompletableFuture.runAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            return;
          } else if (manifest.statusCode() != StatusCode.DELETED) {
            throw new UnexpectedManifestState(
                "Cannot delete Backup with id '%s', must be marked as deleted."
                    .formatted(id.toString()));
          }
          fileSetManager.delete(id, SNAPSHOT_FILESET_NAME);
          fileSetManager.delete(id, SEGMENTS_FILESET_NAME);
          manifestManager.deleteManifest(manifest);
        },
        executor);
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            throw new UnexpectedManifestState(ERROR_MSG_BACKUP_NOT_FOUND.formatted(id));
          }
          return switch (manifest.statusCode()) {
            case FAILED, IN_PROGRESS, DELETED ->
                throw new UnexpectedManifestState(
                    ERROR_MSG_BACKUP_WRONG_STATE_TO_RESTORE.formatted(id, manifest.statusCode()));
            case COMPLETED -> {
              final var completed = manifest.asCompleted();
              final var descriptor = requireNonNull(manifest.descriptor());
              final var snapshot =
                  fileSetManager.restore(
                      id, SNAPSHOT_FILESET_NAME, completed.snapshot(), targetFolder);
              final var segments =
                  fileSetManager.restore(
                      id, SEGMENTS_FILESET_NAME, completed.segments(), targetFolder);
              yield new BackupImpl(id, descriptor, snapshot, segments);
            }
          };
        },
        executor);
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return CompletableFuture.supplyAsync(
        () -> {
          manifestManager.markAsFailed(id, failureReason);
          return BackupStatusCode.FAILED;
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return CompletableFuture.runAsync(
        () -> manifestManager.markAsFailedIfInProgress(id, failureReason), executor);
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          manifestManager.markAsDeleted(requireNonNull(manifest));
          return BackupStatusCode.DELETED;
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    return CompletableFuture.runAsync(
        () -> {
          final var metadataDir = metadataBaseDir.resolve(String.valueOf(partitionId));
          final var metadataPath = metadataDir.resolve(METADATA_OBJECT_NAME);
          // Staged and moved into place, so a failed write keeps the previous metadata readable.
          final var staged = metadataDir.resolve(METADATA_OBJECT_NAME + "." + UUID.randomUUID());
          try {
            createDirectoriesDurably(metadataDir);
            writeStaged(staged, metadataPath, content);
            Files.move(
                staged,
                metadataPath,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
            FileUtil.flushDirectory(metadataDir);
          } catch (final IOException e) {
            try {
              Files.deleteIfExists(staged);
            } catch (final IOException suppressed) {
              e.addSuppressed(suppressed);
            }
            throw new UncheckedIOException(e);
          }
        },
        executor);
  }

  /**
   * Writes {@code content} to the new file {@code staged}, which then replaces {@code target}, and
   * flushes it. If {@code target} exists on a file system with POSIX permissions, {@code staged} is
   * created readable and writable by its owner only and given {@code target}'s permissions once
   * written, so the metadata is never more accessible than before, nor less once replaced.
   *
   * <p>The file is flushed through the channel it was written with, which stays open across the
   * permission change: reopening it to flush would fail for good if {@code target} denies its owner
   * reading, such as a write-only {@code 0200}, and flushing after the change also persists it.
   */
  private static void writeStaged(final Path staged, final Path target, final byte[] content)
      throws IOException {
    final var targetPermissions = posixPermissionsIfExists(target);
    final var options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    try (final var channel =
        targetPermissions == null
            ? FileChannel.open(staged, options)
            : FileChannel.open(
                staged, options, PosixFilePermissions.asFileAttribute(OWNER_ONLY_PERMISSIONS))) {
      final var buffer = ByteBuffer.wrap(content);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
      if (targetPermissions != null) {
        Files.setPosixFilePermissions(staged, targetPermissions);
      }
      channel.force(true);
    }
  }

  /** The POSIX permissions of {@code file}, or null if it does not exist or has none. */
  private static @Nullable Set<PosixFilePermission> posixPermissionsIfExists(final Path file)
      throws IOException {
    final var view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
    if (view == null) {
      return null;
    }
    try {
      return view.readAttributes().permissions();
    } catch (final NoSuchFileException e) {
      return null;
    }
  }

  /**
   * Creates {@code directory}, below {@link #basePath}, and its missing parents, flushing the
   * parent of each of them, so a crash cannot lose a new directory together with the files written
   * into it. A directory counts as durable only once its parent was flushed by this store, so a
   * flush that failed after the directory was created, or a directory created elsewhere, is flushed
   * on the next call. A durable directory that was removed since is created and flushed again.
   */
  private void createDirectoriesDurably(final Path directory) throws IOException {
    if (directory.equals(basePath)) {
      return;
    }
    if (durableDirectories.contains(directory)) {
      if (Files.isDirectory(directory)) {
        return;
      }
      durableDirectories.remove(directory);
    }
    final var parent = FileUtil.requireParent(directory);
    createDirectoriesDurably(parent);
    try {
      Files.createDirectory(directory);
    } catch (final FileAlreadyExistsException e) {
      if (!Files.isDirectory(directory)) {
        throw e;
      }
    }
    FileUtil.flushDirectory(parent);
    durableDirectories.add(directory);
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var metadataDir = metadataBaseDir.resolve(String.valueOf(partitionId));
          final var metadataPath = metadataDir.resolve(METADATA_OBJECT_NAME);
          if (!Files.exists(metadataPath)) {
            return Optional.empty();
          }
          try {
            return Optional.of(Files.readAllBytes(metadataPath));
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> closeAsync() {
    return CompletableFuture.runAsync(
        () -> {
          try {
            executor.shutdown();
            final var closed = executor.awaitTermination(1, TimeUnit.MINUTES);
            if (!closed) {
              LOG.debug(
                  """
                Expected file system backup store executor to shutdown within a minute, but one \
                task is hanging; will forcefully shutdown, but some backup may not be written \
                properly""");
              executor.shutdownNow();
            }
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.debug(
                """
              Interrupted while awaiting shutdown of file system store executor, possible resource \
              leak""",
                e);
          }
        });
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return CompletableFuture.runAsync(
        () -> {
          final var basePath = Path.of(config.basePath());
          final var file = basePath.toFile();
          if (!file.exists() || !file.isDirectory()) {
            throw new IllegalArgumentException(
                "Backup base directory '%s' does not exist".formatted(config.basePath()));
          }
          if (!Files.isWritable(basePath)) {
            throw new IllegalArgumentException(
                "Backup base directory '%s' is not writable".formatted(config.basePath()));
          }
        },
        executor);
  }

  public static void validateConfig(final FilesystemBackupConfig config) {
    if (config.maxConcurrentTransfers() <= 0) {
      throw new IllegalArgumentException(
          "maxConcurrentTransfers must be positive, got " + config.maxConcurrentTransfers());
    }
    if (config.basePath() == null || config.basePath().isBlank()) {
      throw new IllegalArgumentException(
          "Expected a basePath to be provided, but got [%s]".formatted(config.basePath()));
    }
  }

  /**
   * Backtracks from the given path up to the limit and deletes any empty parent directories.
   *
   * @param path the initial path
   * @param limitDir the limit directory name to stop backtracking at
   */
  static void backtrackDeleteEmptyParents(final Path path, final Path limitDir) throws IOException {
    var traversePath = path;
    while (!traversePath.equals(limitDir)) {
      try (final var dirStream = Files.list(traversePath)) {
        if (dirStream.findAny().isPresent()) {
          break;
        }
      }
      Files.delete(traversePath);
      traversePath = requireNonNull(traversePath.getParent());
    }
    FileUtil.flushDirectory(traversePath);
  }

  public static BackupStore of(final FilesystemBackupConfig storeConfig) {
    return new FilesystemBackupStore(storeConfig);
  }

  /** Shares the tenant's transfer budget with stores still draining during a mode change. */
  public static BackupStore of(
      final FilesystemBackupConfig storeConfig, final Semaphore transferPermits) {
    return new FilesystemBackupStore(
        storeConfig, Executors.newVirtualThreadPerTaskExecutor(), transferPermits);
  }

  private record ObjectStores(ObjectStore raw, ObjectStore limited) {}
}

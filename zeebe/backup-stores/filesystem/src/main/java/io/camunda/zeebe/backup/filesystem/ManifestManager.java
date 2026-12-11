/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static io.camunda.zeebe.backup.common.BackupStorePaths.MANIFEST_OBJECT_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.parseManifestPath;
import static io.camunda.zeebe.backup.common.BackupStorePaths.relativeManifestPathPattern;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.InProgressManifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.backup.common.PagedReads;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ManifestManager {

  private static final Logger LOGGER = LoggerFactory.getLogger(ManifestManager.class);

  /** Lives beside the partition directories so deleting a partition's backups can empty them. */
  private static final String LOCKS_DIRECTORY_NAME = ".locks";

  private static final Map<Path, ReentrantLock> JVM_PARTITION_LOCKS = new ConcurrentHashMap<>();
  private static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS)
          .setSerializationInclusion(Include.NON_ABSENT);

  private final Path manifestsPath;

  ManifestManager(final Path manifestsPath) {
    this.manifestsPath = manifestsPath;
  }

  InProgressManifest createInitialManifest(final Backup backup) {
    final var manifest = Manifest.createInProgress(backup);
    withPartitionLock(manifest.id(), () -> writeNewManifest(manifest));
    return manifest;
  }

  /**
   * Must hold the partition lock: publishes {@code manifest} only if no manifest exists yet.
   * Brokers that predate the partition lock create manifests without taking it, so checking for an
   * existing manifest and publishing this one must be a single filesystem operation: the fully
   * written temporary file is hard-linked to the manifest path, which fails if a manifest exists.
   * Where hard links are not supported, creating the manifest fails rather than exposing a
   * partially written manifest to readers.
   */
  private void writeNewManifest(final Manifest manifest) {
    final var path = manifestPath(manifest);
    final Path directory = requireNonNull(path.getParent());
    final Path temporary = temporaryManifestPath(directory);
    try {
      FileUtil.ensureDirectoryExists(directory);
      final byte[] content = MAPPER.writeValueAsBytes(manifest);
      Files.write(temporary, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
      try {
        Files.createLink(path, temporary);
      } catch (final UnsupportedOperationException e) {
        throw new IOException(
            "Cannot create manifest %s: the file system does not support hard links"
                .formatted(path),
            e);
      }
      FileUtil.flushDirectory(directory);
    } catch (final FileAlreadyExistsException e) {
      throw new UnexpectedManifestState("Manifest already exists.");
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to write manifest to " + path, e);
    } finally {
      deleteTemporaryManifest(temporary);
    }
  }

  void completeManifest(final InProgressManifest inProgressManifest) {
    completeIfInProgress(inProgressManifest.id(), InProgressManifest::complete);
  }

  void completeInProgressManifest(final Backup backup) {
    completeIfInProgress(backup.id(), inProgress -> inProgress.complete(backup));
  }

  /**
   * Replaces the manifest with its completed form only if it is still {@code IN_PROGRESS}. The
   * check and the write happen under the partition lock shared with failing and deleting, so a
   * stale completion can neither overwrite a {@code FAILED} manifest nor recreate a deleted one.
   */
  private void completeIfInProgress(
      final BackupIdentifier id, final Function<InProgressManifest, Manifest> completion) {
    withPartitionLock(
        id,
        () -> {
          final Manifest existingManifest = getManifest(id);
          if (existingManifest == null) {
            throw new UnexpectedManifestState("Manifest does not exist.");
          } else if (existingManifest.statusCode() != StatusCode.IN_PROGRESS) {
            throw new UnexpectedManifestState(
                "Expected manifest to be in progress but was in %s"
                    .formatted(existingManifest.statusCode().name()));
          }
          publish(
              manifestPath(existingManifest), completion.apply(existingManifest.asInProgress()));
        });
  }

  void markAsFailed(final BackupIdentifier manifestId, final String failureReason) {
    withPartitionLock(
        manifestId,
        () -> {
          final Manifest manifest = getManifest(manifestId);
          if (manifest == null) {
            writeNewManifest(Manifest.createFailed(manifestId, failureReason));
            return;
          }

          final var updatedManifest =
              switch (manifest.statusCode()) {
                case FAILED -> manifest.asFailed();
                case COMPLETED -> manifest.asCompleted().fail(failureReason);
                case IN_PROGRESS -> manifest.asInProgress().fail(failureReason);
                case DELETED ->
                    throw new UnexpectedManifestState(
                        "Cannot fail a deleted manifest" + manifestId);
              };

          updateManifestFile(manifest, updatedManifest);
        });
  }

  /**
   * Marks the backup as failed only if its manifest is still {@code IN_PROGRESS}. The check and the
   * write happen under the partition lock shared with completing and deleting, so a manifest
   * completed, failed, or deleted in the meantime is left as it is.
   */
  void markAsFailedIfInProgress(final BackupIdentifier id, final String failureReason) {
    withPartitionLock(
        id,
        () -> {
          final Manifest manifest = getManifest(id);
          if (manifest != null && manifest.statusCode() == StatusCode.IN_PROGRESS) {
            publish(manifestPath(manifest), manifest.asInProgress().fail(failureReason));
          }
        });
  }

  void markAsDeleted(final Manifest manifest) {
    withPartitionLock(
        manifest.id(),
        () -> {
          final Manifest current = getManifest(manifest.id());
          if (current == null) {
            return;
          }
          final var deletedManifest =
              switch (current.statusCode()) {
                case DELETED -> current;
                case COMPLETED -> current.asCompleted().delete();
                case IN_PROGRESS -> current.asInProgress().delete();
                case FAILED -> current.asFailed().delete();
              };

          updateManifestFile(current, deletedManifest);
        });
  }

  private void updateManifestFile(final Manifest originManifest, final Manifest updatedManifest) {
    if (originManifest != updatedManifest) {
      publish(manifestPath(originManifest), updatedManifest);
    }
  }

  void deleteManifest(final Manifest manifest) {
    withPartitionLock(
        manifest.id(),
        () -> {
          try {
            final var path = manifestPath(manifest);
            Files.delete(path);
            final var dirLimit = partitionDirectory(manifest.id());
            FilesystemBackupStore.backtrackDeleteEmptyParents(
                requireNonNull(path.getParent()), dirLimit);
          } catch (final NoSuchFileException e) {
            LOGGER.warn("Try to remove unknown manifest with id {}", manifest.id());
          }
        });
  }

  /**
   * Atomically replaces {@code path} with {@code manifest}: readers observe either the previous or
   * the new manifest, never a partially written one.
   */
  private void publish(final Path path, final Manifest manifest) {
    final Path directory = requireNonNull(path.getParent());
    final Path temporary = temporaryManifestPath(directory);
    try {
      FileUtil.ensureDirectoryExists(directory);
      Files.write(
          temporary,
          MAPPER.writeValueAsBytes(manifest),
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.SYNC);
      Files.move(
          temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      FileUtil.flushDirectory(directory);
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to write manifest to " + path, e);
    } finally {
      deleteTemporaryManifest(temporary);
    }
  }

  private static Path temporaryManifestPath(final Path directory) {
    return directory.resolve(MANIFEST_OBJECT_NAME + ".tmp-" + UUID.randomUUID());
  }

  private static void deleteTemporaryManifest(final Path temporary) {
    try {
      Files.deleteIfExists(temporary);
    } catch (final IOException e) {
      LOGGER.warn("Failed to remove temporary manifest {}", temporary, e);
    }
  }

  /**
   * Serializes manifest updates of a partition across threads of this JVM and, through a file lock,
   * across brokers sharing the backup directory.
   */
  private void withPartitionLock(final BackupIdentifier id, final ManifestUpdate update) {
    final Path locksDirectory = manifestsPath.resolve(LOCKS_DIRECTORY_NAME);
    final Path lockFile = locksDirectory.resolve(id.partitionId() + ".lock");
    final var jvmLock =
        JVM_PARTITION_LOCKS.computeIfAbsent(
            lockFile.toAbsolutePath().normalize(), ignored -> new ReentrantLock());
    jvmLock.lock();
    try {
      FileUtil.ensureDirectoryExists(locksDirectory);
      try (final var channel =
              FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
          final var ignored = channel.lock()) {
        update.apply();
      }
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to update manifest of backup " + id, e);
    } finally {
      jvmLock.unlock();
    }
  }

  private Path partitionDirectory(final BackupIdentifier id) {
    return manifestsPath.resolve(String.valueOf(id.partitionId()));
  }

  @Nullable Manifest getManifest(final BackupIdentifier id) {
    return getManifestWithPath(getManifestPath(id));
  }

  /** Lists the page of manifests selected by the options, reading only the selected files. */
  List<Manifest> listManifests(final BackupIdentifierWildcard wildcard, final ListOptions options) {
    final var collector = new ManifestCollector(wildcard);
    try {
      Files.walkFileTree(manifestsPath, collector);
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to list manifests from " + manifestsPath, e);
    }
    return PagedReads.readPage(
        collector.manifestFiles(),
        ManifestFile::id,
        options,
        manifestFile -> Optional.ofNullable(getManifestWithPath(manifestFile.path())));
  }

  private @Nullable Manifest getManifestWithPath(final Path path) {
    if (!Files.exists(path)) {
      return null;
    }

    try {
      return MAPPER.readValue(path.toFile(), Manifest.class);
    } catch (final FileNotFoundException | NoSuchFileException e) {
      return null;
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to read manifest from path " + path, e);
    }
  }

  @VisibleForTesting
  Path manifestPath(final Manifest manifest) {
    return getManifestPath(manifest.id());
  }

  private Path getManifestPath(final BackupIdentifier id) {
    return manifestsPath
        .resolve(String.valueOf(id.partitionId()))
        .resolve(String.valueOf(id.checkpointId()))
        .resolve(id.brokerId().id())
        .resolve(MANIFEST_OBJECT_NAME);
  }

  @FunctionalInterface
  private interface ManifestUpdate {
    void apply() throws IOException;
  }

  /** A manifest file and the identifier encoded in its path, collected without reading the file. */
  record ManifestFile(BackupIdentifier id, Path path) {}

  /**
   * Collects the path of every manifest matching the wildcard, continuing past entries that a
   * concurrent deletion removes while the traversal is running: an entry gone mid-walk is the same
   * listing the caller would have seen after the delete, so it is skipped rather than failing the
   * caller. The traversal keeps its position and everything collected so far — nothing is
   * re-walked.
   */
  @VisibleForTesting
  final class ManifestCollector extends SimpleFileVisitor<Path> {

    private final BackupIdentifierWildcard wildcard;
    private final Pattern pathPattern;
    private final List<ManifestFile> manifestFiles = new ArrayList<>();

    @VisibleForTesting
    ManifestCollector(final BackupIdentifierWildcard wildcard) {
      this.wildcard = wildcard;
      pathPattern = relativeManifestPathPattern(wildcard);
    }

    @Override
    public @NonNull FileVisitResult visitFile(
        final Path file, final @NonNull BasicFileAttributes attributes) {
      final var relativePath = manifestsPath.relativize(file);
      final var matcher =
          pathPattern.matcher(
              relativePath.toString().replace(relativePath.getFileSystem().getSeparator(), "/"));
      if (!matcher.matches()) {
        return FileVisitResult.CONTINUE;
      }
      final var id = parseManifestPath(matcher);
      if (id.isEmpty()) {
        LOGGER.warn("Tried interpreting file {} as a backup manifest but failed", file);
        return FileVisitResult.CONTINUE;
      }
      id.filter(wildcard::matches).ifPresent(it -> manifestFiles.add(new ManifestFile(it, file)));
      return FileVisitResult.CONTINUE;
    }

    @Override
    public @NonNull FileVisitResult visitFileFailed(
        final @NonNull Path file, final @NonNull IOException failure) throws IOException {
      return continueIfDeletedConcurrently(file, failure);
    }

    @Override
    public @NonNull FileVisitResult postVisitDirectory(
        final @NonNull Path directory, final @Nullable IOException failure) throws IOException {
      return failure == null
          ? FileVisitResult.CONTINUE
          : continueIfDeletedConcurrently(directory, failure);
    }

    private FileVisitResult continueIfDeletedConcurrently(
        final Path path, final IOException failure) throws IOException {
      if (failure instanceof NoSuchFileException && !path.equals(manifestsPath)) {
        return FileVisitResult.CONTINUE;
      }
      throw failure;
    }

    @VisibleForTesting
    List<ManifestFile> manifestFiles() {
      return manifestFiles;
    }
  }
}

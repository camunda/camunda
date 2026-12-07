/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local-file-backed {@link UploadProgress} stored directly in a partition's data directory outside
 * RocksDB so it never travels inside snapshots.
 *
 * <p>Reads via {@link #current()} are lock-free volatile reads from memory. Writes serialize on an
 * internal lock and persist durably via write-temp + fsync + atomic rename + parent directory
 * fsync.
 */
public final class FileUploadProgress implements UploadProgress {

  public static final String PROGRESS_FILE_NAME = "backup-upload-progress.json";
  static final String TEMP_FILE_NAME = PROGRESS_FILE_NAME + ".tmp";
  static final int FORMAT_VERSION = 1;

  private static final Logger LOG = LoggerFactory.getLogger(FileUploadProgress.class);
  private static final ObjectMapper MAPPER =
      new ObjectMapper()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          .setDefaultPropertyInclusion(Include.NON_NULL);

  private static final Durability DEFAULT_DURABILITY =
      new Durability() {
        @Override
        public void forceFile(final FileChannel channel) throws IOException {
          channel.force(true);
        }

        @Override
        public void flushDirectory(final Path directory) throws IOException {
          FileUtil.flushDirectory(directory);
        }
      };

  private final Path partitionDirectory;
  private final Path progressFile;
  private final Path tempFile;
  private final Durability durability;
  private final Object lock = new Object();

  private volatile @Nullable UploadedPosition cached;

  private FileUploadProgress(
      final Path partitionDirectory,
      final @Nullable UploadedPosition initial,
      final Durability durability) {
    this.partitionDirectory = partitionDirectory;
    progressFile = partitionDirectory.resolve(PROGRESS_FILE_NAME);
    tempFile = partitionDirectory.resolve(TEMP_FILE_NAME);
    this.durability = durability;
    cached = initial;
  }

  /**
   * Opens the upload-progress file in {@code partitionDirectory}, cleaning up any leftover temp
   * file and loading existing progress if present and valid. If the file is corrupt or has an
   * unsupported version, logs an error and starts empty so compaction falls back safely rather than
   * skipping un-uploaded entries.
   */
  public static FileUploadProgress open(final Path partitionDirectory) {
    return open(partitionDirectory, DEFAULT_DURABILITY);
  }

  static FileUploadProgress open(final Path partitionDirectory, final Durability durability) {
    Objects.requireNonNull(partitionDirectory, "partitionDirectory");
    Objects.requireNonNull(durability, "durability");
    final var temp = partitionDirectory.resolve(TEMP_FILE_NAME);
    try {
      Files.deleteIfExists(temp);
    } catch (final IOException e) {
      LOG.warn("Failed to remove stale upload progress temp file '{}'", temp, e);
    }
    final var target = partitionDirectory.resolve(PROGRESS_FILE_NAME);
    final var loaded = loadIfPresent(target);
    return new FileUploadProgress(partitionDirectory, loaded, durability);
  }

  /**
   * Deletes the upload-progress file and any leftover temp file in {@code partitionDirectory} (for
   * example on partition restore or when {@code log-upload-interval} is turned off).
   */
  public static void deleteFiles(final Path partitionDirectory) {
    deleteFiles(partitionDirectory, DEFAULT_DURABILITY);
  }

  static void deleteFiles(final Path partitionDirectory, final Durability durability) {
    Objects.requireNonNull(partitionDirectory, "partitionDirectory");
    Objects.requireNonNull(durability, "durability");
    if (!Files.exists(partitionDirectory)) {
      return;
    }
    try {
      final boolean deletedMain =
          Files.deleteIfExists(partitionDirectory.resolve(PROGRESS_FILE_NAME));
      final boolean deletedTemp = Files.deleteIfExists(partitionDirectory.resolve(TEMP_FILE_NAME));
      if (deletedMain || deletedTemp) {
        durability.flushDirectory(partitionDirectory);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Failed to delete upload progress files in " + partitionDirectory, e);
    }
  }

  @Override
  public Optional<UploadedPosition> current() {
    return Optional.ofNullable(cached);
  }

  @Override
  public boolean advance(final UploadedPosition progress) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      final var current = cached;
      final UploadedPosition effective;
      if (current == null) {
        effective = progress;
      } else {
        if (!current.historyId().equals(progress.historyId())) {
          LOG.warn(
              "Ignoring upload progress update for mismatched historyId '{}' (current '{}')",
              progress.historyId(),
              current.historyId());
          return false;
        }
        if (progress.index() <= current.index()) {
          return false;
        }
        final OptionalLong effectivePosition;
        if (progress.position().isPresent()) {
          if (current.position().isPresent()
              && progress.position().getAsLong() < current.position().getAsLong()) {
            LOG.warn(
                "Ignoring upload progress with regressed position {} < {} at index {}",
                progress.position().getAsLong(),
                current.position().getAsLong(),
                progress.index());
            return false;
          }
          effectivePosition = progress.position();
        } else {
          effectivePosition = current.position();
        }
        effective =
            new UploadedPosition(
                progress.historyId(), progress.index(), effectivePosition, progress.contiguous());
      }
      persistLocked(effective);
      cached = effective;
      return true;
    }
  }

  @Override
  public void reset(final UploadedPosition progress) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      persistLocked(progress);
      cached = progress;
    }
  }

  @Override
  public void clear() {
    synchronized (lock) {
      deleteFiles(partitionDirectory, durability);
      cached = null;
    }
  }

  private void persistLocked(final UploadedPosition progress) {
    final var payload =
        new PersistedPayload(
            FORMAT_VERSION,
            progress.historyId(),
            progress.index(),
            progress.position().isPresent() ? progress.position().getAsLong() : null,
            progress.contiguous());
    try {
      Files.createDirectories(partitionDirectory);
      final byte[] bytes = MAPPER.writeValueAsBytes(payload);
      boolean moved = false;
      try {
        try (final var channel =
            FileChannel.open(
                tempFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
          final var buffer = ByteBuffer.wrap(bytes);
          while (buffer.hasRemaining()) {
            channel.write(buffer);
          }
          durability.forceFile(channel);
        }
        try {
          FileUtil.moveDurably(
              tempFile,
              progressFile,
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException e) {
          FileUtil.moveDurably(tempFile, progressFile, StandardCopyOption.REPLACE_EXISTING);
        }
        moved = true;
      } finally {
        if (!moved) {
          try {
            Files.deleteIfExists(tempFile);
          } catch (final IOException ignored) {
            // Best-effort cleanup of failed temp write
          }
        }
      }
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to persist upload progress to " + progressFile, e);
    }
  }

  private static @Nullable UploadedPosition loadIfPresent(final Path target) {
    if (!Files.exists(target)) {
      return null;
    }
    try {
      final var payload = MAPPER.readValue(target.toFile(), PersistedPayload.class);
      if (payload == null) {
        LOG.error("Ignoring empty upload progress file '{}'", target);
        return null;
      }
      if (payload.version() != FORMAT_VERSION) {
        LOG.error(
            "Ignoring upload progress file '{}' with unsupported version {}",
            target,
            payload.version());
        return null;
      }
      if (payload.historyId() == null
          || payload.historyId().isBlank()
          || payload.index() == null
          || payload.index() < 1L
          || payload.contiguous() == null
          || (payload.position() != null && payload.position() < 1L)) {
        LOG.error("Ignoring malformed upload progress file '{}': {}", target, payload);
        return null;
      }
      final var position =
          payload.position() == null ? OptionalLong.empty() : OptionalLong.of(payload.position());
      return new UploadedPosition(
          payload.historyId(), payload.index(), position, payload.contiguous());
    } catch (final Exception e) {
      LOG.error(
          "Failed to read upload progress file '{}'; starting without persisted progress",
          target,
          e);
      return null;
    }
  }

  interface Durability {
    void forceFile(FileChannel channel) throws IOException;

    void flushDirectory(Path directory) throws IOException;
  }

  @JsonInclude(Include.NON_NULL)
  private record PersistedPayload(
      int version,
      @Nullable String historyId,
      @Nullable Long index,
      @Nullable Long position,
      @Nullable Boolean contiguous) {}
}

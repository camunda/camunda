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
  private static final int UNBOUND_VERSION = 1;
  // Older readers ignore unknown fields. They must reject a bound cursor on downgrade.
  private static final int BOUND_VERSION = 2;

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
  private final @Nullable String destinationId;
  private final Path tempFile;
  private final Durability durability;
  private final Object lock = new Object();

  // Writers publish cached before clearedAtPosition, so a reader calling clearedAtPosition() before
  // current() never pairs a newer clear with progress recorded before it.
  private volatile @Nullable UploadedPosition cached;
  private volatile long clearedAtPosition;

  private FileUploadProgress(
      final Path partitionDirectory,
      final @Nullable String destinationId,
      final Persisted initial,
      final Durability durability) {
    this.partitionDirectory = partitionDirectory;
    this.destinationId = destinationId;
    progressFile = partitionDirectory.resolve(PROGRESS_FILE_NAME);
    tempFile = partitionDirectory.resolve(TEMP_FILE_NAME);
    this.durability = durability;
    cached = initial.progress();
    clearedAtPosition = initial.clearedAtPosition();
  }

  /**
   * Opens the upload-progress file in {@code partitionDirectory}, cleaning up any leftover temp
   * file and loading existing progress without checking the backup destination. If the file is
   * corrupt or has an unsupported version, logs an error and starts empty so compaction falls back
   * safely rather than skipping un-uploaded entries.
   */
  public static FileUploadProgress open(final Path partitionDirectory) {
    return open(partitionDirectory, null, DEFAULT_DURABILITY);
  }

  /** Only trusts progress written for the same non-secret backup destination identifier. */
  public static FileUploadProgress open(final Path partitionDirectory, final String destinationId) {
    return open(partitionDirectory, Objects.requireNonNull(destinationId), DEFAULT_DURABILITY);
  }

  static FileUploadProgress open(
      final Path partitionDirectory,
      final @Nullable String destinationId,
      final Durability durability) {
    Objects.requireNonNull(partitionDirectory, "partitionDirectory");
    Objects.requireNonNull(durability, "durability");
    final var temp = partitionDirectory.resolve(TEMP_FILE_NAME);
    try {
      Files.deleteIfExists(temp);
    } catch (final IOException e) {
      LOG.warn("Failed to remove stale upload progress temp file '{}'", temp, e);
    }
    final var target = partitionDirectory.resolve(PROGRESS_FILE_NAME);
    final var loaded = loadIfPresent(target, destinationId);
    return new FileUploadProgress(partitionDirectory, destinationId, loaded, durability);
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
  public Optional<String> destinationId() {
    return Optional.ofNullable(destinationId);
  }

  @Override
  public Optional<UploadedPosition> current() {
    return Optional.ofNullable(cached);
  }

  @Override
  public long clearedAtPosition() {
    return clearedAtPosition;
  }

  @Override
  public boolean advance(final UploadedPosition progress) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      return advanceLocked(progress);
    }
  }

  private boolean advanceLocked(final UploadedPosition progress) {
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
    persistLocked(effective, clearedAtPosition);
    cached = effective;
    return true;
  }

  @Override
  public void reset(final UploadedPosition progress) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      persistLocked(progress, clearedAtPosition);
      cached = progress;
    }
  }

  @Override
  public boolean advanceIfClearedAt(
      final UploadedPosition progress, final long expectedClearedAtPosition) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      return clearedAtPosition == expectedClearedAtPosition && advanceLocked(progress);
    }
  }

  @Override
  public boolean resetIfClearedAt(
      final UploadedPosition progress, final long expectedClearedAtPosition) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      if (clearedAtPosition != expectedClearedAtPosition) {
        return false;
      }
      persistLocked(progress, clearedAtPosition);
      cached = progress;
      return true;
    }
  }

  @Override
  public boolean clearIfMismatchedHistoryAndClearedAt(
      final String activeHistoryId, final long expectedClearedAtPosition) {
    Objects.requireNonNull(activeHistoryId, "activeHistoryId");
    synchronized (lock) {
      final var current = cached;
      if (clearedAtPosition != expectedClearedAtPosition
          || current == null
          || current.historyId().equals(activeHistoryId)) {
        return false;
      }
      persistLocked(null, clearedAtPosition);
      cached = null;
      return true;
    }
  }

  @Override
  public void clearAt(final long clearPosition) {
    synchronized (lock) {
      if (clearedAtPosition >= clearPosition) {
        return;
      }
      persistLocked(null, clearPosition);
      cached = null;
      clearedAtPosition = clearPosition;
    }
  }

  @Override
  public void applyReplicated(final UploadedPosition progress, final long clearedAtPosition) {
    Objects.requireNonNull(progress, "progress");
    synchronized (lock) {
      if (clearedAtPosition < this.clearedAtPosition) {
        LOG.debug(
            "Ignoring replicated upload progress cleared at {} older than local clear at {}",
            clearedAtPosition,
            this.clearedAtPosition);
        return;
      }
      final var current = cached;
      if (clearedAtPosition > this.clearedAtPosition
          || (current != null && !current.historyId().equals(progress.historyId()))) {
        LOG.info(
            "Replacing upload progress {} (cleared at {}) with replicated {} (cleared at {})",
            current,
            this.clearedAtPosition,
            progress,
            clearedAtPosition);
        persistLocked(progress, clearedAtPosition);
        cached = progress;
        this.clearedAtPosition = clearedAtPosition;
        return;
      }
      advanceLocked(progress);
    }
  }

  private void persistLocked(
      final @Nullable UploadedPosition progress, final long clearedAtPosition) {
    final int version = destinationId == null ? UNBOUND_VERSION : BOUND_VERSION;
    final var payload =
        progress == null
            ? new PersistedPayload(
                version, destinationId, null, null, null, null, clearedAtPosition)
            : new PersistedPayload(
                version,
                destinationId,
                progress.historyId(),
                progress.index(),
                progress.position().isPresent() ? progress.position().getAsLong() : null,
                progress.contiguous(),
                clearedAtPosition);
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
        FileUtil.moveDurably(
            tempFile,
            progressFile,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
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

  private static Persisted loadIfPresent(final Path target, final @Nullable String destinationId) {
    if (!Files.exists(target)) {
      return Persisted.NONE;
    }
    try {
      final var payload = MAPPER.readValue(target.toFile(), PersistedPayload.class);
      if (payload == null) {
        LOG.error("Ignoring empty upload progress file '{}'", target);
        return Persisted.NONE;
      }
      if (payload.version() != UNBOUND_VERSION && payload.version() != BOUND_VERSION) {
        LOG.error(
            "Ignoring upload progress file '{}' with unsupported version {}",
            target,
            payload.version());
        return Persisted.NONE;
      }
      // Files written before clearedAtPosition existed omit it
      final long clearedAtPosition =
          payload.clearedAtPosition() == null ? NO_CLEAR_POSITION : payload.clearedAtPosition();
      if (clearedAtPosition < NO_CLEAR_POSITION) {
        LOG.error("Ignoring malformed upload progress file '{}': {}", target, payload);
        return Persisted.NONE;
      }
      if (payload.historyId() == null
          && payload.index() == null
          && payload.position() == null
          && payload.contiguous() == null) {
        return new Persisted(null, clearedAtPosition);
      }
      if (payload.historyId() == null
          || payload.historyId().isBlank()
          || payload.index() == null
          || payload.index() < 1L
          || payload.contiguous() == null
          || (payload.position() != null && payload.position() < 1L)) {
        LOG.error("Ignoring malformed upload progress file '{}': {}", target, payload);
        return Persisted.NONE;
      }
      if (destinationId != null
          && (payload.version() != BOUND_VERSION
              || !destinationId.equals(payload.destinationId()))) {
        LOG.warn(
            "Ignoring upload progress in '{}': backup destination changed or was not recorded",
            target);
        // CLEAR_STATE belongs to the partition, not to the backup destination.
        return new Persisted(null, clearedAtPosition);
      }
      final var position =
          payload.position() == null ? OptionalLong.empty() : OptionalLong.of(payload.position());
      return new Persisted(
          new UploadedPosition(
              payload.historyId(), payload.index(), position, payload.contiguous()),
          clearedAtPosition);
    } catch (final Exception e) {
      LOG.error(
          "Failed to read upload progress file '{}'; starting without persisted progress",
          target,
          e);
      return Persisted.NONE;
    }
  }

  interface Durability {
    void forceFile(FileChannel channel) throws IOException;

    void flushDirectory(Path directory) throws IOException;
  }

  private record Persisted(@Nullable UploadedPosition progress, long clearedAtPosition) {
    static final Persisted NONE = new Persisted(null, NO_CLEAR_POSITION);
  }

  @JsonInclude(Include.NON_NULL)
  private record PersistedPayload(
      int version,
      @Nullable String destinationId,
      @Nullable String historyId,
      @Nullable Long index,
      @Nullable Long position,
      @Nullable Boolean contiguous,
      @Nullable Long clearedAtPosition) {}
}

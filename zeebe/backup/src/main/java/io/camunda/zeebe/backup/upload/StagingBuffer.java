/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.api.ObjectStore;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ephemeral staging buffer for one {@code .seg} upload: buffers compressed bytes in memory up to
 * {@code spillThresholdBytes}, then spills transparently to a scratch temp file (without {@code
 * fsync}) so large or incompressible segments never pressure JVM heap and use {@link
 * ObjectStore#putStagedFile(String, Path)} (enabling opportunistic multipart uploads without
 * double-charging cold-read throttles).
 *
 * <p>{@link #close()} always deletes the scratch file if one was created.
 */
final class StagingBuffer extends OutputStream {

  static final int DEFAULT_SPILL_THRESHOLD_BYTES = 2 * 1024 * 1024;
  static final String TEMP_FILE_PREFIX = "backup-upload-";
  static final String TEMP_FILE_SUFFIX = ".seg.tmp";
  private static final int FILE_BUFFER_BYTES = 64 * 1024;
  private static final Logger LOG = LoggerFactory.getLogger(StagingBuffer.class);

  private final Path scratchDirectory;
  private final int spillThresholdBytes;
  private final StreamOpener streamOpener;

  private @Nullable ByteArrayOutputStream memoryBuffer;
  private @Nullable Path spilledFile;
  private @Nullable OutputStream fileOut;
  private long totalBytes;
  private boolean closed;

  StagingBuffer(final Path scratchDirectory, final int spillThresholdBytes) {
    this(
        scratchDirectory,
        spillThresholdBytes,
        path -> new BufferedOutputStream(Files.newOutputStream(path), FILE_BUFFER_BYTES));
  }

  StagingBuffer(
      final Path scratchDirectory, final int spillThresholdBytes, final StreamOpener streamOpener) {
    this.scratchDirectory = Objects.requireNonNull(scratchDirectory, "scratchDirectory");
    this.streamOpener = Objects.requireNonNull(streamOpener, "streamOpener");
    if (spillThresholdBytes < 0) {
      throw new IllegalArgumentException(
          "Expected non-negative spillThresholdBytes, got " + spillThresholdBytes);
    }
    this.spillThresholdBytes = spillThresholdBytes;
    memoryBuffer =
        new ByteArrayOutputStream(Math.min(64 * 1024, Math.max(256, spillThresholdBytes)));
  }

  @Override
  public void write(final int b) throws IOException {
    ensureOpen();
    maybeSpill(1);
    if (fileOut != null) {
      fileOut.write(b);
    } else {
      Objects.requireNonNull(memoryBuffer).write(b);
    }
    totalBytes++;
  }

  @Override
  public void write(final byte[] b, final int off, final int len) throws IOException {
    Objects.checkFromIndexSize(off, len, b.length);
    ensureOpen();
    if (len == 0) {
      return;
    }
    maybeSpill(len);
    if (fileOut != null) {
      fileOut.write(b, off, len);
    } else {
      Objects.requireNonNull(memoryBuffer).write(b, off, len);
    }
    totalBytes += len;
  }

  @Override
  public void flush() throws IOException {
    if (fileOut != null) {
      fileOut.flush();
    }
  }

  /** Total staged bytes written so far. */
  long size() {
    return totalBytes;
  }

  boolean isSpilledToFile() {
    return spilledFile != null;
  }

  /**
   * Flushes and uploads the staged payload to {@code objectStore} under {@code key}, using {@link
   * ObjectStore#put(String, byte[])} for in-memory buffers and {@link
   * ObjectStore#putStagedFile(String, Path)} when spilled to disk.
   */
  void uploadTo(final ObjectStore objectStore, final String key) throws IOException {
    Objects.requireNonNull(objectStore, "objectStore");
    Objects.requireNonNull(key, "key");
    ensureOpen();
    if (spilledFile != null) {
      if (fileOut != null) {
        fileOut.close();
        fileOut = null;
      }
      objectStore.putStagedFile(key, spilledFile);
    } else {
      final byte[] bytes = Objects.requireNonNull(memoryBuffer).toByteArray();
      objectStore.put(key, bytes);
    }
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    memoryBuffer = null;
    if (fileOut != null) {
      try {
        fileOut.close();
      } catch (final IOException e) {
        LOG.debug("Failed to close staging file stream '{}'", spilledFile, e);
      } finally {
        fileOut = null;
      }
    }
    if (spilledFile != null) {
      final var toDelete = spilledFile;
      spilledFile = null;
      try {
        Files.deleteIfExists(toDelete);
      } catch (final IOException e) {
        LOG.warn("Failed to delete upload staging scratch file '{}'", toDelete, e);
      }
    }
  }

  private void maybeSpill(final int incomingBytes) throws IOException {
    if (fileOut != null || totalBytes + incomingBytes <= spillThresholdBytes) {
      return;
    }
    Files.createDirectories(scratchDirectory);
    final Path tempFile =
        Files.createTempFile(scratchDirectory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX);
    OutputStream out = null;
    boolean opened = false;
    try {
      out = streamOpener.open(tempFile);
      final var mem = Objects.requireNonNull(memoryBuffer);
      mem.writeTo(out);
      memoryBuffer = null;
      spilledFile = tempFile;
      fileOut = out;
      opened = true;
    } finally {
      if (!opened) {
        if (out != null) {
          try {
            out.close();
          } catch (final IOException ignored) {
            // Best-effort cleanup of failed spill stream
          }
        }
        try {
          Files.deleteIfExists(tempFile);
        } catch (final IOException ignored) {
          // Best-effort cleanup of failed spill file
        }
      }
    }
  }

  private void ensureOpen() throws IOException {
    if (closed) {
      throw new IOException("StagingBuffer is already closed");
    }
  }

  @FunctionalInterface
  interface StreamOpener {
    OutputStream open(Path tempFile) throws IOException;
  }
}

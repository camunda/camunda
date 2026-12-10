/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.localview;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32C;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The file in which a broker keeps its local view of the enabled capabilities, so that the view
 * survives a restart. The file is {@value #FILE_NAME} in the directory it is given.
 *
 * <p>The file holds a header, then the view as a {@link ClusterBehaviorValue}:
 *
 * <pre>
 * [1 byte: format version][8 bytes: CRC32C of the body, little-endian][body]
 * </pre>
 *
 * <p>The file has at most {@value #MAX_FILE_LENGTH} bytes (1 MiB), so that reading a damaged file
 * cannot use up the memory. Reading turns each word of the bitmask into an object, so a full file
 * still takes about 70 MB of memory for a moment. A newer version must keep its files within this
 * limit, or change the format version.
 *
 * <p>Not safe for concurrent writes: write from one thread only.
 */
public final class LocalViewFile {

  static final String FILE_NAME = ".cluster-behavior.meta";
  static final byte VERSION = 1;
  static final int HEADER_LENGTH = Byte.BYTES + Long.BYTES;
  static final int MAX_FILE_LENGTH = 1024 * 1024;

  private static final Logger LOG = LoggerFactory.getLogger(LocalViewFile.class);
  private static final String READ_FAILED_MESSAGE =
      "Expected to read the enabled capabilities from '{}', but {}. Using an empty view instead.";

  private final Path file;
  private final Path tempFile;

  /**
   * @param directory the directory of the file, such as the data directory of the broker. It must
   *     exist.
   */
  public LocalViewFile(final Path directory) {
    // an empty path has no parent to flush after the move, but its absolute form does
    final var absoluteDirectory = directory.toAbsolutePath();
    file = absoluteDirectory.resolve(FILE_NAME);
    tempFile = absoluteDirectory.resolve(FILE_NAME + ".tmp");
  }

  /**
   * Reads the view from the file. Never throws.
   *
   * <p>Returns {@link ClusterBehavior#empty()} if there is no file, as for a new broker or one that
   * ran 8.10 before. Also returns it, and logs an error, if the file cannot be read or does not
   * hold a valid view: for example, if the file is damaged or too large, or was written in a newer
   * format.
   *
   * <p>A file whose checksum matches is trusted to hold a view that {@link #write} wrote. The
   * checksum finds damage, but not a file made on purpose to pass it.
   *
   * @return the view in the file, or the empty view
   */
  public ClusterBehavior read() {
    final byte[] content;
    try (final var input = Files.newInputStream(file)) {
      // one byte past the limit tells a file at the limit from a larger one
      content = input.readNBytes(MAX_FILE_LENGTH + 1);
    } catch (final NoSuchFileException e) {
      return ClusterBehavior.empty();
    } catch (final IOException e) {
      return emptyViewBecause("the file cannot be read", e);
    }

    if (content.length > MAX_FILE_LENGTH) {
      return emptyViewBecause(
          "the file is larger than the limit of %d bytes".formatted(MAX_FILE_LENGTH));
    }
    if (content.length < HEADER_LENGTH) {
      return emptyViewBecause(
          "the file has only %d bytes, fewer than the %d bytes of its header"
              .formatted(content.length, HEADER_LENGTH));
    }
    final var buffer = new UnsafeBuffer(content);
    final byte version = buffer.getByte(0);
    if (version != VERSION) {
      return emptyViewBecause(
          "the file has format version %d, and only format version %d can be read"
              .formatted(Byte.toUnsignedInt(version), VERSION));
    }
    final int bodyLength = content.length - HEADER_LENGTH;
    final long checksum = buffer.getLong(Byte.BYTES, ByteOrder.LITTLE_ENDIAN);
    if (checksum != checksum(content, HEADER_LENGTH, bodyLength)) {
      return emptyViewBecause("the checksum in the header does not match the content of the file");
    }

    try {
      final var value = new ClusterBehaviorValue();
      value.wrap(buffer, HEADER_LENGTH, bodyLength);
      // the decoder reads one view and ignores any bytes after it
      final int valueLength = value.getLength();
      if (valueLength != bodyLength) {
        return emptyViewBecause(
            "the view in the file is %d bytes long, but the file has %d bytes after its header"
                .formatted(valueLength, bodyLength));
      }
      return value.toClusterBehavior();
    } catch (final RuntimeException e) {
      return emptyViewBecause("the content of the file is not a valid view", e);
    }
  }

  /**
   * Replaces the view in the file. When this returns, the new view is on disk. If it throws, the
   * file still holds the previous view, or already holds the new one.
   *
   * @throws IllegalArgumentException if the file would have more than {@value #MAX_FILE_LENGTH}
   *     bytes, so that {@link #read()} could not read the view back. The file is left as it was.
   * @throws IOException if writing fails
   */
  public void write(final ClusterBehavior view) throws IOException {
    final var value = ClusterBehaviorValue.fromClusterBehavior(view);
    final int bodyLength = value.getLength();
    final int fileLength = HEADER_LENGTH + bodyLength;
    if (fileLength > MAX_FILE_LENGTH) {
      throw new IllegalArgumentException(
          "Expected a file of at most %d bytes, but the view needs a file of %d bytes"
              .formatted(MAX_FILE_LENGTH, fileLength));
    }
    final var content = new byte[fileLength];
    final var buffer = new UnsafeBuffer(content);
    value.write(buffer, HEADER_LENGTH);
    buffer.putByte(0, VERSION);
    buffer.putLong(
        Byte.BYTES, checksum(content, HEADER_LENGTH, bodyLength), ByteOrder.LITTLE_ENDIAN);

    // Write the new view to a separate file and then move it over the old one. Writing into the
    // old file directly could leave a half-written file, and so no view at all, after a crash.
    Files.write(
        tempFile,
        content,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.TRUNCATE_EXISTING,
        StandardOpenOption.DSYNC);
    FileUtil.moveDurably(
        tempFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  private ClusterBehavior emptyViewBecause(final String reason) {
    LOG.error(READ_FAILED_MESSAGE, file, reason);
    return ClusterBehavior.empty();
  }

  private ClusterBehavior emptyViewBecause(final String reason, final Exception cause) {
    LOG.error(READ_FAILED_MESSAGE, file, reason, cause);
    return ClusterBehavior.empty();
  }

  private static long checksum(final byte[] bytes, final int offset, final int length) {
    final var checksum = new CRC32C();
    checksum.update(bytes, offset, length);
    return checksum.getValue();
  }
}

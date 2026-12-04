/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed by a local directory. Writes go through a sibling temporary file,
 * fsync, and atomic move so readers never observe partially written objects.
 */
final class FilesystemObjectStore implements ObjectStore {

  private static final String TEMP_SUFFIX = ".objectstore-tmp";
  private static final String DOWNLOAD_TEMP_SUFFIX = ".download-tmp";
  private static final int STREAM_COPY_BUFFER_BYTES = 64 * 1024;

  private final Path root;

  FilesystemObjectStore(final Path root) {
    this.root = root.toAbsolutePath().normalize();
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    final var target = resolve(key);
    final var temp = siblingTemp(target, TEMP_SUFFIX);
    try {
      createParentDirectories(target);
      try (final var channel =
          FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        final var buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      moveAtomically(temp, target);
    } catch (final IOException e) {
      deleteTempQuietly(temp, e);
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    final var target = resolve(key);
    final var temp = siblingTemp(target, TEMP_SUFFIX);
    try {
      if (!Files.exists(file)) {
        throw new NoSuchFileException(file.toString());
      }
      if (!Files.isRegularFile(file)) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      createParentDirectories(target);
      try (final var in = FileChannel.open(file, StandardOpenOption.READ);
          final var out =
              FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        copyChannels(in, out);
        out.force(true);
      }
      moveAtomically(temp, target);
    } catch (final IOException e) {
      deleteTempQuietly(temp, e);
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    final var path = resolve(key);
    if (!Files.isRegularFile(path)) {
      return Optional.empty();
    }
    try {
      return Optional.of(Files.readAllBytes(path));
    } catch (final NoSuchFileException e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
    final var source = resolve(key);
    if (!Files.isRegularFile(source)) {
      return false;
    }
    final var normalizedTarget = target.toAbsolutePath().normalize();
    final var temp = siblingTemp(normalizedTarget, DOWNLOAD_TEMP_SUFFIX);
    try (final var in = FileChannel.open(source, StandardOpenOption.READ)) {
      createParentDirectories(normalizedTarget);
      try (final var out =
          FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        copyChannels(in, out);
      }
      moveAtomically(temp, normalizedTarget);
      return true;
    } catch (final NoSuchFileException e) {
      deleteTempQuietly(temp, e);
      return false;
    } catch (final IOException e) {
      deleteTempQuietly(temp, e);
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    final var path = resolve(key);
    if (!Files.isRegularFile(path)) {
      return Optional.empty();
    }
    try {
      return Optional.of(Files.newInputStream(path));
    } catch (final NoSuchFileException e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var path = resolve(key);
    if (!Files.isRegularFile(path)) {
      return Optional.empty();
    }
    try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      final var buffer = ByteBuffer.allocate(length);
      long position = offset;
      while (buffer.hasRemaining()) {
        final int read = channel.read(buffer, position);
        if (read < 0) {
          break;
        }
        position += read;
      }
      return Optional.of(Arrays.copyOf(buffer.array(), buffer.position()));
    } catch (final NoSuchFileException e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var path = resolve(key);
    if (!Files.isRegularFile(path)) {
      return Optional.empty();
    }
    FileChannel channel = null;
    try {
      channel = FileChannel.open(path, StandardOpenOption.READ);
      final long fileSize = channel.size();
      if (offset >= fileSize) {
        channel.close();
        return Optional.of(InputStream.nullInputStream());
      }
      final long remaining = Math.min(length, fileSize - offset);
      return Optional.of(new BoundedFileChannelInputStream(channel, offset, remaining));
    } catch (final NoSuchFileException e) {
      closeQuietly(channel, e);
      return Optional.empty();
    } catch (final IOException e) {
      closeQuietly(channel, e);
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    final var path = resolve(key);
    try {
      if (!Files.isRegularFile(path)) {
        return Optional.empty();
      }
      return Optional.of(
          new StoredObject(key, Files.size(path), Files.getLastModifiedTime(path).toInstant()));
    } catch (final NoSuchFileException e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);

    // Only the directory portion of the prefix can narrow the filesystem walk.
    final int lastSlash = prefix.lastIndexOf('/');
    final var start = lastSlash < 0 ? root : resolveDirectory(prefix.substring(0, lastSlash));
    if (!Files.isDirectory(start)) {
      return List.of();
    }

    final var result = new ArrayList<StoredObject>();
    try (final Stream<Path> walk = Files.walk(start)) {
      walk.filter(Files::isRegularFile)
          .filter(p -> !p.getFileName().toString().endsWith(TEMP_SUFFIX))
          .map(p -> root.relativize(p).toString().replace(File.separatorChar, '/'))
          .filter(k -> k.startsWith(prefix))
          .filter(k -> startAfter == null || k.compareTo(startAfter) > 0)
          .sorted()
          .limit(limit)
          .forEach(
              k -> {
                final var path = resolve(k);
                try {
                  result.add(
                      new StoredObject(
                          k, Files.size(path), Files.getLastModifiedTime(path).toInstant()));
                } catch (final NoSuchFileException ignored) {
                  // deleted concurrently
                } catch (final IOException e) {
                  throw new UncheckedIOException(e);
                }
              });
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return result;
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    try {
      final var path = resolve(key);
      if (!Files.isDirectory(path)) {
        Files.deleteIfExists(path);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validatePrefix(prefix);
    for (final var object : list(prefix, null, Integer.MAX_VALUE)) {
      try {
        Files.deleteIfExists(resolve(object.key()));
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private Path resolve(final String key) {
    final var path = root.resolve(key).normalize();
    if (!path.startsWith(root) || path.equals(root)) {
      throw new IllegalArgumentException("Key escapes base path: " + key);
    }
    return path;
  }

  private Path resolveDirectory(final String relativeDir) {
    final var path = root.resolve(relativeDir).normalize();
    if (!path.startsWith(root)) {
      throw new IllegalArgumentException("Prefix escapes base path: " + relativeDir);
    }
    return path;
  }

  private static Path siblingTemp(final Path target, final String suffix) {
    return target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + suffix);
  }

  private static void createParentDirectories(final Path target) throws IOException {
    final var parent = target.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
  }

  private static void moveAtomically(final Path temp, final Path target) throws IOException {
    try {
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (final AtomicMoveNotSupportedException ignored) {
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void copyChannels(final FileChannel in, final FileChannel out) throws IOException {
    final var buffer = ByteBuffer.allocate(STREAM_COPY_BUFFER_BYTES);
    while (in.read(buffer) >= 0) {
      buffer.flip();
      while (buffer.hasRemaining()) {
        out.write(buffer);
      }
      buffer.clear();
    }
  }

  private static void deleteTempQuietly(final Path temp, final IOException cause) {
    try {
      Files.deleteIfExists(temp);
    } catch (final IOException suppressed) {
      cause.addSuppressed(suppressed);
    }
  }

  private static void closeQuietly(final @Nullable FileChannel channel, final IOException cause) {
    if (channel != null) {
      try {
        channel.close();
      } catch (final IOException suppressed) {
        cause.addSuppressed(suppressed);
      }
    }
  }

  /** Streams a bounded byte range directly from an open {@link FileChannel}. */
  private static final class BoundedFileChannelInputStream extends InputStream {

    private final FileChannel channel;
    private long position;
    private long remaining;
    private boolean closed;

    private BoundedFileChannelInputStream(
        final FileChannel channel, final long offset, final long length) {
      this.channel = channel;
      position = offset;
      remaining = length;
    }

    @Override
    public int read() throws IOException {
      final var one = new byte[1];
      final int n = read(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (closed) {
        throw new IOException("Stream closed");
      }
      if (len == 0) {
        return 0;
      }
      if (remaining == 0) {
        return -1;
      }
      final int toRead = (int) Math.min(len, remaining);
      final int n = channel.read(ByteBuffer.wrap(b, off, toRead), position);
      if (n < 0) {
        remaining = 0;
        return -1;
      }
      position += n;
      remaining -= n;
      return n;
    }

    @Override
    public void close() throws IOException {
      if (!closed) {
        closed = true;
        channel.close();
      }
    }
  }
}

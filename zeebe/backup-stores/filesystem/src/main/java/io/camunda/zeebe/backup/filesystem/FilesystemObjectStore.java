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
import io.camunda.zeebe.util.FileUtil;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed by a local directory, mapping each key directly to the file {@code
 * <basePath>/<key>} so backups stay inspectable with standard tools. The directory is trusted: it
 * is owned by the operator, and anyone able to modify it can already change the backups directly.
 *
 * <p>Writes are staged in the reserved {@value #STAGING_DIRECTORY} directory under the base path,
 * fsynced, and published with an atomic move, so readers never observe partially written objects
 * and staging files never appear as objects. Keys whose first segment is {@value
 * #STAGING_DIRECTORY} are rejected. Staging files left behind by a crash are removed once they are
 * older than {@link #STALE_STAGING_AGE} when a store is created. Deleting an object also removes
 * directories left empty by it.
 *
 * <p>Because keys map directly to paths, an object cannot coexist with objects below it ({@code
 * p/a} and {@code p/a/b} need {@code p/a} to be both a file and a directory), and keys differing
 * only by case refer to the same object on case-insensitive filesystems. Portable callers avoid
 * both, as documented on {@link ObjectStore}.
 */
final class FilesystemObjectStore implements ObjectStore {

  static final String STAGING_DIRECTORY = ".objectstore-staging";
  static final Duration STALE_STAGING_AGE = Duration.ofDays(1);

  private static final int DELETE_PAGE_SIZE = 1000;
  private static final int MAX_PUBLISH_ATTEMPTS = 5;

  private final Path root;
  private final Path staging;

  FilesystemObjectStore(final Path basePath) throws IOException {
    root = basePath.toAbsolutePath().normalize();
    staging = root.resolve(STAGING_DIRECTORY);
    createDirectoriesDurably(staging);
    deleteStaleStagingFiles(Instant.now().minus(STALE_STAGING_AGE));
  }

  @Override
  public void put(final String key, final byte[] content) {
    final var target = resolveKey(key);
    Objects.requireNonNull(content, "content");
    publish(target, staged -> Files.write(staged, content, StandardOpenOption.CREATE_NEW));
  }

  @Override
  public void putFile(final String key, final Path file) {
    final var target = resolveKey(key);
    Objects.requireNonNull(file, "file");
    publish(target, staged -> Files.copy(file, staged));
  }

  @Override
  public Optional<byte[]> get(final String key) {
    try (final var channel = openObject(resolveKey(key))) {
      if (channel == null) {
        return Optional.empty();
      }
      final long size = channel.size();
      if (size > Integer.MAX_VALUE) {
        throw new IOException("Object %s is too large to read into memory".formatted(key));
      }
      return Optional.of(read(channel, 0, (int) size));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    final var source = resolveKey(key);
    Objects.requireNonNull(target, "target");
    try {
      if (!isObject(source)) {
        return false;
      }
      final var normalizedTarget = target.toAbsolutePath().normalize();
      Files.createDirectories(FileUtil.requireParent(normalizedTarget));
      // Downloads are intentionally not fsynced, like the cloud stores: a restore interrupted by a
      // crash starts over from scratch. A target inside the store stages in the staging directory
      // so the temporary file never shows up as an object.
      final var temp =
          normalizedTarget.startsWith(root)
              ? newStagingFile()
              : ObjectStore.temporarySibling(normalizedTarget);
      try {
        Files.copy(source, temp);
        Files.move(
            temp,
            normalizedTarget,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
      } catch (final IOException e) {
        deleteQuietly(temp, e);
        throw e;
      }
      return true;
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    return openObjectStream(resolveKey(key), 0, Long.MAX_VALUE);
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    final var path = resolveKey(key);
    ObjectStore.validateRange(offset, length);
    try (final var channel = openObject(path)) {
      if (channel == null) {
        return Optional.empty();
      }
      final long available = Math.max(0, channel.size() - offset);
      return Optional.of(read(channel, offset, (int) Math.min(length, available)));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    final var path = resolveKey(key);
    ObjectStore.validateRange(offset, length);
    return openObjectStream(path, offset, length);
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    try {
      final var attributes = attributesOf(resolveKey(key));
      return attributes != null && attributes.isRegularFile()
          ? Optional.of(storedObject(key, attributes))
          : Optional.empty();
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  /**
   * Directory reads are unordered. In a flat directory of files each page scans the directory but
   * sorts only a page-sized window. Empty directories or concurrent removals can grow the window to
   * O(N) names over O(log N) scans. Listing all N files with page size P still reads O(N ×
   * ceil(N/P)) entries; maintenance callers should use large pages or a single listing when the
   * result fits in memory.
   */
  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);

    // Only the directory portion of the prefix narrows where the walk starts.
    final var directoryPrefix = prefix.substring(0, prefix.lastIndexOf('/') + 1);
    final var result = new ArrayList<StoredObject>();
    if (isReserved(directoryPrefix)) {
      return result;
    }
    try {
      final var namePrefix = prefix.substring(directoryPrefix.length());
      new Listing(startAfter, limit, result)
          .visit(root.resolve(directoryPrefix), directoryPrefix, namePrefix);
    } catch (final IOException e) {
      throw unchecked(e);
    }
    return result;
  }

  @Override
  public void delete(final String key) {
    delete(Collections.singletonList(key));
  }

  @Override
  public void delete(final Collection<String> keys) {
    final var paths = keys.stream().map(this::resolveKey).toList();
    final Set<Path> parents = new HashSet<>();
    try (final Closeable cleanup = () -> pruneAndFlush(parents)) {
      for (final var path : paths) {
        if (isObject(path) && Files.deleteIfExists(path)) {
          parents.add(FileUtil.requireParent(path));
        }
      }
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    @Nullable String startAfter = null;
    List<StoredObject> page;
    do {
      page = list(prefix, startAfter, DELETE_PAGE_SIZE);
      if (!page.isEmpty()) {
        deleteObjects(page);
        startAfter = page.getLast().key();
      }
    } while (page.size() == DELETE_PAGE_SIZE);
  }

  /** Prunes empty directories and flushes each surviving directory once per batch. */
  private void pruneAndFlush(final Set<Path> parents) throws IOException {
    final Set<Path> survivors = new HashSet<>();
    for (final var parent : parents) {
      survivors.add(pruneEmptyDirectories(parent));
    }
    for (final var survivor : survivors) {
      flushIfExists(survivor);
    }
  }

  private void deleteObjects(final List<StoredObject> objects) {
    final Set<Path> parents = new HashSet<>();
    try (final Closeable cleanup = () -> pruneAndFlush(parents)) {
      for (final var object : objects) {
        final var path = root.resolve(object.key());
        Files.deleteIfExists(path);
        parents.add(FileUtil.requireParent(path));
      }
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  /**
   * Deletes {@code directory} and its ancestors below {@link #root} while they are empty, and
   * returns the deepest directory that was left in place, whose entries changed last.
   */
  private Path pruneEmptyDirectories(final Path directory) throws IOException {
    var current = directory;
    while (!current.equals(root)) {
      try {
        Files.delete(current);
      } catch (final DirectoryNotEmptyException | NoSuchFileException e) {
        return current;
      }
      current = FileUtil.requireParent(current);
    }
    return root;
  }

  /**
   * Stages content via {@code writer}, fsyncs it, atomically moves it to {@code target}, and
   * flushes the target's directory so the published object survives a host crash.
   */
  private void publish(final Path target, final StagingWriter writer) {
    final var staged = newStagingFile();
    try {
      writer.write(staged);
      FileUtil.flush(staged);
      moveIntoPlace(staged, target);
      flushIfExists(FileUtil.requireParent(target));
    } catch (final IOException e) {
      deleteQuietly(staged, e);
      throw unchecked(e);
    }
  }

  /**
   * Moves {@code staged} to {@code target}, creating missing parent directories and retrying if a
   * concurrent delete prunes a parent directory between creating it and the move.
   */
  private static void moveIntoPlace(final Path staged, final Path target) throws IOException {
    final var parent = FileUtil.requireParent(target);
    for (int attempt = 1; ; attempt++) {
      try {
        createDirectoriesDurably(parent);
        Files.move(
            staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return;
      } catch (final NoSuchFileException e) {
        if (attempt == MAX_PUBLISH_ATTEMPTS || !Files.exists(staged)) {
          throw e;
        }
      }
    }
  }

  /**
   * Creates the missing directories of {@code directory} top-down and flushes the parent of each
   * created one, so directories that already exist cost a single lookup and no fsync. A directory
   * created concurrently by another writer is flushed too, since that writer may not have flushed
   * it yet.
   */
  private static void createDirectoriesDurably(final Path directory) throws IOException {
    final var missing = new ArrayDeque<Path>();
    for (var current = directory;
        current != null && !Files.isDirectory(current);
        current = current.getParent()) {
      missing.push(current);
    }
    for (final var next : missing) {
      try {
        Files.createDirectory(next);
      } catch (final FileAlreadyExistsException e) {
        if (!Files.isDirectory(next)) {
          throw e;
        }
      }
      FileUtil.flushDirectory(next.getParent());
    }
  }

  private void deleteStaleStagingFiles(final Instant staleBefore) throws IOException {
    try (final var entries = Files.newDirectoryStream(staging)) {
      for (final var entry : entries) {
        final var attributes = attributesOf(entry);
        if (attributes != null
            && attributes.isRegularFile()
            && attributes.lastModifiedTime().toInstant().isBefore(staleBefore)) {
          Files.deleteIfExists(entry);
        }
      }
    } catch (final DirectoryIteratorException e) {
      throw e.getCause();
    }
  }

  /** Validates the key, rejects the reserved staging directory, and resolves it below root. */
  private Path resolveKey(final String key) {
    ObjectStore.validateKey(key);
    if (isReserved(key)) {
      throw new IllegalArgumentException(
          "Invalid object key '%s', the prefix '%s' is reserved by the filesystem store"
              .formatted(key, STAGING_DIRECTORY));
    }
    return root.resolve(key);
  }

  private static boolean isReserved(final String keyOrPrefix) {
    return keyOrPrefix.equals(STAGING_DIRECTORY) || keyOrPrefix.startsWith(STAGING_DIRECTORY + "/");
  }

  private Path newStagingFile() {
    return staging.resolve(UUID.randomUUID() + ".tmp");
  }

  private Optional<InputStream> openObjectStream(
      final Path path, final long offset, final long length) {
    try {
      final var channel = openObject(path);
      return channel == null
          ? Optional.empty()
          : Optional.of(new FileChannelRangeInputStream(channel, offset, length));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  /** Opens the object for reading, or returns {@code null} if there is no object at the path. */
  private static @Nullable FileChannel openObject(final Path path) throws IOException {
    if (!isObject(path)) {
      return null;
    }
    try {
      return FileChannel.open(path, StandardOpenOption.READ);
    } catch (final NoSuchFileException e) {
      return null;
    }
  }

  private static boolean isObject(final Path path) throws IOException {
    final var attributes = attributesOf(path);
    return attributes != null && attributes.isRegularFile();
  }

  private static @Nullable BasicFileAttributes attributesOf(final Path path) throws IOException {
    try {
      return Files.readAttributes(path, BasicFileAttributes.class);
    } catch (final NoSuchFileException e) {
      return null;
    }
  }

  /** Flushes {@code directory}, unless a concurrent delete already pruned it. */
  private static void flushIfExists(final Path directory) throws IOException {
    try {
      FileUtil.flushDirectory(directory);
    } catch (final NoSuchFileException ignored) {
      // Whoever pruned it flushed its surviving parent.
    }
  }

  private static StoredObject storedObject(final String key, final BasicFileAttributes attributes) {
    return new StoredObject(key, attributes.size(), attributes.lastModifiedTime().toInstant());
  }

  private static byte[] read(final FileChannel channel, final long offset, final int length)
      throws IOException {
    final var buffer = ByteBuffer.allocate(length);
    long position = offset;
    while (buffer.hasRemaining()) {
      final int read = channel.read(buffer, position);
      if (read < 0) {
        break;
      }
      position += read;
    }
    return buffer.hasRemaining()
        ? Arrays.copyOf(buffer.array(), buffer.position())
        : buffer.array();
  }

  private static void deleteQuietly(final Path path, final IOException cause) {
    try {
      Files.deleteIfExists(path);
    } catch (final IOException suppressed) {
      cause.addSuppressed(suppressed);
    }
  }

  /**
   * Wraps an I/O failure per the {@link ObjectStore} contract: interrupted channel operations
   * restore the interrupt flag and surface as an {@link InterruptedIOException}.
   */
  private static UncheckedIOException unchecked(final IOException e) {
    return new UncheckedIOException(asInterruptedIfInterrupted(e));
  }

  private static IOException asInterruptedIfInterrupted(final IOException e) {
    if (e instanceof InterruptedIOException) {
      Thread.currentThread().interrupt();
      return e;
    }
    if (e instanceof ClosedByInterruptException) {
      Thread.currentThread().interrupt();
      final var interrupted = new InterruptedIOException("Interrupted during file I/O");
      interrupted.initCause(e);
      return interrupted;
    }
    return e;
  }

  @FunctionalInterface
  private interface StagingWriter {
    void write(Path staged) throws IOException;
  }

  /**
   * One cursor-aware, depth-first walk for {@link #list(String, String, int)}. It visits each
   * directory's entries in key order, skips entries and subtrees entirely before {@code startAfter}
   * or outside {@code prefix} without reading their attributes, stops as soon as the page is full,
   * and skips entries deleted concurrently.
   *
   * <p>Names are visited in UTF-8 order, which equals key order except that a directory {@code d}
   * sorts as {@code d/}: after the names continuing {@code d} with a character below {@code /}
   * (such as {@code d-x} or {@code d.x}), which directly follow {@code d} in name order. A
   * directory is therefore deferred until those names have been visited.
   */
  private final class Listing {

    private final @Nullable String startAfter;
    private final int limit;
    private final List<StoredObject> result;

    private Listing(
        final @Nullable String startAfter, final int limit, final List<StoredObject> result) {
      this.startAfter = startAfter;
      this.limit = limit;
      this.result = result;
    }

    /** Only the starting directory needs a name filter; matching subtrees qualify in full. */
    private void visit(final Path directory, final String keyPrefix, final String namePrefix)
        throws IOException {
      final String cursor;
      if (startAfter == null || ObjectStore.compareKeysUtf8(keyPrefix, startAfter) > 0) {
        cursor = null;
      } else if (startAfter.startsWith(keyPrefix)) {
        cursor = startAfter.substring(keyPrefix.length());
      } else {
        return; // every key below keyPrefix sorts before startAfter
      }

      final var deferredDirectories = new ArrayDeque<String>();
      // Include the cursor itself (it could be a directory).
      long windowSize = Math.max(64, (long) limit + 1);
      String afterName = null;
      while (result.size() < limit) {
        final var names = candidateNames(directory, namePrefix, cursor, afterName, windowSize);
        for (final var name : names) {
          while (!deferredDirectories.isEmpty()
              && !continuesBeforeSeparator(name, deferredDirectories.peek())) {
            visitDirectory(directory, keyPrefix, deferredDirectories.pop());
          }
          if (result.size() == limit) {
            return;
          }
          final var attributes = attributesOf(directory.resolve(name));
          if (attributes == null) {
            continue; // deleted concurrently
          }
          if (attributes.isDirectory()) {
            deferredDirectories.push(name);
          } else if (attributes.isRegularFile()
              && (cursor == null || ObjectStore.compareKeysUtf8(name, cursor) > 0)) {
            result.add(storedObject(keyPrefix + name, attributes));
          }
        }
        if (names.size() < windowSize) {
          break;
        }
        afterName = names.getLast();
        // Each refill scans the entire directory. Double the window to avoid quadratic reads
        // when many consecutive names are empty directories.
        windowSize *= 2;
      }
      while (!deferredDirectories.isEmpty()) {
        visitDirectory(directory, keyPrefix, deferredDirectories.pop());
      }
    }

    private void visitDirectory(final Path parent, final String keyPrefix, final String name)
        throws IOException {
      if (result.size() < limit) {
        visit(parent.resolve(name), keyPrefix + name + "/", "");
      }
    }

    /**
     * Directory streams have no portable ordering or restart cursor. Scan the directory but keep
     * only the smallest window of matching names after {@code afterName} in a max-heap. Only these
     * names need sorting. Refill if skipped entries leave the object page short.
     */
    private List<String> candidateNames(
        final Path directory,
        final String namePrefix,
        final @Nullable String cursor,
        final @Nullable String afterName,
        final long windowSize)
        throws IOException {
      final var smallest = new PriorityQueue<String>((a, b) -> ObjectStore.compareKeysUtf8(b, a));
      try (final var entries = Files.newDirectoryStream(directory)) {
        for (final var entry : entries) {
          final var name = entry.getFileName().toString();
          if (directory.equals(root) && name.equals(STAGING_DIRECTORY)) {
            continue;
          }
          if ((afterName != null && ObjectStore.compareKeysUtf8(name, afterName) <= 0)
              || !name.startsWith(namePrefix)
              || (cursor != null && !mayFollow(name, cursor))) {
            continue;
          }
          if (smallest.size() < windowSize) {
            smallest.add(name);
          } else if (ObjectStore.compareKeysUtf8(name, smallest.element()) < 0) {
            smallest.remove();
            smallest.add(name);
          }
        }
      } catch (final NoSuchFileException | NotDirectoryException e) {
        return List.of();
      } catch (final DirectoryIteratorException e) {
        final var cause = e.getCause();
        if (cause instanceof NoSuchFileException || cause instanceof NotDirectoryException) {
          return List.of();
        }
        throw cause;
      }
      final var names = new ArrayList<>(smallest);
      names.sort(ObjectStore::compareKeysUtf8);
      return names;
    }

    /**
     * Whether the file {@code name} or a key below the directory {@code name} may sort after {@code
     * cursor}. The file sorts before {@code name/} and every key below the directory starts with
     * {@code name/}, so none of them sorts after the cursor if {@code name/} sorts before it
     * without being a prefix of it.
     */
    private static boolean mayFollow(final String name, final String cursor) {
      // Compare the implicit trailing slash without allocating another string per entry.
      return ObjectStore.compareKeysUtf8(name, cursor) >= 0
          || (cursor.startsWith(name) && cursor.charAt(name.length()) <= '/');
    }

    /**
     * Whether {@code name} continues {@code directoryName} with a character sorting before {@code
     * /}, so it sorts before the directory's key {@code directoryName/}.
     */
    private static boolean continuesBeforeSeparator(final String name, final String directoryName) {
      return name.length() > directoryName.length()
          && name.startsWith(directoryName)
          && name.charAt(directoryName.length()) < '/';
    }
  }

  /** Streams a bounded byte range directly from an open {@link FileChannel}. */
  private static final class FileChannelRangeInputStream extends InputStream {

    private final FileChannel channel;
    private long position;
    private long remaining;

    private FileChannelRangeInputStream(
        final FileChannel channel, final long offset, final long length) {
      this.channel = channel;
      position = offset;
      remaining = length;
    }

    @Override
    public int read() throws IOException {
      final var one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (!channel.isOpen()) {
        throw new IOException("Stream closed");
      }
      if (len == 0) {
        return 0;
      }
      if (remaining == 0) {
        return -1;
      }
      final int read;
      try {
        read = channel.read(ByteBuffer.wrap(b, off, (int) Math.min(len, remaining)), position);
      } catch (final IOException e) {
        throw asInterruptedIfInterrupted(e);
      }
      if (read < 0) {
        remaining = 0;
        return -1;
      }
      position += read;
      remaining -= read;
      return read;
    }

    @Override
    public void close() throws IOException {
      channel.close();
    }
  }
}

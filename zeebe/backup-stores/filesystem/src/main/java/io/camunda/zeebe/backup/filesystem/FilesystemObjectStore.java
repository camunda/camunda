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
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed by a local directory, mapping each key directly to the file {@code
 * <basePath>/<key>} so backups stay inspectable with standard tools.
 *
 * <p>Writes are staged in the reserved {@value #STAGING_DIRECTORY} directory under the base path,
 * fsynced, and published with a durable atomic move, so readers never observe partially written
 * objects and staging files never appear as objects. Keys whose first segment is {@value
 * #STAGING_DIRECTORY} are rejected. Staging files left behind by a crash are removed once they are
 * older than {@link #STALE_STAGING_AGE} when a store is created.
 *
 * <p>Symbolic links below the base path are rejected rather than followed; on POSIX filesystems
 * that support {@link SecureDirectoryStream}, reads, writes, deletions, listings, and staging use
 * directory-handle-relative operations so ancestor symlink swaps cannot escape the base path and
 * empty-directory pruning cannot remove a regular file. Deleting an object also removes directories
 * left empty by it.
 *
 * <p>Because keys map directly to paths, an object cannot coexist with objects below it: {@code
 * p/a} and {@code p/a/b} need {@code p/a} to be both a file and a directory, so writing the second
 * one fails until the first one is deleted. Cloud object stores do not have this limitation.
 */
final class FilesystemObjectStore implements ObjectStore {

  static final String STAGING_DIRECTORY = ".objectstore-staging";
  static final Duration STALE_STAGING_AGE = Duration.ofDays(1);

  private static final int COPY_BUFFER_BYTES = 64 * 1024;
  private static final int DELETE_PAGE_SIZE = 1000;
  private static final int MAX_PUBLISH_ATTEMPTS = 5;
  private static final Set<OpenOption> READ_NOFOLLOW =
      Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
  private static final Set<OpenOption> CREATE_NEW_WRITE_NOFOLLOW =
      Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

  private final Path root;
  private final Path staging;

  FilesystemObjectStore(final Path basePath) {
    try {
      createBasePathDurably(basePath);
      root = basePath.toRealPath();
      final var rootParent = root.getParent();
      if (rootParent != null) {
        FileUtil.flushDirectory(rootParent);
      }
      staging = root.resolve(STAGING_DIRECTORY);
      ensureStagingDirectory();
      FileUtil.flushDirectory(root);
      deleteStaleStagingFiles(Instant.now().minus(STALE_STAGING_AGE));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public void put(final String key, final byte[] content) {
    final var segments = splitValidatedKey(key);
    Objects.requireNonNull(content, "content");
    final var tempName = stagingFileName();
    try {
      try (final var stagingDir = openStagingDirectory();
          final var out = openNewStagingFile(stagingDir, tempName)) {
        final var buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining()) {
          out.write(buffer);
        }
        out.force(true);
      }
      publish(tempName, segments);
    } catch (final IOException e) {
      deleteStagingQuietly(tempName, e);
      throw unchecked(e);
    }
  }

  @Override
  public void putFile(final String key, final Path file) {
    final var segments = splitValidatedKey(key);
    Objects.requireNonNull(file, "file");
    final var tempName = stagingFileName();
    try {
      if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      try (final var in = FileChannel.open(file, StandardOpenOption.READ);
          final var stagingDir = openStagingDirectory();
          final var out = openNewStagingFile(stagingDir, tempName)) {
        copy(in, out);
        out.force(true);
      }
      publish(tempName, segments);
    } catch (final IOException e) {
      deleteStagingQuietly(tempName, e);
      throw unchecked(e);
    }
  }

  @Override
  public Optional<byte[]> get(final String key) {
    final var segments = splitValidatedKey(key);
    try (final var channel = openObject(segments)) {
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
    final var segments = splitValidatedKey(key);
    Objects.requireNonNull(target, "target");
    try (final var in = openObject(segments)) {
      if (in == null) {
        return false;
      }
      final var normalizedTarget = target.toAbsolutePath().normalize();
      final var targetParent = FileUtil.requireParent(normalizedTarget);
      Files.createDirectories(targetParent);
      // Resolve the parent through symlinks so downloads targeting a symlink into the store still
      // stage outside the visible key namespace.
      final var realParent = targetParent.toRealPath();
      final var resolvedTarget = realParent.resolve(normalizedTarget.getFileName());
      final boolean insideStore = realParent.startsWith(root);
      final var temp =
          insideStore
              ? staging.resolve(stagingFileName())
              : ObjectStore.temporarySibling(resolvedTarget);
      try {
        if (insideStore) {
          try (final var stagingDir = openStagingDirectory();
              final var out = openNewStagingFile(stagingDir, temp.getFileName().toString())) {
            copy(in, out);
          }
        } else {
          try (final var out = openNewFile(temp)) {
            copy(in, out);
          }
        }
        Files.move(
            temp,
            resolvedTarget,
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
    final var segments = splitValidatedKey(key);
    try {
      final var channel = openObject(segments);
      return channel == null
          ? Optional.empty()
          : Optional.of(new FileChannelRangeInputStream(channel, 0, Long.MAX_VALUE));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    final var segments = splitValidatedKey(key);
    ObjectStore.validateRange(offset, length);
    try (final var channel = openObject(segments)) {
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
    final var segments = splitValidatedKey(key);
    ObjectStore.validateRange(offset, length);
    try {
      final var channel = openObject(segments);
      return channel == null
          ? Optional.empty()
          : Optional.of(new FileChannelRangeInputStream(channel, offset, length));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    final var segments = splitValidatedKey(key);
    try {
      final var attributes = readObjectAttributes(segments);
      if (attributes == null || !attributes.isRegularFile()) {
        return Optional.empty();
      }
      return Optional.of(storedObject(key, attributes));
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);

    // Only the directory portion of the prefix narrows the traversal start.
    final var directoryPrefix = prefix.substring(0, prefix.lastIndexOf('/') + 1);
    final var result = new ArrayList<StoredObject>();
    if (directoryPrefix.startsWith(STAGING_DIRECTORY + "/")) {
      return result;
    }
    try {
      final var listing = new Listing(prefix, startAfter, limit, result);
      if (directoryPrefix.isEmpty()) {
        try (final var rootDir = openDirectory(root)) {
          listing.visit(rootDir, root, "");
        }
      } else {
        final var dirSegments =
            directoryPrefix.substring(0, directoryPrefix.length() - 1).split("/");
        try (final var startHandle = openExistingDirectory(dirSegments)) {
          if (startHandle != null) {
            listing.visit(startHandle.stream(), startHandle.path(), directoryPrefix);
          }
        }
      }
    } catch (final IOException e) {
      throw unchecked(e);
    }
    return result;
  }

  @Override
  public void delete(final String key) {
    final var segments = splitValidatedKey(key);
    try {
      deleteObjectFile(segments);
    } catch (final IOException e) {
      throw unchecked(e);
    }
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    String startAfter = null;
    List<StoredObject> page;
    do {
      page = list(prefix, startAfter, DELETE_PAGE_SIZE);
      for (final var object : page) {
        try {
          deleteObjectFile(object.key().split("/"));
        } catch (final IOException e) {
          throw unchecked(e);
        }
      }
      startAfter = page.isEmpty() ? startAfter : page.getLast().key();
    } while (page.size() == DELETE_PAGE_SIZE);
  }

  /** Creates any missing base-path directories from top down, flushing each parent directory. */
  private static void createBasePathDurably(final Path basePath) throws IOException {
    final var absolute = basePath.toAbsolutePath().normalize();
    final var missing = new ArrayDeque<Path>();
    var cursor = absolute;
    while (cursor != null && !Files.exists(cursor)) {
      missing.push(cursor);
      cursor = cursor.getParent();
    }
    while (!missing.isEmpty()) {
      final var next = missing.pop();
      try {
        Files.createDirectory(next);
      } catch (final FileAlreadyExistsException ignored) {
        if (!Files.isDirectory(next)) {
          throw new NotDirectoryException(next.toString());
        }
      }
      final var parent = next.getParent();
      if (parent != null) {
        FileUtil.flushDirectory(parent);
      }
    }
    if (!Files.isDirectory(absolute)) {
      throw new NotDirectoryException(absolute.toString());
    }
  }

  /** Creates the staging directory if absent and rejects a symlink or non-directory at its path. */
  private void ensureStagingDirectory() throws IOException {
    var attributes = attributesOf(staging);
    if (attributes == null) {
      try {
        Files.createDirectory(staging);
        return;
      } catch (final FileAlreadyExistsException ignored) {
        attributes = attributesOf(staging);
      }
    }
    if (attributes == null) {
      throw new NoSuchFileException(staging.toString());
    }
    if (attributes.isSymbolicLink()) {
      throw symbolicLinkNotSupported(staging);
    }
    if (!attributes.isDirectory()) {
      throw new NotDirectoryException(staging.toString());
    }
  }

  /** Validates the key and splits it into its non-empty path segments. */
  private String[] splitValidatedKey(final String key) {
    ObjectStore.validateKey(key);
    if (key.equals(STAGING_DIRECTORY) || key.startsWith(STAGING_DIRECTORY + "/")) {
      throw new IllegalArgumentException(
          "Invalid object key '%s', the prefix '%s' is reserved by the filesystem store"
              .formatted(key, STAGING_DIRECTORY));
    }
    return key.split("/");
  }

  private static String stagingFileName() {
    return UUID.randomUUID() + ".tmp";
  }

  /**
   * Opens a directory handle for the staging directory relative to {@link #root} without following
   * symbolic links.
   */
  private DirectoryStream<Path> openStagingDirectory() throws IOException {
    try (final var rootDir = openDirectory(root)) {
      if (rootDir instanceof final SecureDirectoryStream<Path> secureRoot) {
        return openSecureChildDirectory(secureRoot, root, STAGING_DIRECTORY);
      }
    }
    ensureStagingDirectory();
    return Files.newDirectoryStream(staging);
  }

  private FileChannel openNewStagingFile(
      final DirectoryStream<Path> stagingDir, final String tempName) throws IOException {
    if (stagingDir instanceof final SecureDirectoryStream<Path> secureStaging) {
      final var channel =
          secureStaging.newByteChannel(Path.of(tempName), CREATE_NEW_WRITE_NOFOLLOW);
      if (channel instanceof final FileChannel fileChannel) {
        return fileChannel;
      }
      channel.close();
    }
    return openNewFile(staging.resolve(tempName));
  }

  private @Nullable BasicFileAttributes readObjectAttributes(final String[] segments)
      throws IOException {
    final var parentSegments = Arrays.copyOf(segments, segments.length - 1);
    final var fileName = segments[segments.length - 1];
    try (final var parent = openExistingDirectory(parentSegments)) {
      if (parent == null) {
        return null;
      }
      return readChildAttributes(parent.stream(), parent.path(), fileName);
    }
  }

  /** Opens the object file for reading without following symlinks, or returns {@code null}. */
  private @Nullable FileChannel openObject(final String[] segments) throws IOException {
    final var parentSegments = Arrays.copyOf(segments, segments.length - 1);
    final var fileName = segments[segments.length - 1];
    try (final var parent = openExistingDirectory(parentSegments)) {
      if (parent == null) {
        return null;
      }
      if (parent.stream() instanceof final SecureDirectoryStream<Path> secureParent) {
        final var attributes = readChildAttributes(secureParent, parent.path(), fileName);
        if (attributes == null || !attributes.isRegularFile()) {
          return null;
        }
        try {
          final SeekableByteChannel channel =
              secureParent.newByteChannel(Path.of(fileName), READ_NOFOLLOW);
          if (channel instanceof final FileChannel fileChannel) {
            return fileChannel;
          }
          channel.close();
        } catch (final NoSuchFileException e) {
          return null;
        } catch (final FileSystemException e) {
          // A symlink swap between the attribute check and open fails with ELOOP under NOFOLLOW.
          final var rechecked = readChildAttributes(secureParent, parent.path(), fileName);
          if (rechecked != null && rechecked.isSymbolicLink()) {
            throw symbolicLinkNotSupported(parent.path().resolve(fileName));
          }
          throw e;
        }
      }
      final var path = parent.path().resolve(fileName);
      final var attributes = attributesOf(path);
      if (attributes == null) {
        return null;
      }
      if (attributes.isSymbolicLink()) {
        throw symbolicLinkNotSupported(path);
      }
      if (!attributes.isRegularFile()) {
        return null;
      }
      try {
        return FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      } catch (final NoSuchFileException e) {
        return null;
      }
    }
  }

  /**
   * Durably moves a fully written staging file into place, creating missing parent directories and
   * retrying if a concurrent delete prunes an ancestor before publication completes.
   */
  private void publish(final String tempName, final String[] segments) throws IOException {
    final var parentSegments = Arrays.copyOf(segments, segments.length - 1);
    final var fileName = segments[segments.length - 1];
    for (int attempt = 1; ; attempt++) {
      try (final var stagingDir = openStagingDirectory();
          final var targetParent = openOrCreateDirectory(parentSegments)) {
        if (stagingDir instanceof final SecureDirectoryStream<Path> secureStaging
            && targetParent.stream() instanceof final SecureDirectoryStream<Path> secureTarget) {
          secureStaging.move(Path.of(tempName), secureTarget, Path.of(fileName));
          FileUtil.flushDirectory(targetParent.path());
        } else {
          FileUtil.moveDurably(
              staging.resolve(tempName),
              targetParent.path().resolve(fileName),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        }
        return;
      } catch (final NoSuchFileException e) {
        if (attempt == MAX_PUBLISH_ATTEMPTS || !stagingFileExists(tempName)) {
          throw e;
        }
      }
    }
  }

  private boolean stagingFileExists(final String tempName) throws IOException {
    try (final var stagingDir = openStagingDirectory()) {
      return readChildAttributes(stagingDir, staging, tempName) != null;
    } catch (final NoSuchFileException e) {
      return false;
    }
  }

  /**
   * Deletes an object file and every empty ancestor directory below {@link #root}, then flushes the
   * surviving parent directory so deletions stay durable across host crashes.
   */
  private void deleteObjectFile(final String[] segments) throws IOException {
    final var parentSegments = Arrays.copyOf(segments, segments.length - 1);
    final var fileName = segments[segments.length - 1];

    final var chain = openExistingDirectoryChain(parentSegments);
    if (chain == null) {
      return;
    }
    try {
      final var leaf = chain.getLast();
      final var attributes = readChildAttributes(leaf.stream(), leaf.path(), fileName);
      if (attributes == null || !attributes.isRegularFile()) {
        return;
      }

      boolean deleted = false;
      if (leaf.stream() instanceof final SecureDirectoryStream<Path> secureLeaf) {
        try {
          secureLeaf.deleteFile(Path.of(fileName));
          deleted = true;
        } catch (final NoSuchFileException ignored) {
          // Deleted concurrently; still attempt ancestor cleanup if needed.
        }
      } else {
        deleted = Files.deleteIfExists(leaf.path().resolve(fileName));
      }

      int survivingIndex = chain.size() - 1;
      for (int i = chain.size() - 1; i > 0; i--) {
        final var parentHandle = chain.get(i - 1);
        final var dirName = parentSegments[i - 1];
        if (parentHandle.stream() instanceof final SecureDirectoryStream<Path> secureParent) {
          try {
            // POSIX unlinkat(AT_REMOVEDIR): removes only empty directories, never regular files.
            secureParent.deleteDirectory(Path.of(dirName));
            survivingIndex = i - 1;
          } catch (final DirectoryNotEmptyException
              | NotDirectoryException
              | NoSuchFileException e) {
            break;
          }
        } else {
          final var dirPath = chain.get(i).path();
          try {
            if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
              break;
            }
            Files.delete(dirPath);
            survivingIndex = i - 1;
          } catch (final DirectoryNotEmptyException | NoSuchFileException e) {
            break;
          }
        }
      }

      if (deleted || survivingIndex < chain.size() - 1) {
        flushSurvivingAncestor(chain, survivingIndex);
      }
    } finally {
      closeChain(chain);
    }
  }

  private void flushSurvivingAncestor(final List<DirHandle> chain, final int startIndex)
      throws IOException {
    for (int i = startIndex; i >= 0; i--) {
      try {
        FileUtil.flushDirectory(chain.get(i).path());
        return;
      } catch (final NoSuchFileException ignored) {
        // Concurrent pruning removed this ancestor; flush its surviving parent.
      }
    }
  }

  private void deleteStaleStagingFiles(final Instant staleBefore) throws IOException {
    try (final var stagingDir = openStagingDirectory()) {
      final var names = new ArrayList<String>();
      try {
        for (final var entry : stagingDir) {
          names.add(entry.getFileName().toString());
        }
      } catch (final DirectoryIteratorException e) {
        final var cause = e.getCause();
        if (!(cause instanceof NoSuchFileException || cause instanceof NotDirectoryException)) {
          throw cause;
        }
      }
      for (final var name : names) {
        final var attributes = readChildAttributes(stagingDir, staging, name);
        if (attributes != null
            && attributes.isRegularFile()
            && attributes.lastModifiedTime().toInstant().isBefore(staleBefore)) {
          if (stagingDir instanceof final SecureDirectoryStream<Path> secureStaging) {
            try {
              secureStaging.deleteFile(Path.of(name));
            } catch (final NoSuchFileException ignored) {
              // removed concurrently
            }
          } else {
            Files.deleteIfExists(staging.resolve(name));
          }
        }
      }
    }
  }

  private @Nullable DirHandle openExistingDirectory(final String[] dirSegments) throws IOException {
    final var chain = openExistingDirectoryChain(dirSegments);
    if (chain == null) {
      return null;
    }
    final var leaf = chain.removeLast();
    closeChain(chain);
    return leaf;
  }

  /**
   * Opens every directory along {@code dirSegments} from {@link #root} without following symbolic
   * links. Returns {@code null} if any component does not exist or is a non-directory file.
   */
  private @Nullable List<DirHandle> openExistingDirectoryChain(final String[] dirSegments)
      throws IOException {
    final var chain = new ArrayList<DirHandle>(dirSegments.length + 1);
    try {
      var currentPath = root;
      var currentStream = openDirectory(root);
      chain.add(new DirHandle(currentPath, currentStream));
      for (final var segment : dirSegments) {
        final var nextPath = currentPath.resolve(segment);
        final DirectoryStream<Path> nextStream;
        if (currentStream instanceof final SecureDirectoryStream<Path> secureCurrent) {
          try {
            nextStream =
                secureCurrent.newDirectoryStream(Path.of(segment), LinkOption.NOFOLLOW_LINKS);
          } catch (final NoSuchFileException e) {
            closeChain(chain);
            return null;
          } catch (final FileSystemException e) {
            final var attributes = readChildAttributes(secureCurrent, currentPath, segment);
            if (attributes == null) {
              closeChain(chain);
              return null;
            }
            if (attributes.isSymbolicLink()) {
              throw symbolicLinkNotSupported(nextPath);
            }
            if (!attributes.isDirectory()) {
              closeChain(chain);
              return null;
            }
            throw e;
          }
        } else {
          final var attributes = attributesOf(nextPath);
          if (attributes == null) {
            closeChain(chain);
            return null;
          }
          if (attributes.isSymbolicLink()) {
            throw symbolicLinkNotSupported(nextPath);
          }
          if (!attributes.isDirectory()) {
            closeChain(chain);
            return null;
          }
          try {
            nextStream = Files.newDirectoryStream(nextPath);
          } catch (final NoSuchFileException | NotDirectoryException e) {
            closeChain(chain);
            return null;
          }
        }
        currentPath = nextPath;
        currentStream = nextStream;
        chain.add(new DirHandle(currentPath, currentStream));
      }
      return chain;
    } catch (final IOException | RuntimeException | Error e) {
      closeChain(chain);
      throw e;
    }
  }

  /**
   * Walks from {@link #root} through {@code dirSegments}, creating missing directories, flushing
   * every containing directory so entries created by concurrent writers are durable before return,
   * and rejecting symbolic links or regular-file collisions.
   */
  private DirHandle openOrCreateDirectory(final String[] dirSegments) throws IOException {
    var currentPath = root;
    var currentStream = openDirectory(root);
    try {
      for (final var segment : dirSegments) {
        final var nextPath = currentPath.resolve(segment);
        DirectoryStream<Path> nextStream =
            tryOpenChildDirectory(currentStream, currentPath, segment);
        if (nextStream == null) {
          try {
            Files.createDirectory(nextPath);
          } catch (final FileAlreadyExistsException ignored) {
            // Created concurrently; validate and open below.
          }
          nextStream = openChildDirectoryOrThrow(currentStream, currentPath, segment);
        }
        // Always flush the parent so even a directory created concurrently by another writer is
        // durable on disk before this publish returns.
        FileUtil.flushDirectory(currentPath);
        currentStream.close();
        currentPath = nextPath;
        currentStream = nextStream;
      }
      return new DirHandle(currentPath, currentStream);
    } catch (final IOException | RuntimeException | Error e) {
      try {
        currentStream.close();
      } catch (final IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private @Nullable DirectoryStream<Path> tryOpenChildDirectory(
      final DirectoryStream<Path> parent, final Path parentPath, final String segment)
      throws IOException {
    if (parent instanceof final SecureDirectoryStream<Path> secureParent) {
      try {
        return secureParent.newDirectoryStream(Path.of(segment), LinkOption.NOFOLLOW_LINKS);
      } catch (final NoSuchFileException e) {
        return null;
      } catch (final FileSystemException e) {
        throw classifyNonDirectoryError(secureParent, parentPath, segment, e);
      }
    }
    final var childPath = parentPath.resolve(segment);
    final var attributes = attributesOf(childPath);
    if (attributes == null) {
      return null;
    }
    if (attributes.isSymbolicLink()) {
      throw symbolicLinkNotSupported(childPath);
    }
    if (!attributes.isDirectory()) {
      throw new NotDirectoryException(childPath.toString());
    }
    try {
      return Files.newDirectoryStream(childPath);
    } catch (final NoSuchFileException e) {
      return null;
    }
  }

  private DirectoryStream<Path> openChildDirectoryOrThrow(
      final DirectoryStream<Path> parent, final Path parentPath, final String segment)
      throws IOException {
    if (parent instanceof final SecureDirectoryStream<Path> secureParent) {
      return openSecureChildDirectory(secureParent, parentPath, segment);
    }
    final var childPath = parentPath.resolve(segment);
    final var attributes = attributesOf(childPath);
    if (attributes == null) {
      throw new NoSuchFileException(childPath.toString());
    }
    if (attributes.isSymbolicLink()) {
      throw symbolicLinkNotSupported(childPath);
    }
    if (!attributes.isDirectory()) {
      throw new NotDirectoryException(childPath.toString());
    }
    return Files.newDirectoryStream(childPath);
  }

  private DirectoryStream<Path> openSecureChildDirectory(
      final SecureDirectoryStream<Path> secureParent, final Path parentPath, final String segment)
      throws IOException {
    try {
      return secureParent.newDirectoryStream(Path.of(segment), LinkOption.NOFOLLOW_LINKS);
    } catch (final FileSystemException e) {
      if (e instanceof NoSuchFileException) {
        throw e;
      }
      throw classifyNonDirectoryError(secureParent, parentPath, segment, e);
    }
  }

  private IOException classifyNonDirectoryError(
      final SecureDirectoryStream<Path> secureParent,
      final Path parentPath,
      final String segment,
      final IOException original)
      throws IOException {
    final var childPath = parentPath.resolve(segment);
    final var attributes = readChildAttributes(secureParent, parentPath, segment);
    if (attributes == null) {
      return new NoSuchFileException(childPath.toString());
    }
    if (attributes.isSymbolicLink()) {
      return symbolicLinkNotSupported(childPath);
    }
    if (!attributes.isDirectory()) {
      return new NotDirectoryException(childPath.toString());
    }
    return original;
  }

  private static DirectoryStream<Path> openDirectory(final Path dir) throws IOException {
    return Files.newDirectoryStream(dir);
  }

  private static @Nullable BasicFileAttributes readChildAttributes(
      final DirectoryStream<Path> parent, final Path parentPath, final String name)
      throws IOException {
    if (parent instanceof final SecureDirectoryStream<Path> secureParent) {
      try {
        final var view =
            secureParent.getFileAttributeView(
                Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        final var attributes = view.readAttributes();
        if (attributes.isSymbolicLink()) {
          throw symbolicLinkNotSupported(parentPath.resolve(name));
        }
        return attributes;
      } catch (final NoSuchFileException e) {
        return null;
      }
    }
    final var child = parentPath.resolve(name);
    final var attributes = attributesOf(child);
    if (attributes != null && attributes.isSymbolicLink()) {
      throw symbolicLinkNotSupported(child);
    }
    return attributes;
  }

  private static void closeChain(final List<DirHandle> chain) {
    for (int i = chain.size() - 1; i >= 0; i--) {
      try {
        chain.get(i).close();
      } catch (final IOException ignored) {
        // best-effort cleanup
      }
    }
  }

  private void deleteStagingQuietly(final String tempName, final IOException cause) {
    try (final var stagingDir = openStagingDirectory()) {
      if (stagingDir instanceof final SecureDirectoryStream<Path> secureStaging) {
        try {
          secureStaging.deleteFile(Path.of(tempName));
        } catch (final NoSuchFileException ignored) {
          // already removed
        }
      } else {
        Files.deleteIfExists(staging.resolve(tempName));
      }
    } catch (final IOException suppressed) {
      cause.addSuppressed(suppressed);
    }
  }

  private static StoredObject storedObject(final String key, final BasicFileAttributes attributes) {
    return new StoredObject(key, attributes.size(), attributes.lastModifiedTime().toInstant());
  }

  private static @Nullable BasicFileAttributes attributesOf(final Path path) throws IOException {
    try {
      return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (final NoSuchFileException e) {
      return null;
    }
  }

  private static FileSystemException symbolicLinkNotSupported(final Path path) {
    return new FileSystemException(
        path.toString(), null, "Symbolic links are not supported in the object store");
  }

  private static FileChannel openNewFile(final Path path) throws IOException {
    return FileChannel.open(
        path, EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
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

  /**
   * Copies {@code in} to {@code out} with {@link FileChannel#transferTo}, which lets the kernel
   * copy without moving the data through the heap, and falls back to a buffered copy if it stops
   * making progress, which some platforms and filesystems do instead of failing.
   */
  private static void copy(final FileChannel in, final FileChannel out) throws IOException {
    final long size = in.size();
    long position = 0;
    while (position < size) {
      final long transferred = in.transferTo(position, size - position, out);
      if (transferred <= 0) {
        copyBuffered(in, position, out);
        return;
      }
      position += transferred;
    }
  }

  private static void copyBuffered(final FileChannel in, final long from, final FileChannel out)
      throws IOException {
    final var buffer = ByteBuffer.allocate(COPY_BUFFER_BYTES);
    long position = from;
    for (int read = in.read(buffer, position); read >= 0; read = in.read(buffer, position)) {
      position += read;
      buffer.flip();
      while (buffer.hasRemaining()) {
        out.write(buffer);
      }
      buffer.clear();
    }
  }

  private static void deleteQuietly(final Path temp, final IOException cause) {
    try {
      Files.deleteIfExists(temp);
    } catch (final IOException suppressed) {
      cause.addSuppressed(suppressed);
    }
  }

  /**
   * Wraps an I/O failure per the {@link ObjectStore} contract: interrupted channel operations
   * restore the interrupt flag and surface as an {@link InterruptedIOException}.
   */
  private static UncheckedIOException unchecked(final IOException e) {
    final var interrupted = asInterruption(e);
    return new UncheckedIOException(interrupted != null ? interrupted : e);
  }

  private static @Nullable InterruptedIOException asInterruption(final IOException e) {
    if (e instanceof final InterruptedIOException interrupted) {
      Thread.currentThread().interrupt();
      return interrupted;
    }
    if (e instanceof ClosedByInterruptException) {
      Thread.currentThread().interrupt();
      final var interrupted = new InterruptedIOException("Interrupted during file I/O");
      interrupted.initCause(e);
      return interrupted;
    }
    return null;
  }

  private record DirHandle(Path path, DirectoryStream<Path> stream) implements AutoCloseable {
    @Override
    public void close() throws IOException {
      stream.close();
    }
  }

  /**
   * One cursor-aware, depth-first traversal for {@link #list(String, String, int)}. It visits each
   * directory's entries in key order, skips entries and subtrees entirely before {@code startAfter}
   * or outside {@code prefix} without reading their attributes, stops as soon as the page is full,
   * and skips entries deleted concurrently.
   *
   * <p>Entries are visited in the UTF-8 order of their names, reading attributes only on the way.
   * This equals key order, except that a directory {@code d} sorts as {@code d/}: after the names
   * that continue {@code d} with a character below {@code /} (such as {@code d-x} or {@code d.x}),
   * which directly follow {@code d} in name order. A directory is therefore deferred until the
   * names continuing it that way have been visited.
   */
  private final class Listing {

    private final String prefix;
    private final @Nullable String startAfter;
    private final int limit;
    private final List<StoredObject> result;

    private Listing(
        final String prefix,
        final @Nullable String startAfter,
        final int limit,
        final List<StoredObject> result) {
      this.prefix = prefix;
      this.startAfter = startAfter;
      this.limit = limit;
      this.result = result;
    }

    /** Visits {@code dirStream}, whose objects' keys all start with {@code keyPrefix}. */
    private void visit(
        final DirectoryStream<Path> dirStream, final Path dirPath, final String keyPrefix)
        throws IOException {
      final String cursor;
      if (startAfter == null || ObjectStore.compareKeysUtf8(keyPrefix, startAfter) > 0) {
        cursor = null;
      } else if (startAfter.startsWith(keyPrefix)) {
        cursor = startAfter.substring(keyPrefix.length());
      } else {
        return; // every key below keyPrefix sorts before startAfter
      }
      final var localPrefix =
          prefix.startsWith(keyPrefix) ? prefix.substring(keyPrefix.length()) : "";

      final var deferredDirectories = new ArrayDeque<String>();
      for (final var name : candidateNames(dirStream, dirPath, localPrefix, cursor)) {
        while (!deferredDirectories.isEmpty()
            && !continuesBeforeSeparator(name, deferredDirectories.peek())) {
          visitDirectory(dirStream, dirPath, keyPrefix, deferredDirectories.pop());
        }
        if (result.size() == limit) {
          return;
        }
        final var attributes = readChildAttributesForListing(dirStream, dirPath, name);
        if (attributes == null) {
          continue; // deleted concurrently or non-regular/symlink skipped
        }
        if (attributes.isDirectory()) {
          deferredDirectories.push(name);
        } else if (attributes.isRegularFile()) {
          final var key = keyPrefix + name;
          if (key.startsWith(prefix) && isAfterCursor(key)) {
            result.add(storedObject(key, attributes));
          }
        }
      }
      while (!deferredDirectories.isEmpty()) {
        visitDirectory(dirStream, dirPath, keyPrefix, deferredDirectories.pop());
      }
    }

    private void visitDirectory(
        final DirectoryStream<Path> parentStream,
        final Path parentPath,
        final String keyPrefix,
        final String name)
        throws IOException {
      final var directoryKey = keyPrefix + name + "/";
      if (result.size() >= limit || !mayContainMatches(directoryKey)) {
        return;
      }
      final var childPath = parentPath.resolve(name);
      if (parentStream instanceof final SecureDirectoryStream<Path> secureParent) {
        try (final var childStream =
            secureParent.newDirectoryStream(Path.of(name), LinkOption.NOFOLLOW_LINKS)) {
          visit(childStream, childPath, directoryKey);
        } catch (final NoSuchFileException | NotDirectoryException ignored) {
          // Deleted or replaced concurrently.
        } catch (final FileSystemException e) {
          final var attributes = readChildAttributesForListing(secureParent, parentPath, name);
          if (attributes == null || attributes.isSymbolicLink() || !attributes.isDirectory()) {
            return;
          }
          throw e;
        }
      } else {
        final var attributes = attributesOf(childPath);
        if (attributes == null || attributes.isSymbolicLink() || !attributes.isDirectory()) {
          return;
        }
        try (final var childStream = Files.newDirectoryStream(childPath)) {
          visit(childStream, childPath, directoryKey);
        } catch (final NoSuchFileException | NotDirectoryException ignored) {
          // Deleted or replaced concurrently.
        }
      }
    }

    private @Nullable BasicFileAttributes readChildAttributesForListing(
        final DirectoryStream<Path> dirStream, final Path dirPath, final String name)
        throws IOException {
      if (dirStream instanceof final SecureDirectoryStream<Path> secureDir) {
        try {
          final var attributes =
              secureDir
                  .getFileAttributeView(
                      Path.of(name), BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                  .readAttributes();
          return attributes.isSymbolicLink() ? null : attributes;
        } catch (final NoSuchFileException e) {
          return null;
        }
      }
      final var attributes = attributesOf(dirPath.resolve(name));
      return attributes == null || attributes.isSymbolicLink() ? null : attributes;
    }

    /**
     * Returns the names in {@code dirStream} in UTF-8 order, without the ones whose object or
     * subtree cannot match {@code localPrefix} or sort after {@code cursor}, both relative to the
     * directory.
     */
    private List<String> candidateNames(
        final DirectoryStream<Path> dirStream,
        final Path dirPath,
        final String localPrefix,
        final @Nullable String cursor)
        throws IOException {
      final var names = new ArrayList<String>();
      try {
        for (final var path : dirStream) {
          final var name = path.getFileName().toString();
          if (dirPath.equals(root) && name.equals(STAGING_DIRECTORY)) {
            continue;
          }
          if (mayMatchPrefix(name, localPrefix) && (cursor == null || mayFollow(name, cursor))) {
            names.add(name);
          }
        }
      } catch (final DirectoryIteratorException e) {
        final var cause = e.getCause();
        if (cause instanceof NoSuchFileException || cause instanceof NotDirectoryException) {
          return List.of();
        }
        throw cause;
      }
      names.sort(ObjectStore::compareKeysUtf8);
      return names;
    }

    /** Whether some key starting with {@code directoryKey} may match the prefix and cursor. */
    private boolean mayContainMatches(final String directoryKey) {
      final boolean overlapsPrefix =
          directoryKey.startsWith(prefix) || prefix.startsWith(directoryKey);
      return overlapsPrefix
          && (startAfter == null
              || startAfter.startsWith(directoryKey)
              || ObjectStore.compareKeysUtf8(directoryKey, startAfter) > 0);
    }

    private boolean isAfterCursor(final String key) {
      return startAfter == null || ObjectStore.compareKeysUtf8(key, startAfter) > 0;
    }

    /** Whether the file {@code name} or a key below the directory {@code name} has the prefix. */
    private static boolean mayMatchPrefix(final String name, final String localPrefix) {
      return name.startsWith(localPrefix) || localPrefix.startsWith(name + "/");
    }

    /**
     * Whether the file {@code name} or a key below the directory {@code name} may sort after {@code
     * cursor}. The file sorts before {@code name/} and every key below the directory starts with
     * {@code name/}, so none of them sorts after the cursor if {@code name/} sorts before it
     * without being a prefix of it.
     */
    private static boolean mayFollow(final String name, final String cursor) {
      final var directoryKey = name + "/";
      return cursor.startsWith(directoryKey)
          || ObjectStore.compareKeysUtf8(directoryKey, cursor) > 0;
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
    private boolean closed;

    private FileChannelRangeInputStream(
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
      final int n;
      try {
        n = channel.read(ByteBuffer.wrap(b, off, toRead), position);
      } catch (final IOException e) {
        final var interrupted = asInterruption(e);
        throw interrupted != null ? interrupted : e;
      }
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

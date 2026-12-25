/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Synchronous, raw-byte object storage scoped to its configured root prefix. When obtained from
 * {@link BackupStore#objectStore()}, all keys are isolated under the dedicated {@value
 * BackupStore#STREAMING_DIRECTORY_NAME}{@code /} subtree of the backup store's base path, so calls
 * cannot collide with {@code contents/}, {@code manifests/}, or {@code metadata/}.
 *
 * <p>All operations perform blocking I/O and are safe to call concurrently from virtual threads or
 * dedicated blocking worker threads; stores bound their own internal concurrency where required. Do
 * not invoke {@code ObjectStore} methods directly on Zeebe actor threads or event-loop threads —
 * offload calls to a blocking or virtual-thread executor instead.
 *
 * <p>Object keys are relative to the store's root prefix, use {@code /} as separator, are
 * non-empty, must not start or end with {@code /}, and must not contain empty segments ({@code
 * //}), {@code .} or {@code ..} segments, backslashes, or NUL bytes. Key layout within that root is
 * the caller's responsibility.
 *
 * <p>Portable callers must not rely on a key also being a directory prefix of another key (such as
 * {@code p/a} and {@code p/a/b}), nor on keys that differ only by ASCII case (such as {@code A} and
 * {@code a}): filesystem-backed stores map keys to paths, so such keys collide or fail there even
 * though cloud stores treat them as independent objects.
 *
 * <p>Semantics shared by all implementations:
 *
 * <ul>
 *   <li>{@code put} and {@code putFile} are last-writer-wins with no conditional writes; readers
 *       never observe partially written objects. Content is stored verbatim without transparent
 *       compression so ranged reads see exact byte offsets.
 *   <li>Missing objects are reported as {@link Optional#empty()} (or {@code false} for {@link
 *       #getToFile(String, Path)}); deleting a missing object or prefix is a no-op.
 *   <li>{@link #list(String, String, int)} orders results by ascending UTF-8 byte order (see {@link
 *       #compareKeysUtf8(String, String)}) and returns only keys strictly greater than {@code
 *       startAfter}.
 *   <li>Stores are assumed to provide read-after-write consistency for single objects and listings
 *       (S3, GCS, Azure Blob Storage, and local filesystems do). Callers paging through a listing
 *       while concurrent writers are active may or may not observe those concurrent writes.
 *   <li>Precondition errors (invalid keys, prefixes, ranges, or limits) throw {@link
 *       IllegalArgumentException} or {@link NullPointerException}. Local I/O failures throw {@link
 *       UncheckedIOException}, remote storage errors propagate their unchecked store exceptions,
 *       and thread interruption restores the interrupt flag and throws {@link UncheckedIOException}
 *       wrapping an {@link InterruptedIOException}.
 * </ul>
 */
public interface ObjectStore {

  /**
   * Writes (or overwrites) an object from an in-memory byte array. Callers must not mutate {@code
   * content} while the call is in progress.
   */
  void put(String key, byte[] content);

  /**
   * Streams a local regular file into the object store without buffering the whole file in heap.
   * Stores use single-PUT uploads for small files and switch opportunistically to
   * multipart/resumable uploads above a size threshold. The source file must remain unmodified
   * while the call is in progress.
   */
  void putFile(String key, Path file);

  /**
   * Streams an ephemeral staged scratch file into the object store without applying disk-read
   * throttling meant for cold persistent files (such as RocksDB snapshot SSTs), because the file
   * was just staged locally and any cold upstream reads were already paced by the producer. Stores
   * without per-file read throttling fall back to {@link #putFile(String, Path)}.
   */
  default void putStagedFile(final String key, final Path file) {
    putFile(key, file);
  }

  /** Reads the whole object into memory, or returns {@link Optional#empty()} if missing. */
  Optional<byte[]> get(String key);

  /**
   * Downloads an object directly to {@code target}, creating missing parent directories and
   * replacing {@code target} only once the full download succeeds. Returns {@code false} without
   * creating {@code target} if the object does not exist.
   */
  default boolean getToFile(final String key, final Path target) {
    validateKey(key);
    Objects.requireNonNull(target, "target");
    final var stream = openStream(key);
    if (stream.isEmpty()) {
      return false;
    }
    try {
      writeAtomically(target, stream.get());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return true;
  }

  /**
   * Opens a streaming read of the whole object without buffering it in memory, or returns {@link
   * Optional#empty()} if the object does not exist. Callers own closing the returned stream
   * promptly and must not invoke other operations on the same store (or any store sharing its
   * concurrency semaphore) while holding an open stream, as open streams hold concurrency permits
   * until closed.
   */
  Optional<InputStream> openStream(String key);

  /**
   * Reads up to {@code length} bytes starting at {@code offset}. The result is clipped at the end
   * of the object, and empty ({@code byte[0]}) if the object exists and {@code offset} is at or
   * past its end. Returns {@link Optional#empty()} if the object does not exist.
   *
   * <p>Suffix ranges are deliberately unsupported because Azure Blob Storage does not support them.
   */
  Optional<byte[]> getRange(String key, long offset, int length);

  /**
   * Opens a streaming read of up to {@code length} bytes starting at {@code offset}, clipped at the
   * end of the object. Returns an empty stream if the object exists and {@code offset} is at or
   * past its end, or {@link Optional#empty()} if the object does not exist. Callers own closing the
   * returned stream promptly and must not invoke other operations on the same store (or any store
   * sharing its concurrency semaphore) while holding an open stream, as open streams hold
   * concurrency permits until closed.
   */
  Optional<InputStream> openRange(String key, long offset, long length);

  /** Returns the object's metadata, or {@link Optional#empty()} if it does not exist. */
  Optional<StoredObject> head(String key);

  /**
   * Lists at most {@code limit} objects whose key starts with {@code prefix}, in ascending UTF-8
   * byte order, returning only keys strictly greater than {@code startAfter} (exclusive; {@code
   * null} starts from the beginning). Callers page by passing the last returned key as {@code
   * startAfter}.
   */
  List<StoredObject> list(String prefix, @Nullable String startAfter, int limit);

  /** Deletes the object; no-op if it does not exist. */
  void delete(String key);

  /**
   * Deletes only the given keys. Empty collections, duplicates and missing objects are allowed.
   * Validates all keys before deleting any. A storage failure, including a partial batch failure,
   * throws and may leave some objects already deleted; callers can retry the whole collection.
   */
  void delete(Collection<String> keys);

  /**
   * Deletes all objects whose key starts with {@code prefix}; no-op if none exist.
   *
   * <p>{@code prefix} must be non-empty and end with {@code /} (validated by {@link
   * #validateDeletePrefix(String)}) so a single call cannot wipe the entire store root or
   * accidentally delete sibling prefixes (e.g. {@code "backup-1"} matching {@code "backup-10/"}).
   */
  void deletePrefix(String prefix);

  /**
   * Waits until every given object has been replicated by the underlying store's own replication,
   * when replication waiting is configured (for example S3 bucket replication). Stores without
   * replication waiting return immediately after validating the keys.
   */
  default void awaitReplication(final Collection<String> keys) {
    validateKeys(keys);
  }

  /**
   * Compares two keys by the unsigned byte order of their UTF-8 encodings, which is the order of
   * {@link #list(String, String, int)}. This equals Unicode code point order and differs from
   * {@link String#compareTo(String)} only for supplementary characters: UTF-16 encodes them as
   * surrogates ({@code U+D800}–{@code U+DFFF}), which sort before {@code U+E000}–{@code U+FFFF},
   * whereas their UTF-8 encodings sort after every BMP character.
   */
  static int compareKeysUtf8(final String left, final String right) {
    if (left == right) {
      return 0;
    }
    final int commonLength = Math.min(left.length(), right.length());
    for (int i = 0; i < commonLength; i++) {
      final char l = left.charAt(i);
      final char r = right.charAt(i);
      if (l != r) {
        if (l < Character.MIN_SURROGATE && r < Character.MIN_SURROGATE) {
          return l - r;
        }
        return codePointOrderOf(l) - codePointOrderOf(r);
      }
    }
    return left.length() - right.length();
  }

  /**
   * Returns a short, unique, hidden sibling of {@code target} for staging a download before
   * atomically moving it into place. The name does not depend on {@code target}'s file name, so it
   * stays within the filesystem's file name length limit whenever {@code target} itself does.
   */
  static Path temporarySibling(final Path target) {
    return target.resolveSibling(".objectstore-" + UUID.randomUUID() + ".tmp");
  }

  /** Validates an object key shared by all implementations. */
  static void validateKey(final String key) {
    if (key == null || key.isEmpty() || key.startsWith("/") || key.endsWith("/")) {
      throw new IllegalArgumentException("Invalid object key '%s'".formatted(key));
    }
    validateSegments(key, "object key", false);
  }

  /** Validates a key prefix (may be empty or end with {@code /}). */
  static void validatePrefix(final String prefix) {
    if (prefix == null) {
      throw new IllegalArgumentException("Invalid object prefix 'null'");
    }
    if (prefix.isEmpty()) {
      return;
    }
    if (prefix.startsWith("/")) {
      throw new IllegalArgumentException("Invalid object prefix '%s'".formatted(prefix));
    }
    validateSegments(prefix, "object prefix", true);
  }

  /**
   * Validates a prefix passed to {@link #deletePrefix(String)}: must be a valid prefix that is
   * non-empty and ends with {@code /}, preventing accidental root wipes or sibling-prefix matches.
   */
  static void validateDeletePrefix(final String prefix) {
    if (prefix == null || prefix.isEmpty() || !prefix.endsWith("/")) {
      throw new IllegalArgumentException(
          "Invalid delete prefix '%s', expected a non-empty prefix ending with '/'"
              .formatted(prefix));
    }
    validatePrefix(prefix);
  }

  /** Validates an optional exclusive {@code startAfter} cursor. */
  static void validateStartAfter(final @Nullable String startAfter) {
    if (startAfter == null) {
      return;
    }
    if (startAfter.isEmpty() || startAfter.startsWith("/")) {
      throw new IllegalArgumentException("Invalid startAfter cursor '%s'".formatted(startAfter));
    }
    validateSegments(startAfter, "startAfter cursor", true);
  }

  /** Validates a byte range ({@code offset >= 0}, {@code length > 0}, no {@code long} overflow). */
  static void validateRange(final long offset, final long length) {
    if (offset < 0 || length <= 0 || offset > Long.MAX_VALUE - length) {
      throw new IllegalArgumentException(
          "Invalid range offset=%d length=%d, expected offset >= 0, length > 0, and offset + length <= Long.MAX_VALUE"
              .formatted(offset, length));
    }
  }

  /** Validates the page limit of {@link #list(String, String, int)}. */
  static void validateLimit(final int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("Expected limit > 0, got " + limit);
    }
  }

  /** Validates a collection of object keys. */
  static void validateKeys(final Collection<String> keys) {
    if (keys == null) {
      throw new IllegalArgumentException("Expected non-null keys collection");
    }
    for (final var key : keys) {
      validateKey(key);
    }
  }

  private static void validateSegments(
      final String value, final String kind, final boolean allowTrailingSlash) {
    final int len = value.length();
    int segStart = 0;
    for (int i = 0; i <= len; i++) {
      final boolean atEnd = i == len;
      final char c = atEnd ? '/' : value.charAt(i);
      if (c == '\\' || c == '\0') {
        throw new IllegalArgumentException("Invalid %s '%s'".formatted(kind, value));
      }
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
          throw new IllegalArgumentException("Invalid %s '%s'".formatted(kind, value));
        }
        i++;
        continue;
      }
      if (Character.isLowSurrogate(c)) {
        throw new IllegalArgumentException("Invalid %s '%s'".formatted(kind, value));
      }
      if (c == '/') {
        final int segLen = i - segStart;
        if (segLen == 0) {
          if (!(atEnd && allowTrailingSlash)) {
            throw new IllegalArgumentException("Invalid %s '%s'".formatted(kind, value));
          }
        } else if ((segLen == 1 && value.charAt(segStart) == '.')
            || (segLen == 2
                && value.charAt(segStart) == '.'
                && value.charAt(segStart + 1) == '.')) {
          throw new IllegalArgumentException("Invalid %s '%s'".formatted(kind, value));
        }
        segStart = i + 1;
      }
    }
  }

  /**
   * Remaps UTF-16 code units so that surrogates (encoding supplementary code points) sort after
   * {@code U+E000}–{@code U+FFFF}, turning UTF-16 code unit order into code point order.
   */
  private static char codePointOrderOf(final char c) {
    if (c < Character.MIN_SURROGATE) {
      return c;
    }
    return (char) (Character.isSurrogate(c) ? c + 0x2000 : c - 0x800);
  }

  private static void writeAtomically(final Path target, final InputStream content)
      throws IOException {
    final var absolute = target.toAbsolutePath().normalize();
    final var parent = absolute.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    final var temp = temporarySibling(absolute);
    try {
      try (content) {
        Files.copy(content, temp);
      }
      try {
        Files.move(
            temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (final AtomicMoveNotSupportedException ignored) {
        Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (final IOException | RuntimeException | Error e) {
      try {
        Files.deleteIfExists(temp);
      } catch (final IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import com.google.cloud.BatchResult.Callback;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.StorageBatch;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.BatchOperationException;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import io.camunda.zeebe.util.retry.RetryDecorator;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed directly by the Google Cloud Storage client. Concurrency is bounded
 * via a {@link Semaphore} shared with {@link FileSetManager} so virtual-thread fan-out cannot
 * exhaust connections.
 *
 * <p>{@link BlobListOption#startOffset(String)} is inclusive, so any boundary object equal to
 * {@code startAfter} is dropped client-side to satisfy the exclusive {@link ObjectStore#list}
 * contract.
 */
@NullMarked
final class GcsObjectStore implements ObjectStore {

  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final int MAX_LIST_PAGE_SIZE = 1000;
  private static final int MAX_DELETE_BATCH_SIZE = FileSetManager.MAX_DELETE_BATCH_SIZE;
  private static final int MAX_WRITE_RETRIES = 5;
  private static final int MAX_CAUSE_DEPTH = 20;
  private static final Duration MIN_WRITE_RETRY_DELAY = Duration.ofMillis(50);
  private static final Duration MAX_WRITE_RETRY_DELAY = Duration.ofSeconds(2);
  private static final String DOWNLOAD_TEMP_SUFFIX = ".download-tmp";

  // GCS's default IdempotencyStrategy treats unconditional creates (no ifGenerationMatch) as
  // non-idempotent and refuses to retry even transient keep-alive resets or 5xx responses.
  // ObjectStore writes are last-writer-wins and idempotent, so retry transient StorageExceptions.
  private static final RetryDecorator WRITE_RETRY =
      new RetryDecorator(writeRetryConfiguration())
          .withRetryOnException(GcsObjectStore::isRetryableWriteError);

  private final Storage client;
  private final String bucket;
  private final String basePath;
  private final int bufferSize;
  private final Semaphore concurrencyLimit;

  GcsObjectStore(
      final Storage client,
      final String bucket,
      final String basePath,
      final int bufferSize,
      final Semaphore concurrencyLimit) {
    this.client = Objects.requireNonNull(client, "client");
    this.bucket = Objects.requireNonNull(bucket, "bucket");
    this.basePath = Objects.requireNonNull(basePath, "basePath");
    this.bufferSize = bufferSize;
    this.concurrencyLimit = Objects.requireNonNull(concurrencyLimit, "concurrencyLimit");
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    withPermit(() -> executeWriteWithRetry(key, () -> client.create(blobInfo(key), content)));
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    withPermit(() -> executeWriteWithRetry(key, () -> doPutFile(key, file)));
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(
        () -> {
          try {
            return Optional.of(client.readAllBytes(blobId(key)));
          } catch (final StorageException e) {
            return notFound(e);
          }
        });
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
    return withPermit(() -> doGetToFile(key, target));
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(() -> doOpenStream(key, -1L, -1L));
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    return withPermit(
        () -> {
          try (final var reader = client.reader(blobId(key))) {
            reader.seek(offset);
            reader.limit(offset + length);
            final var buffer = ByteBuffer.allocate(length);
            while (buffer.hasRemaining()) {
              if (reader.read(buffer) < 0) {
                break;
              }
            }
            return Optional.of(Arrays.copyOf(buffer.array(), buffer.position()));
          } catch (final StorageException e) {
            return rangeFailureBytes(e);
          } catch (final IOException e) {
            // ReadChannel opens lazily and wraps HTTP failures in an IOException.
            if (e.getCause() instanceof final StorageException se) {
              return rangeFailureBytes(se);
            }
            throw new UncheckedIOException(e);
          }
        });
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    return withPermit(() -> doOpenStream(key, offset, length));
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(() -> Optional.ofNullable(client.get(blobId(key))).map(this::toStoredObject));
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);
    return withPermit(() -> doList(prefix, startAfter, limit));
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    withPermit(() -> client.delete(blobId(key)));
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validatePrefix(prefix);
    withPermit(() -> doDeletePrefix(prefix));
  }

  private <T> T withPermit(final Supplier<T> action) {
    try {
      concurrencyLimit.acquire();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var io = new InterruptedIOException("Interrupted while waiting for GCS transfer slot");
      io.initCause(e);
      throw new UncheckedIOException(io);
    }
    try {
      return action.get();
    } finally {
      concurrencyLimit.release();
    }
  }

  private void withPermit(final Runnable action) {
    withPermit(
        () -> {
          action.run();
          return null;
        });
  }

  private void doPutFile(final String key, final Path file) {
    try {
      if (!Files.exists(file)) {
        throw new NoSuchFileException(file.toString());
      }
      if (!Files.isRegularFile(file)) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      final long fileSize = Files.size(file);
      if (fileSize == 0) {
        client.create(blobInfo(key), new byte[0]);
        return;
      }
      // Stream through InputStream so GCS reads the file once in chunked/resumable mode.
      final int effectiveBufferSize = (int) Math.clamp(fileSize, 1, bufferSize);
      try (final var inputStream = Files.newInputStream(file)) {
        client.createFrom(blobInfo(key), inputStream, effectiveBufferSize);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private boolean doGetToFile(final String key, final Path target) {
    final var normalizedTarget = target.toAbsolutePath().normalize();
    Path temp = null;
    try {
      final var parent = normalizedTarget.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      temp =
          normalizedTarget.resolveSibling(
              normalizedTarget.getFileName() + "." + UUID.randomUUID() + DOWNLOAD_TEMP_SUFFIX);
      client.downloadTo(blobId(key), temp);
      moveAtomically(temp, normalizedTarget);
      return true;
    } catch (final StorageException e) {
      deleteQuietly(temp);
      if (e.getCode() == HTTP_NOT_FOUND) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      deleteQuietly(temp);
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Opens a streaming {@link InputStream} backed by a GCS {@link ReadChannel}. Probes the first
   * byte eagerly so missing objects ({@code 404}) and out-of-range offsets ({@code 416}) resolve
   * immediately in one HTTP request rather than failing lazily on the caller's first read.
   */
  private Optional<InputStream> doOpenStream(
      final String key, final long offset, final long length) {
    final ReadChannel reader = client.reader(blobId(key));
    try {
      if (offset >= 0) {
        reader.seek(offset);
        reader.limit(offset + length);
      }
      final var probe = ByteBuffer.allocate(1);
      int read = 0;
      while (read == 0) {
        read = reader.read(probe);
      }
      if (read < 0) {
        reader.close();
        return Optional.of(InputStream.nullInputStream());
      }
      return Optional.of(new PrefixedInputStream(probe.get(0), Channels.newInputStream(reader)));
    } catch (final StorageException e) {
      closeQuietly(reader);
      return rangeFailureStream(e);
    } catch (final IOException e) {
      closeQuietly(reader);
      if (e.getCause() instanceof final StorageException se) {
        return rangeFailureStream(se);
      }
      throw new UncheckedIOException(e);
    }
  }

  private List<StoredObject> doList(
      final String prefix, final @Nullable String startAfter, final int limit) {
    final var options = new ArrayList<BlobListOption>();
    options.add(BlobListOption.prefix(basePath + prefix));
    // Request one extra key per page so dropping an inclusive startOffset boundary still fills the
    // requested limit in one round-trip for small limits.
    final long pageSize = Math.min(limit, MAX_LIST_PAGE_SIZE) + 1L;
    options.add(BlobListOption.pageSize(pageSize));
    if (startAfter != null) {
      options.add(BlobListOption.startOffset(basePath + startAfter));
    }
    final var result = new ArrayList<StoredObject>();
    for (final Blob blob :
        client.list(bucket, options.toArray(BlobListOption[]::new)).iterateAll()) {
      final var fullName = blob.getName();
      if (fullName.length() <= basePath.length()) {
        continue;
      }
      final var key = fullName.substring(basePath.length());
      if (key.endsWith("/")) {
        continue;
      }
      if (startAfter != null && key.compareTo(startAfter) <= 0) {
        continue;
      }
      result.add(toStoredObject(blob));
      if (result.size() == limit) {
        break;
      }
    }
    return result;
  }

  private void doDeletePrefix(final String prefix) {
    final var batchIds = new ArrayList<BlobId>(MAX_DELETE_BATCH_SIZE);
    for (final Blob blob :
        client.list(bucket, BlobListOption.prefix(basePath + prefix)).iterateAll()) {
      batchIds.add(blob.getBlobId());
      if (batchIds.size() == MAX_DELETE_BATCH_SIZE) {
        submitDeleteBatch(batchIds);
        batchIds.clear();
      }
    }
    if (!batchIds.isEmpty()) {
      submitDeleteBatch(batchIds);
    }
  }

  private void submitDeleteBatch(final List<BlobId> blobIds) {
    final StorageBatch batch = client.batch();
    final var errors = new ArrayList<StorageException>();
    for (final var blobId : blobIds) {
      batch
          .delete(blobId)
          .notify(
              new Callback<>() {
                @Override
                public void success(final Boolean deleted) {}

                @Override
                public void error(final StorageException exception) {
                  if (exception.getCode() != HTTP_NOT_FOUND) {
                    errors.add(exception);
                  }
                }
              });
    }
    batch.submit();
    if (!errors.isEmpty()) {
      throw new BatchOperationException(
          "Failures detected in GCS prefix batch deletion", errors.getFirst()) {};
    }
  }

  private StoredObject toStoredObject(final Blob blob) {
    return new StoredObject(
        blob.getName().substring(basePath.length()),
        blob.getSize(),
        blob.getUpdateTimeOffsetDateTime().toInstant());
  }

  private BlobId blobId(final String key) {
    return BlobId.of(bucket, basePath + key);
  }

  private BlobInfo blobInfo(final String key) {
    return BlobInfo.newBuilder(blobId(key)).setContentType("application/octet-stream").build();
  }

  private static Optional<byte[]> rangeFailureBytes(final StorageException e) {
    if (e.getCode() == HTTP_RANGE_NOT_SATISFIABLE) {
      return Optional.of(new byte[0]);
    }
    return notFound(e);
  }

  private static Optional<InputStream> rangeFailureStream(final StorageException e) {
    if (e.getCode() == HTTP_RANGE_NOT_SATISFIABLE) {
      return Optional.of(InputStream.nullInputStream());
    }
    return notFound(e);
  }

  private static <T> Optional<T> notFound(final StorageException e) {
    if (e.getCode() == HTTP_NOT_FOUND) {
      return Optional.empty();
    }
    throw e;
  }

  private void executeWriteWithRetry(final String key, final Runnable writeAction) {
    try {
      WRITE_RETRY.decorate(
          "write GCS object '%s' in bucket '%s'".formatted(basePath + key, bucket),
          () -> {
            writeAction.run();
            return Boolean.TRUE;
          },
          ignored -> false);
    } catch (final RuntimeException e) {
      throw e;
    } catch (final Exception e) {
      throw new RuntimeException(
          "Failed to write GCS object '%s' in bucket '%s'".formatted(basePath + key, bucket), e);
    }
  }

  private static RetryConfiguration writeRetryConfiguration() {
    final var config = new RetryConfiguration();
    config.setMaxRetries(MAX_WRITE_RETRIES);
    config.setMinRetryDelay(MIN_WRITE_RETRY_DELAY);
    config.setMaxRetryDelay(MAX_WRITE_RETRY_DELAY);
    return config;
  }

  private static boolean isRetryableWriteError(final Throwable error) {
    return Stream.iterate(error, Objects::nonNull, Throwable::getCause)
        .limit(MAX_CAUSE_DEPTH)
        .anyMatch(
            current ->
                current instanceof final StorageException se
                    && (se.isRetryable()
                        || (se.getCode() >= 500 && se.getCode() < 600)
                        || (se.getCode() == 0 && hasIoCause(se))));
  }

  private static boolean hasIoCause(final Throwable error) {
    return Stream.iterate(error.getCause(), Objects::nonNull, Throwable::getCause)
        .limit(MAX_CAUSE_DEPTH)
        .anyMatch(IOException.class::isInstance);
  }

  private static void moveAtomically(final Path temp, final Path target) throws IOException {
    try {
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (final AtomicMoveNotSupportedException ignored) {
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteQuietly(final @Nullable Path temp) {
    if (temp != null) {
      try {
        Files.deleteIfExists(temp);
      } catch (final IOException ignored) {
        // best-effort temp cleanup
      }
    }
  }

  private static void closeQuietly(final ReadChannel reader) {
    try {
      reader.close();
    } catch (final Exception ignored) {
      // best-effort close
    }
  }

  /** Serves one eagerly probed byte before delegating all subsequent reads to {@code delegate}. */
  private static final class PrefixedInputStream extends InputStream {

    private final byte firstByte;
    private final InputStream delegate;
    private boolean consumedFirst;

    private PrefixedInputStream(final byte firstByte, final InputStream delegate) {
      this.firstByte = firstByte;
      this.delegate = delegate;
    }

    @Override
    public int read() throws IOException {
      if (!consumedFirst) {
        consumedFirst = true;
        return firstByte & 0xFF;
      }
      return delegate.read();
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (len == 0) {
        return 0;
      }
      if (!consumedFirst) {
        consumedFirst = true;
        b[off] = firstByte;
        if (len == 1) {
          return 1;
        }
        final int rest = delegate.read(b, off + 1, len - 1);
        return rest < 0 ? 1 : 1 + rest;
      }
      return delegate.read(b, off, len);
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }
}

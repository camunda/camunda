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
import com.google.cloud.WriteChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.StorageBatch;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupStoreFiles;
import io.camunda.zeebe.backup.common.DeleteBatches;
import io.camunda.zeebe.backup.common.DeleteRetry;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.BatchOperationException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed directly by the Google Cloud Storage client. It does not bound its own
 * concurrency; {@link GcsBackupStore} wraps it in a {@link
 * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore} sharing the transfer semaphore of
 * {@link FileSetManager} so virtual-thread fan-out cannot exhaust connections.
 *
 * <p>{@link BlobListOption#startOffset(String)} is inclusive, so any boundary object equal to
 * {@code startAfter} is dropped client-side to satisfy the exclusive {@link ObjectStore#list}
 * contract.
 *
 * <p>The client does not retry unconditional creates, so writes are retried here, within the
 * configured {@link GcsBackupConfig.Retry} budget: at most {@code maxAttempts} calls, and no retry
 * starting after {@code totalTimeout} has passed since the first attempt. Retries back off with
 * jitter.
 */
@NullMarked
final class GcsObjectStore implements ObjectStore {

  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final int MAX_LIST_PAGE_SIZE = 1000;
  private static final int MAX_DELETE_BATCH_SIZE = FileSetManager.MAX_DELETE_BATCH_SIZE;
  private static final int DEFAULT_MAX_WRITE_ATTEMPTS = 5;
  private static final int MAX_CAUSE_DEPTH = 20;
  private static final int MAX_REPORTED_DELETE_FAILURES = 5;
  private static final int COPY_BUFFER_SIZE = 256 * 1024;
  private static final Duration MIN_WRITE_RETRY_DELAY = Duration.ofMillis(50);
  private static final Duration MAX_WRITE_RETRY_DELAY = Duration.ofSeconds(2);

  private final DeleteRetry deleteRetry;
  private final Storage client;
  private final String bucket;
  private final String basePath;
  private final int bufferSize;
  private final GcsBackupConfig.Retry writeRetry;

  /**
   * @param bufferSize files up to this size are uploaded with a single request, larger ones with a
   *     resumable upload using chunks of this size
   * @param writeRetry the configured retry budget, applied to writes as a whole
   */
  GcsObjectStore(
      final Storage client,
      final String bucket,
      final String basePath,
      final int bufferSize,
      final GcsBackupConfig.Retry writeRetry) {
    this(client, bucket, basePath, bufferSize, writeRetry, DeleteRetry.DEFAULT);
  }

  GcsObjectStore(
      final Storage client,
      final String bucket,
      final String basePath,
      final int bufferSize,
      final GcsBackupConfig.Retry writeRetry,
      final DeleteRetry deleteRetry) {
    this.deleteRetry = deleteRetry;
    this.client = Objects.requireNonNull(client, "client");
    this.bucket = Objects.requireNonNull(bucket, "bucket");
    this.basePath = Objects.requireNonNull(basePath, "basePath");
    this.bufferSize = bufferSize;
    this.writeRetry = Objects.requireNonNull(writeRetry, "writeRetry");
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    executeWriteWithRetry(key, () -> client.create(blobInfo(key), content));
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    try {
      final var attributes = Files.readAttributes(file, BasicFileAttributes.class);
      if (!attributes.isRegularFile()) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      if (attributes.size() <= bufferSize) {
        // a single request; a resumable upload needs an extra request to start its session
        final var content = Files.readAllBytes(file);
        executeWriteWithRetry(key, () -> client.create(blobInfo(key), content));
      } else {
        putFileResumably(key, file);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Streams the file once through a resumable upload session. Only opening the session is retried
   * here: the client never retries it, since it is a non-idempotent create. Once open, the client
   * retries every chunk itself ({@code BlobWriteChannelV2} writes chunks as idempotent requests),
   * so a transient failure does not restart a multi-gigabyte upload from the first byte.
   */
  private void putFileResumably(final String key, final Path file) throws IOException {
    final WriteChannel writer = executeWriteWithRetry(key, () -> client.writer(blobInfo(key)));
    writer.setChunkSize(bufferSize);
    try (final var source = FileChannel.open(file, StandardOpenOption.READ)) {
      final var buffer = ByteBuffer.allocate(Math.min(bufferSize, COPY_BUFFER_SIZE));
      while (source.read(buffer) >= 0) {
        buffer.flip();
        while (buffer.hasRemaining()) {
          writer.write(buffer);
        }
        buffer.clear();
      }
    }
    // Closing finalizes the object, so it is skipped on failure: an unfinished session never
    // becomes visible, whereas closing would commit a truncated object.
    writer.close();
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    try {
      return Optional.of(client.readAllBytes(blobId(key)));
    } catch (final StorageException e) {
      return notFound(e);
    }
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
    final var normalizedTarget = target.toAbsolutePath().normalize();
    final var temp = ObjectStore.temporarySibling(normalizedTarget);
    boolean moved = false;
    try {
      final var parent = normalizedTarget.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      client.downloadTo(blobId(key), temp);
      BackupStoreFiles.moveAtomically(temp, normalizedTarget);
      moved = true;
      return true;
    } catch (final StorageException e) {
      if (e.getCode() == HTTP_NOT_FOUND) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      if (!moved) {
        BackupStoreFiles.deleteQuietly(temp);
      }
    }
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    return doOpenStream(key, -1L, -1L);
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    try (final var reader = client.reader(blobId(key))) {
      reader.seek(offset);
      reader.limit(offset + length);
      // reads incrementally, so a large length against a small object never allocates it up front
      return Optional.of(Channels.newInputStream(reader).readNBytes(length));
    } catch (final StorageException e) {
      return rangeFailureBytes(e);
    } catch (final IOException e) {
      // ReadChannel opens lazily and wraps HTTP failures in an IOException.
      if (e.getCause() instanceof final StorageException se) {
        return rangeFailureBytes(se);
      }
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    return doOpenStream(key, offset, length);
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    return Optional.ofNullable(client.get(blobId(key))).map(this::toStoredObject);
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);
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
      // startOffset already excludes every name before the cursor, in GCS's UTF-8 byte order
      if (key.equals(startAfter)) {
        continue;
      }
      result.add(toStoredObject(blob));
      if (result.size() == limit) {
        break;
      }
    }
    return result;
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    client.delete(blobId(key));
  }

  @Override
  public void delete(final Collection<String> keys) {
    DeleteBatches.forEach(
        keys,
        MAX_DELETE_BATCH_SIZE,
        batch -> submitDeleteBatch("", batch.stream().map(this::blobId).toList()));
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    final var batchIds = new ArrayList<BlobId>(MAX_DELETE_BATCH_SIZE);
    for (final Blob blob :
        client.list(bucket, BlobListOption.prefix(basePath + prefix)).iterateAll()) {
      // Folder markers created by the console or other tools are not objects of this store: list
      // skips them, so deletePrefix leaves them in place.
      if (blob.getName().endsWith("/")) {
        continue;
      }
      batchIds.add(blob.getBlobId());
      if (batchIds.size() == MAX_DELETE_BATCH_SIZE) {
        submitDeleteBatch(prefix, batchIds);
        batchIds.clear();
      }
    }
    if (!batchIds.isEmpty()) {
      submitDeleteBatch(prefix, batchIds);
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

  private void submitDeleteBatch(final String prefix, final List<BlobId> blobIds) {
    final var failures =
        deleteRetry.run(
            blobIds,
            this::deleteBlobs,
            failure -> {
              final int status = failure.error().getCode();
              return status == 429 || (status >= 500 && status < 600);
            },
            DeleteFailure::blobId);
    if (!failures.isEmpty()) {
      throw new BatchOperationException(
          formatDeleteFailures(prefix, failures), failures.getFirst().error()) {};
    }
  }

  private List<DeleteFailure> deleteBlobs(final List<BlobId> blobIds) {
    final StorageBatch batch = client.batch();
    final var failures = new ArrayList<DeleteFailure>();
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
                    failures.add(new DeleteFailure(blobId, exception));
                  }
                }
              });
    }
    batch.submit();
    return failures;
  }

  private String formatDeleteFailures(final String prefix, final List<DeleteFailure> failures) {
    final var sample =
        failures.stream()
            .limit(MAX_REPORTED_DELETE_FAILURES)
            .map(
                failure ->
                    "%s (%d: %s)"
                        .formatted(
                            failure.blobId().getName().substring(basePath.length()),
                            failure.error().getCode(),
                            failure.error().getMessage()))
            .collect(Collectors.joining(", "));
    final var scope = prefix.isEmpty() ? "" : " under prefix '%s'".formatted(prefix);
    return "Failed to delete %d objects%s: %s".formatted(failures.size(), scope, sample);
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

  /**
   * GCS's default IdempotencyStrategy treats unconditional creates (no ifGenerationMatch) as
   * non-idempotent and refuses to retry even transient keep-alive resets or 5xx responses.
   * ObjectStore writes are last-writer-wins and idempotent, so retry transient StorageExceptions.
   */
  private <T> T executeWriteWithRetry(final String key, final Supplier<T> writeAction) {
    final int maxAttempts =
        Math.max(1, writeRetry.maxAttempts().orElse(DEFAULT_MAX_WRITE_ATTEMPTS));
    final var deadline = writeRetry.totalTimeout().map(timeout -> Instant.now().plus(timeout));
    long delayMillis = MIN_WRITE_RETRY_DELAY.toMillis();

    for (int attempt = 1; ; attempt++) {
      try {
        return writeAction.get();
      } catch (final RuntimeException e) {
        if (Thread.currentThread().isInterrupted()) {
          throw interruptedWrite(key, e);
        }
        if (attempt >= maxAttempts || !isRetryableWriteError(e)) {
          throw e;
        }
        // equal jitter, so concurrent writers do not retry in lockstep after a GCS hiccup
        final long cappedMillis = Math.min(delayMillis, MAX_WRITE_RETRY_DELAY.toMillis());
        final long halfMillis = Math.max(1L, cappedMillis / 2);
        final long sleepMillis =
            halfMillis + ThreadLocalRandom.current().nextLong(cappedMillis - halfMillis + 1);
        if (deadline.isPresent()) {
          final long remainingMillis = Duration.between(Instant.now(), deadline.get()).toMillis();
          if (remainingMillis <= 0 || sleepMillis >= remainingMillis) {
            throw e;
          }
        }
        try {
          Thread.sleep(sleepMillis);
        } catch (final InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw interruptedWrite(key, interrupted);
        }
        if (deadline.isPresent() && !Instant.now().isBefore(deadline.get())) {
          throw e;
        }
        delayMillis = Math.min(delayMillis * 2, MAX_WRITE_RETRY_DELAY.toMillis());
      }
    }
  }

  private UncheckedIOException interruptedWrite(final String key, final Throwable cause) {
    final var interrupted =
        new InterruptedIOException(
            "Interrupted while writing GCS object '%s'".formatted(basePath + key));
    interrupted.initCause(cause);
    return new UncheckedIOException(interrupted);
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

  private static void closeQuietly(final ReadChannel reader) {
    try {
      reader.close();
    } catch (final Exception ignored) {
      // best-effort close
    }
  }

  private record DeleteFailure(BlobId blobId, StorageException error) {}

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

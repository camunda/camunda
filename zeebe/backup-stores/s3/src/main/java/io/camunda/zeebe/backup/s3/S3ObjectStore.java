/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupDeletionIncomplete;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.core.FileTransformerConfiguration;
import software.amazon.awssdk.core.FileTransformerConfiguration.FailureBehavior;
import software.amazon.awssdk.core.FileTransformerConfiguration.FileWriteOption;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * {@link ObjectStore} backed directly by {@link S3AsyncClient}, awaiting Netty futures on the
 * calling virtual thread. Objects are written verbatim, deliberately bypassing legacy {@link
 * FileSetManager} compression so ranged reads see exact byte offsets.
 *
 * <p>{@link #putFile(String, Path)} uses single-PUT uploads for files up to the multipart threshold
 * and switches opportunistically to bounded-concurrency multipart uploads above it so large
 * snapshot files and rollups avoid S3's 5 GiB single-PUT limit and stream directly from disk.
 */
final class S3ObjectStore implements ObjectStore {

  static final long DEFAULT_MULTIPART_THRESHOLD_BYTES = 16L * 1024 * 1024;
  static final long DEFAULT_MULTIPART_PART_SIZE_BYTES = 8L * 1024 * 1024;
  private static final int MAX_MULTIPART_PARTS = 10_000;
  private static final int MAX_PART_CONCURRENCY_PER_UPLOAD = 4;
  private static final int MAX_KEYS_PER_PAGE = 1000;
  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final long ABORT_TIMEOUT_SECONDS = 30;
  private static final String DOWNLOAD_TEMP_SUFFIX = ".download-tmp";
  private static final FileTransformerConfiguration DOWNLOAD_FILE_CONFIG =
      FileTransformerConfiguration.builder()
          .fileWriteOption(FileWriteOption.CREATE_OR_REPLACE_EXISTING)
          .failureBehavior(FailureBehavior.DELETE)
          .build();

  private final S3AsyncClient client;
  private final String bucket;
  private final String basePath;
  private final ReplicationAwaiter replicationAwaiter;
  private final long multipartThresholdBytes;
  private final long multipartPartSizeBytes;
  private final int maxPartConcurrency;

  S3ObjectStore(
      final S3AsyncClient client,
      final String bucket,
      final String basePath,
      final ReplicationAwaiter replicationAwaiter,
      final int maxConcurrentUploads) {
    this(
        client,
        bucket,
        basePath,
        replicationAwaiter,
        DEFAULT_MULTIPART_THRESHOLD_BYTES,
        DEFAULT_MULTIPART_PART_SIZE_BYTES,
        Math.clamp(maxConcurrentUploads, 1, MAX_PART_CONCURRENCY_PER_UPLOAD));
  }

  S3ObjectStore(
      final S3AsyncClient client,
      final String bucket,
      final String basePath,
      final ReplicationAwaiter replicationAwaiter,
      final long multipartThresholdBytes,
      final long multipartPartSizeBytes,
      final int maxPartConcurrency) {
    if (multipartThresholdBytes < 0) {
      throw new IllegalArgumentException(
          "Expected multipartThresholdBytes >= 0, got " + multipartThresholdBytes);
    }
    if (multipartPartSizeBytes <= 0) {
      throw new IllegalArgumentException(
          "Expected multipartPartSizeBytes > 0, got " + multipartPartSizeBytes);
    }
    if (maxPartConcurrency <= 0) {
      throw new IllegalArgumentException(
          "Expected maxPartConcurrency > 0, got " + maxPartConcurrency);
    }
    this.client = Objects.requireNonNull(client, "client");
    this.bucket = Objects.requireNonNull(bucket, "bucket");
    this.basePath = Objects.requireNonNull(basePath, "basePath");
    this.replicationAwaiter = Objects.requireNonNull(replicationAwaiter, "replicationAwaiter");
    this.multipartThresholdBytes = multipartThresholdBytes;
    this.multipartPartSizeBytes = multipartPartSizeBytes;
    this.maxPartConcurrency = maxPartConcurrency;
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    await(
        client.putObject(
            req -> req.bucket(bucket).key(basePath + key), AsyncRequestBody.fromBytes(content)));
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    final long fileSize;
    try {
      final var attrs = Files.readAttributes(file, BasicFileAttributes.class);
      if (!attrs.isRegularFile()) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      fileSize = attrs.size();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }

    final var fullKey = basePath + key;
    if (fileSize <= multipartThresholdBytes) {
      await(
          client.putObject(
              req -> req.bucket(bucket).key(fullKey), AsyncRequestBody.fromFile(file)));
      return;
    }

    final long effectivePartSize =
        Math.max(multipartPartSizeBytes, Math.ceilDiv(fileSize, MAX_MULTIPART_PARTS));
    uploadMultipart(fullKey, file, fileSize, effectivePartSize);
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    try {
      final var response =
          await(
              client.getObject(
                  req -> req.bucket(bucket).key(basePath + key),
                  AsyncResponseTransformer.toBytes()));
      return Optional.of(response.asByteArray());
    } catch (final RuntimeException e) {
      if (isNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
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
      await(
          client.getObject(
              req -> req.bucket(bucket).key(basePath + key),
              AsyncResponseTransformer.toFile(temp, DOWNLOAD_FILE_CONFIG)));
      moveAtomically(temp, normalizedTarget);
      return true;
    } catch (final IOException e) {
      deleteQuietly(temp);
      throw new UncheckedIOException(e);
    } catch (final RuntimeException e) {
      deleteQuietly(temp);
      if (isNotFound(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    try {
      return Optional.of(
          await(
              client.getObject(
                  req -> req.bucket(bucket).key(basePath + key),
                  AsyncResponseTransformer.toBlockingInputStream())));
    } catch (final RuntimeException e) {
      if (isNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var range = rangeHeader(offset, length);
    try {
      final var response =
          await(
              client.getObject(
                  req -> req.bucket(bucket).key(basePath + key).range(range),
                  AsyncResponseTransformer.toBytes()));
      return Optional.of(response.asByteArray());
    } catch (final RuntimeException e) {
      if (isRangeNotSatisfiable(e)) {
        return Optional.of(new byte[0]);
      }
      if (isNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    final var range = rangeHeader(offset, length);
    try {
      return Optional.of(
          await(
              client.getObject(
                  req -> req.bucket(bucket).key(basePath + key).range(range),
                  AsyncResponseTransformer.toBlockingInputStream())));
    } catch (final RuntimeException e) {
      if (isRangeNotSatisfiable(e)) {
        return Optional.of(InputStream.nullInputStream());
      }
      if (isNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    try {
      final var response = await(client.headObject(req -> req.bucket(bucket).key(basePath + key)));
      return Optional.of(new StoredObject(key, response.contentLength(), response.lastModified()));
    } catch (final RuntimeException e) {
      if (isNotFound(e)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);

    final var collected = new ArrayList<StoredObject>();
    String continuationToken = null;
    while (collected.size() < limit) {
      final int remaining = limit - collected.size();
      final var request =
          ListObjectsV2Request.builder()
              .bucket(bucket)
              .prefix(basePath + prefix)
              .maxKeys(Math.min(remaining, MAX_KEYS_PER_PAGE));
      if (continuationToken != null) {
        request.continuationToken(continuationToken);
      } else if (startAfter != null) {
        // Exclusive by S3 specification: returns keys sorting strictly after startAfter.
        request.startAfter(basePath + startAfter);
      }

      final var response = await(client.listObjectsV2(request.build()));
      for (final S3Object object : response.contents()) {
        if (object.key().length() <= basePath.length()) {
          continue;
        }
        final var relativeKey = object.key().substring(basePath.length());
        if (relativeKey.endsWith("/")) {
          continue;
        }
        collected.add(new StoredObject(relativeKey, object.size(), object.lastModified()));
        if (collected.size() == limit) {
          break;
        }
      }
      if (!Boolean.TRUE.equals(response.isTruncated())) {
        break;
      }
      continuationToken = response.nextContinuationToken();
    }
    return collected;
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    await(client.deleteObject(req -> req.bucket(bucket).key(basePath + key)));
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validatePrefix(prefix);
    String startAfter = null;
    while (true) {
      final var page = list(prefix, startAfter, MAX_KEYS_PER_PAGE);
      if (page.isEmpty()) {
        return;
      }
      final var ids =
          page.stream()
              .map(o -> ObjectIdentifier.builder().key(basePath + o.key()).build())
              .toList();
      final var response =
          await(
              client.deleteObjects(
                  req ->
                      req.bucket(bucket)
                          .delete(Delete.builder().objects(ids).quiet(true).build())));
      final var realErrors =
          response.errors().stream().filter(err -> !"NoSuchKey".equals(err.code())).toList();
      if (!realErrors.isEmpty()) {
        throw new BackupDeletionIncomplete(formatDeleteErrors(prefix, realErrors));
      }
      if (page.size() < MAX_KEYS_PER_PAGE) {
        return;
      }
      startAfter = page.getLast().key();
    }
  }

  @Override
  public void awaitReplication(final Collection<String> keys) {
    ObjectStore.validateKeys(keys);
    if (keys.isEmpty()) {
      return;
    }
    final var prefixedKeys = keys.stream().map(key -> basePath + key).toList();
    await(replicationAwaiter.awaitReplication(prefixedKeys, replicationAwaiter.deadline()));
  }

  private void uploadMultipart(
      final String fullKey, final Path file, final long fileSize, final long partSize) {
    final var uploadId =
        await(client.createMultipartUpload(req -> req.bucket(bucket).key(fullKey))).uploadId();
    final int partCount = Math.toIntExact(Math.ceilDiv(fileSize, partSize));
    final var completedParts = new CompletedPart[partCount];
    final var failed = new AtomicBoolean(false);
    final var permits = new Semaphore(Math.min(maxPartConcurrency, partCount));

    try {
      final var futures = new ArrayList<Future<?>>(partCount);
      try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int partIndex = 0; partIndex < partCount; partIndex++) {
          final int idx = partIndex;
          futures.add(
              executor.submit(
                  () -> {
                    acquirePermit(permits);
                    try {
                      if (failed.get()) {
                        return;
                      }
                      completedParts[idx] =
                          uploadPart(fullKey, uploadId, file, fileSize, partSize, idx);
                    } catch (final Throwable t) {
                      failed.set(true);
                      throw t;
                    } finally {
                      permits.release();
                    }
                  }));
        }
        awaitPartFutures(futures, failed);
      }
      // try-with-resources has joined all part virtual threads before completing the upload.
      await(
          client.completeMultipartUpload(
              req ->
                  req.bucket(bucket)
                      .key(fullKey)
                      .uploadId(uploadId)
                      .multipartUpload(
                          CompletedMultipartUpload.builder()
                              .parts(Arrays.asList(completedParts))
                              .build())));
    } catch (final Throwable failure) {
      // All in-flight part requests have drained because the executor scope has exited.
      abortMultipartQuietly(fullKey, uploadId, failure);
      rethrow(failure);
    }
  }

  private CompletedPart uploadPart(
      final String fullKey,
      final String uploadId,
      final Path file,
      final long fileSize,
      final long partSize,
      final int partIndex) {
    final int partNumber = partIndex + 1;
    final long position = partIndex * partSize;
    final long length = Math.min(partSize, fileSize - position);
    final var body =
        AsyncRequestBody.fromFile(cfg -> cfg.path(file).position(position).numBytesToRead(length));
    final var response =
        await(
            client.uploadPart(
                req ->
                    req.bucket(bucket)
                        .key(fullKey)
                        .uploadId(uploadId)
                        .partNumber(partNumber)
                        .contentLength(length),
                body));
    return CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build();
  }

  private static void awaitPartFutures(final List<Future<?>> futures, final AtomicBoolean failed) {
    for (int i = 0; i < futures.size(); i++) {
      try {
        futures.get(i).get();
      } catch (final InterruptedException e) {
        failed.set(true);
        cancelRemaining(futures, i);
        Thread.currentThread().interrupt();
        throw interrupted(e);
      } catch (final ExecutionException e) {
        failed.set(true);
        cancelRemaining(futures, i + 1);
        rethrow(e.getCause());
      }
    }
  }

  private static void cancelRemaining(final List<Future<?>> futures, final int fromIndex) {
    for (int j = fromIndex; j < futures.size(); j++) {
      futures.get(j).cancel(true);
    }
  }

  private void abortMultipartQuietly(
      final String fullKey, final String uploadId, final Throwable failure) {
    final boolean wasInterrupted = Thread.interrupted();
    try {
      client
          .abortMultipartUpload(req -> req.bucket(bucket).key(fullKey).uploadId(uploadId))
          .get(ABORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (final Throwable abortError) {
      if (abortError instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      failure.addSuppressed(unwrap(abortError));
    } finally {
      if (wasInterrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void acquirePermit(final Semaphore semaphore) {
    try {
      semaphore.acquire();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw interrupted(e);
    }
  }

  private static <T> T await(final CompletableFuture<T> future) {
    try {
      return future.get();
    } catch (final InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw interrupted(e);
    } catch (final ExecutionException e) {
      rethrow(e.getCause());
      throw new AssertionError("unreachable");
    }
  }

  private static UncheckedIOException interrupted(final InterruptedException e) {
    final var io = new InterruptedIOException("Interrupted while waiting for S3 operation");
    io.initCause(e);
    return new UncheckedIOException(io);
  }

  private static String rangeHeader(final long offset, final long length) {
    return "bytes=%d-%d".formatted(offset, offset + length - 1);
  }

  private static String formatDeleteErrors(final String prefix, final List<S3Error> errors) {
    final var sample =
        errors.stream()
            .limit(5)
            .map(e -> "%s (%s: %s)".formatted(e.key(), e.code(), e.message()))
            .collect(Collectors.joining(", "));
    return "Failed to delete %d objects under prefix '%s': %s"
        .formatted(errors.size(), prefix, sample);
  }

  private static boolean isNotFound(final Throwable throwable) {
    final var cause = unwrap(throwable);
    return cause instanceof NoSuchKeyException
        || (cause instanceof final S3Exception e && e.statusCode() == HTTP_NOT_FOUND);
  }

  private static boolean isRangeNotSatisfiable(final Throwable throwable) {
    return unwrap(throwable) instanceof final S3Exception e
        && e.statusCode() == HTTP_RANGE_NOT_SATISFIABLE;
  }

  private static void rethrow(final @Nullable Throwable throwable) {
    final var cause =
        throwable == null ? new RuntimeException("S3 operation failed") : unwrap(throwable);
    if (cause instanceof final RuntimeException e) {
      throw e;
    }
    if (cause instanceof final Error e) {
      throw e;
    }
    if (cause instanceof final IOException e) {
      throw new UncheckedIOException(e);
    }
    throw new RuntimeException(cause);
  }

  private static Throwable unwrap(final Throwable t) {
    var current = t;
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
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
}

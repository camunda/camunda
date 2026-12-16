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
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.BackupStoreFiles;
import io.camunda.zeebe.backup.common.DeleteBatches;
import io.camunda.zeebe.backup.common.DeleteRetry;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupDeletionIncomplete;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.core.FileTransformerConfiguration;
import software.amazon.awssdk.core.FileTransformerConfiguration.FailureBehavior;
import software.amazon.awssdk.core.FileTransformerConfiguration.FileWriteOption;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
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
 * <p>Writes go through {@link S3ObjectUploader}, which switches to multipart uploads for large
 * files.
 *
 * <p>This store does not limit concurrency itself. {@link S3BackupStore} wraps it in a {@link
 * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore} whose single semaphore it shares
 * with the legacy {@link FileSetManager}, so every operation of either, including streams that are
 * still open, counts against the same bound of half the client's connections. Only the parts of an
 * unthrottled multipart upload above the threshold run in parallel within one admitted call,
 * against the remaining half of the Netty connection pool.
 */
final class S3ObjectStore implements ObjectStore {

  private static final int MAX_DELETE_BATCH_SIZE = 1000;
  private static final int MAX_KEYS_PER_PAGE = 1000;
  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final String NO_SUCH_BUCKET = "NoSuchBucket";
  private static final FileTransformerConfiguration DOWNLOAD_FILE_CONFIG =
      FileTransformerConfiguration.builder()
          .fileWriteOption(FileWriteOption.CREATE_OR_REPLACE_EXISTING)
          .failureBehavior(FailureBehavior.DELETE)
          .build();

  private final DeleteRetry deleteRetry;
  private final S3AsyncClient client;
  private final String bucket;
  private final String basePath;
  private final ReplicationAwaiter replicationAwaiter;
  private final S3ObjectUploader uploader;

  /**
   * Writes go through an {@link S3ObjectUploader} created from {@code readRateLimiter} and {@code
   * apiCallTimeout}; see there for what they bound.
   */
  S3ObjectStore(
      final S3AsyncClient client,
      final String bucket,
      final String basePath,
      final ReplicationAwaiter replicationAwaiter,
      final ExecutorService executor,
      final BackupReadRateLimiter readRateLimiter,
      final Optional<Duration> apiCallTimeout) {
    this(
        client,
        bucket,
        basePath,
        replicationAwaiter,
        executor,
        readRateLimiter,
        apiCallTimeout,
        S3ObjectUploader.DEFAULT_MULTIPART_THRESHOLD_BYTES,
        S3ObjectUploader.DEFAULT_MULTIPART_PART_SIZE_BYTES);
  }

  S3ObjectStore(
      final S3AsyncClient client,
      final String bucket,
      final String basePath,
      final ReplicationAwaiter replicationAwaiter,
      final ExecutorService executor,
      final BackupReadRateLimiter readRateLimiter,
      final Optional<Duration> apiCallTimeout,
      final long multipartThresholdBytes,
      final long multipartPartSizeBytes) {
    this(
        client,
        bucket,
        basePath,
        replicationAwaiter,
        executor,
        readRateLimiter,
        apiCallTimeout,
        multipartThresholdBytes,
        multipartPartSizeBytes,
        DeleteRetry.DEFAULT);
  }

  S3ObjectStore(
      final S3AsyncClient client,
      final String bucket,
      final String basePath,
      final ReplicationAwaiter replicationAwaiter,
      final ExecutorService executor,
      final BackupReadRateLimiter readRateLimiter,
      final Optional<Duration> apiCallTimeout,
      final long multipartThresholdBytes,
      final long multipartPartSizeBytes,
      final DeleteRetry deleteRetry) {
    this.deleteRetry = deleteRetry;
    this.client = Objects.requireNonNull(client, "client");
    this.bucket = Objects.requireNonNull(bucket, "bucket");
    this.basePath = Objects.requireNonNull(basePath, "basePath");
    this.replicationAwaiter = Objects.requireNonNull(replicationAwaiter, "replicationAwaiter");
    uploader =
        new S3ObjectUploader(
            client,
            bucket,
            executor,
            readRateLimiter,
            apiCallTimeout,
            multipartThresholdBytes,
            multipartPartSizeBytes);
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    uploader.put(basePath + key, content);
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    uploader.putFile(basePath + key, file);
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    uploader.putStagedFile(basePath + key, file);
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
    final var temp = ObjectStore.temporarySibling(normalizedTarget);
    boolean moved = false;
    try {
      final var parent = normalizedTarget.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      await(
          client.getObject(
              req -> req.bucket(bucket).key(basePath + key),
              AsyncResponseTransformer.toFile(temp, DOWNLOAD_FILE_CONFIG)));
      BackupStoreFiles.moveAtomically(temp, normalizedTarget);
      moved = true;
      return true;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    } catch (final RuntimeException e) {
      if (isNotFound(e)) {
        return false;
      }
      throw e;
    } finally {
      if (!moved) {
        BackupStoreFiles.deleteQuietly(temp);
      }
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
        // Folder markers created by the S3 console or other tools are not objects of this store:
        // list skips them, so deletePrefix leaves them in place.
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
  public void delete(final Collection<String> keys) {
    DeleteBatches.forEach(keys, MAX_DELETE_BATCH_SIZE, batch -> submitDeleteBatch("", batch));
  }

  private void submitDeleteBatch(final String prefix, final List<String> keys) {
    final var errors =
        deleteRetry.run(
            keys.stream().map(key -> basePath + key).toList(),
            this::deleteObjects,
            error ->
                switch (error.code()) {
                  case "SlowDown", "InternalError", "ServiceUnavailable", "RequestTimeout" -> true;
                  case null, default -> false;
                },
            S3Error::key);
    if (!errors.isEmpty()) {
      throw new BackupDeletionIncomplete(formatDeleteErrors(prefix, errors));
    }
  }

  private List<S3Error> deleteObjects(final List<String> keys) {
    final var ids = keys.stream().map(key -> ObjectIdentifier.builder().key(key).build()).toList();
    final var response =
        await(
            client.deleteObjects(
                req ->
                    req.bucket(bucket).delete(Delete.builder().objects(ids).quiet(true).build())));
    return response.errors().stream().filter(err -> !"NoSuchKey".equals(err.code())).toList();
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    String startAfter = null;
    while (true) {
      final var page = list(prefix, startAfter, MAX_DELETE_BATCH_SIZE);
      if (page.isEmpty()) {
        return;
      }
      submitDeleteBatch(prefix, page.stream().map(StoredObject::key).toList());
      if (page.size() < MAX_DELETE_BATCH_SIZE) {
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

  static <T> T await(final CompletableFuture<T> future) {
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

  static UncheckedIOException interrupted(final InterruptedException e) {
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
    final var scope = prefix.isEmpty() ? "" : " under prefix '%s'".formatted(prefix);
    return "Failed to delete %d objects%s: %s".formatted(errors.size(), scope, sample);
  }

  /**
   * Whether the object is missing. A missing bucket also answers 404 but is a storage error; only
   * HEAD responses, which carry no error code, are treated as missing objects on a bare 404.
   */
  private static boolean isNotFound(final Throwable throwable) {
    final var cause = unwrap(throwable);
    if (cause instanceof NoSuchKeyException) {
      return true;
    }
    if (cause instanceof NoSuchBucketException || !(cause instanceof final S3Exception e)) {
      return false;
    }
    final var details = e.awsErrorDetails();
    final var errorCode = details == null ? null : details.errorCode();
    return e.statusCode() == HTTP_NOT_FOUND && !NO_SUCH_BUCKET.equals(errorCode);
  }

  private static boolean isRangeNotSatisfiable(final Throwable throwable) {
    return unwrap(throwable) instanceof final S3Exception e
        && e.statusCode() == HTTP_RANGE_NOT_SATISFIABLE;
  }

  static void rethrow(final @Nullable Throwable throwable) {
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

  static Throwable unwrap(final Throwable t) {
    var current = t;
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }
}

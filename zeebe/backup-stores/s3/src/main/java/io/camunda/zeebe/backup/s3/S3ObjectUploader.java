/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static io.camunda.zeebe.backup.s3.S3ObjectStore.await;
import static io.camunda.zeebe.backup.s3.S3ObjectStore.interrupted;
import static io.camunda.zeebe.backup.s3.S3ObjectStore.rethrow;
import static io.camunda.zeebe.backup.s3.S3ObjectStore.unwrap;

import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import software.amazon.awssdk.awscore.AwsRequest;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;

/**
 * Writes objects for {@link S3ObjectStore}. File uploads read their source through the broker's
 * read rate limiter, unless the file was freshly staged.
 *
 * <p>Files up to the multipart threshold are uploaded with a single PUT; larger files with a
 * multipart upload, so large snapshot files and rollups avoid S3's 5 GiB single-PUT limit and
 * stream directly from disk.
 *
 * <p>The uploader holds no permits itself: each {@code put}, {@code putFile}, or {@code
 * putStagedFile} call is admitted by the single {@link
 * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore} semaphore that {@link
 * S3BackupStore} shares with {@link FileSetManager}. Each call uses at most one HTTP connection at
 * a time: the parts of a multipart upload are uploaded one after another, so a permit corresponds
 * to at most one connection. That semaphore takes half of the client's connections, leaving the
 * rest of the Netty connection pool for other requests, which wait at most the configured
 * connection acquisition timeout for a connection. Multi-file and multi-partition workloads
 * parallelize across permits.
 *
 * <p>A broker that crashes abruptly (for example {@code SIGKILL} or OOM) cannot abort its
 * in-progress multipart uploads, and S3 keeps their parts (and bills their storage) until they are
 * aborted. Configure an {@code AbortIncompleteMultipartUpload} lifecycle rule on the bucket to
 * clean them up.
 */
final class S3ObjectUploader {

  static final long DEFAULT_MULTIPART_THRESHOLD_BYTES = 16L * 1024 * 1024;
  static final long DEFAULT_MULTIPART_PART_SIZE_BYTES = 8L * 1024 * 1024;
  private static final int MAX_MULTIPART_PARTS = 10_000;
  private static final int MAX_ABORT_ATTEMPTS = 3;
  private static final long ABORT_TIMEOUT_SECONDS = 30;

  private final S3AsyncClient client;
  private final String bucket;
  private final BackupReadRateLimiter readRateLimiter;
  private final Optional<Duration> apiCallTimeout;
  private final ExecutorService limitedReadExecutor;
  private final long multipartThresholdBytes;
  private final long multipartPartSizeBytes;

  /**
   * @param readRateLimiter limits how fast uploads read local files; shared by the whole broker
   * @param apiCallTimeout the configured API call timeout, enforced for rate-limited uploads
   *     without counting the time they waited for the read limit
   */
  S3ObjectUploader(
      final S3AsyncClient client,
      final String bucket,
      final BackupReadRateLimiter readRateLimiter,
      final Optional<Duration> apiCallTimeout,
      final long multipartThresholdBytes,
      final long multipartPartSizeBytes) {
    if (multipartThresholdBytes < 0) {
      throw new IllegalArgumentException(
          "Expected multipartThresholdBytes >= 0, got " + multipartThresholdBytes);
    }
    if (multipartPartSizeBytes <= 0) {
      throw new IllegalArgumentException(
          "Expected multipartPartSizeBytes > 0, got " + multipartPartSizeBytes);
    }
    this.client = Objects.requireNonNull(client, "client");
    this.bucket = Objects.requireNonNull(bucket, "bucket");
    this.readRateLimiter = Objects.requireNonNull(readRateLimiter, "readRateLimiter");
    this.apiCallTimeout = Objects.requireNonNull(apiCallTimeout, "apiCallTimeout");
    this.multipartThresholdBytes = multipartThresholdBytes;
    this.multipartPartSizeBytes = multipartPartSizeBytes;
    limitedReadExecutor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("zeebe-backup-s3-object-store-", 0).factory());
  }

  /** Stops rate-limited uploads that are still reading local files. */
  void close() {
    limitedReadExecutor.shutdownNow();
  }

  /** Uploads {@code content} with a single PUT. */
  void put(final String fullKey, final byte[] content) {
    await(
        client.putObject(
            req -> req.bucket(bucket).key(fullKey), AsyncRequestBody.fromBytes(content)));
  }

  /** Uploads a regular file with a single PUT or, above the multipart threshold, in parts. */
  void putFile(final String fullKey, final Path file) {
    putFile(fullKey, file, readRateLimiter);
  }

  /**
   * Uploads a freshly staged scratch file bypassing {@link #readRateLimiter}, switching to a
   * multipart upload above the multipart threshold.
   */
  void putStagedFile(final String fullKey, final Path file) {
    putFile(fullKey, file, BackupReadRateLimiter.unlimited());
  }

  private void putFile(
      final String fullKey, final Path file, final BackupReadRateLimiter effectiveLimiter) {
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

    if (fileSize <= multipartThresholdBytes) {
      upload(
          file,
          0,
          fileSize,
          effectiveLimiter,
          (body, sdkApiCallTimeout) ->
              client.putObject(
                  req -> withApiCallTimeout(req.bucket(bucket).key(fullKey), sdkApiCallTimeout),
                  body));
      return;
    }

    final long partSize =
        Math.max(multipartPartSizeBytes, Math.ceilDiv(fileSize, MAX_MULTIPART_PARTS));
    uploadMultipart(fullKey, file, fileSize, partSize, effectiveLimiter);
  }

  private void uploadMultipart(
      final String fullKey,
      final Path file,
      final long fileSize,
      final long partSize,
      final BackupReadRateLimiter effectiveLimiter) {
    final var uploadId =
        await(client.createMultipartUpload(req -> req.bucket(bucket).key(fullKey))).uploadId();
    final var completedParts = new CompletedPart[Math.toIntExact(Math.ceilDiv(fileSize, partSize))];
    try {
      uploadParts(fullKey, uploadId, file, fileSize, partSize, completedParts, effectiveLimiter);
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
    } catch (final RuntimeException | Error failure) {
      abortMultipart(fullKey, uploadId, failure);
      throw failure;
    }
  }

  /**
   * Uploads the parts one after another, so at most one part request is in flight and none is left
   * running when the upload is aborted. Stops at the first failing part.
   */
  private void uploadParts(
      final String fullKey,
      final String uploadId,
      final Path file,
      final long fileSize,
      final long partSize,
      final CompletedPart[] completedParts,
      final BackupReadRateLimiter effectiveLimiter) {
    for (int index = 0; index < completedParts.length; index++) {
      completedParts[index] =
          uploadPart(fullKey, uploadId, file, fileSize, partSize, index, effectiveLimiter);
    }
  }

  private CompletedPart uploadPart(
      final String fullKey,
      final String uploadId,
      final Path file,
      final long fileSize,
      final long partSize,
      final int partIndex,
      final BackupReadRateLimiter effectiveLimiter) {
    final int partNumber = partIndex + 1;
    final long position = partIndex * partSize;
    final long length = Math.min(partSize, fileSize - position);
    final var response =
        upload(
            file,
            position,
            length,
            effectiveLimiter,
            (body, sdkApiCallTimeout) ->
                client.uploadPart(
                    req ->
                        withApiCallTimeout(
                            req.bucket(bucket)
                                .key(fullKey)
                                .uploadId(uploadId)
                                .partNumber(partNumber)
                                .contentLength(length),
                            sdkApiCallTimeout),
                    body));
    return CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build();
  }

  /**
   * Sends one upload request for {@code length} bytes of {@code file} starting at {@code position}.
   * Rate-limited reads go through the provided limiter, and their API call timeout does not count
   * the time spent waiting for it.
   */
  private <T> T upload(
      final Path file,
      final long position,
      final long length,
      final BackupReadRateLimiter effectiveLimiter,
      final UploadRequest<T> request) {
    if (length == 0) {
      return await(request.send(AsyncRequestBody.empty(), Optional.empty()));
    }
    if (effectiveLimiter.isUnlimited()) {
      return await(
          request.send(
              AsyncRequestBody.fromFile(
                  cfg -> cfg.path(file).position(position).numBytesToRead(length)),
              Optional.empty()));
    }
    return uploadRateLimited(file, position, length, effectiveLimiter, request);
  }

  private <T> T uploadRateLimited(
      final Path file,
      final long position,
      final long length,
      final BackupReadRateLimiter effectiveLimiter,
      final UploadRequest<T> request) {
    try (final var in = effectiveLimiter.wrap(new FileRangeInputStream(file, position, length))) {
      final var upload =
          request.send(
              AsyncRequestBody.fromInputStream(in, length, limitedReadExecutor),
              apiCallTimeout.map(timeout -> FileSetManager.sdkApiCallTimeout(timeout, length)));
      if (apiCallTimeout.isEmpty()) {
        return await(upload);
      }
      try {
        return FileSetManager.joinWithin(upload, apiCallTimeout.get(), in::waited);
      } catch (final CompletionException e) {
        if (e.getCause() instanceof final InterruptedException interruption) {
          throw interrupted(interruption);
        }
        rethrow(e.getCause());
        throw new AssertionError("unreachable");
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Aborts the multipart upload and verifies that no parts remain: S3 may still store a part whose
   * request was in progress during the abort, so the abort is repeated until listing the upload's
   * parts shows none or the upload is gone.
   */
  private void abortMultipart(
      final String fullKey, final String uploadId, final Throwable failure) {
    final boolean wasInterrupted = Thread.interrupted();
    try {
      for (int attempt = 1; attempt <= MAX_ABORT_ATTEMPTS; attempt++) {
        client
            .abortMultipartUpload(req -> req.bucket(bucket).key(fullKey).uploadId(uploadId))
            .get(ABORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!hasUploadedParts(fullKey, uploadId)) {
          return;
        }
      }
      failure.addSuppressed(
          new IllegalStateException(
              "Multipart upload %s of '%s' still has parts after %d aborts"
                  .formatted(uploadId, fullKey, MAX_ABORT_ATTEMPTS)));
    } catch (final Exception abortError) {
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

  private boolean hasUploadedParts(final String fullKey, final String uploadId)
      throws InterruptedException, ExecutionException, TimeoutException {
    try {
      return !client
          .listParts(req -> req.bucket(bucket).key(fullKey).uploadId(uploadId))
          .get(ABORT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .parts()
          .isEmpty();
    } catch (final ExecutionException e) {
      if (unwrap(e) instanceof NoSuchUploadException) {
        return false;
      }
      throw e;
    }
  }

  private static void withApiCallTimeout(
      final AwsRequest.Builder request, final Optional<Duration> sdkApiCallTimeout) {
    sdkApiCallTimeout.ifPresent(
        timeout -> request.overrideConfiguration(c -> c.apiCallTimeout(timeout)));
  }

  /** Sends an upload request with the given body and, if present, SDK API call timeout. */
  @FunctionalInterface
  private interface UploadRequest<T> {
    CompletableFuture<T> send(AsyncRequestBody body, Optional<Duration> sdkApiCallTimeout);
  }

  /**
   * Reads a byte range of a file, so a part's body ends where the part ends. Supports {@link
   * #mark(int)} and {@link #reset()} so AWS SDK retries can replay rate-limited uploads from the
   * start of the range even after consuming the full body.
   */
  private static final class FileRangeInputStream extends InputStream {

    private final FileChannel channel;
    private long position;
    private long remaining;
    private long markedPosition;
    private long markedRemaining;

    private FileRangeInputStream(final Path file, final long position, final long length)
        throws IOException {
      channel = FileChannel.open(file, StandardOpenOption.READ);
      this.position = position;
      remaining = length;
      markedPosition = position;
      markedRemaining = length;
    }

    @Override
    public boolean markSupported() {
      return true;
    }

    @Override
    public synchronized void mark(final int readlimit) {
      markedPosition = position;
      markedRemaining = remaining;
    }

    @Override
    public synchronized void reset() {
      position = markedPosition;
      remaining = markedRemaining;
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
      if (len == 0) {
        return 0;
      }
      if (remaining == 0) {
        return -1;
      }
      final int n = channel.read(ByteBuffer.wrap(b, off, (int) Math.min(len, remaining)), position);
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
      channel.close();
    }
  }
}

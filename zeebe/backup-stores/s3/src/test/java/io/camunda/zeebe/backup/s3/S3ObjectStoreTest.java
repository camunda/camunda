/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.DeleteRetry;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupDeletionIncomplete;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationFailed;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationTimedOut;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.ReplicationStatus;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

@ExtendWith(MockitoExtension.class)
final class S3ObjectStoreTest {

  private static final String BUCKET = "test-bucket";
  private static final String BASE_PATH = "tenant-a/";

  @AutoClose
  private final ExecutorService storeExecutor = Executors.newVirtualThreadPerTaskExecutor();

  @Mock private S3AsyncClient client;

  @ParameterizedTest
  @ValueSource(strings = {"SlowDown", "InternalError", "ServiceUnavailable", "RequestTimeout"})
  void shouldRetryOnlyFailedDeletes(final String code) {
    // given
    final var batches = givenDeleteFailures(code, 1);

    // when
    store().delete(List.of("a", "b"));

    // then
    assertThat(batches)
        .containsExactly(List.of(BASE_PATH + "a", BASE_PATH + "b"), List.of(BASE_PATH + "b"));
  }

  @Test
  void shouldReportOnlyRemainingDeletesAfterRetries() {
    // given
    final var batches = givenDeleteFailures("SlowDown", 4);

    // when / then
    assertThatThrownBy(() -> store().delete(List.of("a", "b")))
        .isInstanceOf(BackupDeletionIncomplete.class)
        .hasMessageContaining("tenant-a/b (SlowDown")
        .hasMessageNotContaining("tenant-a/a");
    assertThat(batches).hasSize(4);
  }

  private List<List<String>> givenDeleteFailures(final String code, final int attempts) {
    final var batches = new ArrayList<List<String>>();
    when(client.deleteObjects(ArgumentMatchers.<Consumer<DeleteObjectsRequest.Builder>>any()))
        .thenAnswer(
            invocation -> {
              final var request = DeleteObjectsRequest.builder();
              invocation.<Consumer<DeleteObjectsRequest.Builder>>getArgument(0).accept(request);
              batches.add(request.build().delete().objects().stream().map(id -> id.key()).toList());
              final var response = DeleteObjectsResponse.builder();
              if (batches.size() <= attempts) {
                response.errors(S3Error.builder().code(code).key(BASE_PATH + "b").build());
              }
              return CompletableFuture.completedFuture(response.build());
            });
    return batches;
  }

  @Test
  void shouldDeleteSelectedKeysInBatchesOfAtMostOneThousand() {
    // given
    final var keys = IntStream.range(0, 1001).mapToObj(i -> "p/" + i).toList();
    final var batches = new ArrayList<List<String>>();
    when(client.deleteObjects(ArgumentMatchers.<Consumer<DeleteObjectsRequest.Builder>>any()))
        .thenAnswer(
            invocation -> {
              final var request = DeleteObjectsRequest.builder();
              invocation.<Consumer<DeleteObjectsRequest.Builder>>getArgument(0).accept(request);
              batches.add(request.build().delete().objects().stream().map(id -> id.key()).toList());
              return CompletableFuture.completedFuture(
                  DeleteObjectsResponse.builder()
                      .errors(S3Error.builder().code("NoSuchKey").build())
                      .build());
            });

    // when
    final var selection = new ArrayList<>(keys);
    selection.add(keys.getFirst());
    store().delete(selection);

    // then
    assertThat(batches).extracting(List::size).containsExactly(1000, 1);
    assertThat(batches)
        .flatExtracting(batch -> batch)
        .containsExactlyElementsOf(keys.stream().map(key -> BASE_PATH + key).toList());
  }

  @Test
  void shouldRejectInvalidKeyBeyondFirstBatchBeforeSendingDeletes() {
    // given
    final var keys = new ArrayList<String>();
    IntStream.range(0, 1000).forEach(i -> keys.add("p/" + i));
    keys.add("../invalid");

    // when / then
    assertThatThrownBy(() -> store().delete(keys)).isInstanceOf(IllegalArgumentException.class);
    verify(client, never())
        .deleteObjects(ArgumentMatchers.<Consumer<DeleteObjectsRequest.Builder>>any());
  }

  @Test
  void shouldUseSinglePutAtOrBelowMultipartThreshold(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var file = tempDir.resolve("small.bin");
    Files.write(file, new byte[1024]);
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenReturn(CompletableFuture.completedFuture(PutObjectResponse.builder().build()));
    final var store = store(1024, 512);

    // when
    store.putFile("seg/small.seg", file);

    // then
    verify(client, times(1)).putObject(any(Consumer.class), any(AsyncRequestBody.class));
    verify(client, never()).createMultipartUpload(any(Consumer.class));
  }

  @Test
  void shouldUseMultipartUploadAboveThresholdCompletingPartsInOrder(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var payload = new byte[2500];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31);
    }
    final var file = tempDir.resolve("large.bin");
    Files.write(file, payload);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-1").build()));
    final Map<Integer, Long> uploadedSizes = new ConcurrentHashMap<>();
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final Consumer<UploadPartRequest.Builder> consumer = invocation.getArgument(0);
              final var builder = UploadPartRequest.builder();
              consumer.accept(builder);
              final var req = builder.build();
              uploadedSizes.put(req.partNumber(), req.contentLength());
              return CompletableFuture.completedFuture(
                  UploadPartResponse.builder().eTag("etag-" + req.partNumber()).build());
            });
    final List<Integer> completedPartNumbers = new ArrayList<>();
    when(client.completeMultipartUpload(any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              final Consumer<CompleteMultipartUploadRequest.Builder> consumer =
                  invocation.getArgument(0);
              final var builder = CompleteMultipartUploadRequest.builder();
              consumer.accept(builder);
              final var req = builder.build();
              assertThat(req.key()).isEqualTo(BASE_PATH + "seg/large.seg");
              assertThat(req.uploadId()).isEqualTo("upload-1");
              req.multipartUpload().parts().forEach(p -> completedPartNumbers.add(p.partNumber()));
              return CompletableFuture.completedFuture(
                  CompleteMultipartUploadResponse.builder().build());
            });
    final var store = store(1024, 1000);

    // when
    store.putFile("seg/large.seg", file);

    // then
    verify(client, never()).putObject(any(Consumer.class), any(AsyncRequestBody.class));
    assertThat(uploadedSizes)
        .containsEntry(1, 1000L)
        .containsEntry(2, 1000L)
        .containsEntry(3, 500L);
    assertThat(completedPartNumbers).containsExactly(1, 2, 3);
  }

  @Test
  void shouldAbortMultipartUploadWhenPartFails(@TempDir final Path tempDir) throws IOException {
    // given
    final var file = tempDir.resolve("fail.bin");
    Files.write(file, new byte[2500]);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-fail").build()));
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final Consumer<UploadPartRequest.Builder> consumer = invocation.getArgument(0);
              final var builder = UploadPartRequest.builder();
              consumer.accept(builder);
              final var req = builder.build();
              if (req.partNumber() == 2) {
                return CompletableFuture.failedFuture(new RuntimeException("boom on part 2"));
              }
              return CompletableFuture.completedFuture(
                  UploadPartResponse.builder().eTag("etag-" + req.partNumber()).build());
            });
    when(client.listParts(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.failedFuture(
                NoSuchUploadException.builder().message("gone").build()));
    final var aborted = new ArrayList<String>();
    when(client.abortMultipartUpload(any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              final Consumer<AbortMultipartUploadRequest.Builder> consumer =
                  invocation.getArgument(0);
              final var builder = AbortMultipartUploadRequest.builder();
              consumer.accept(builder);
              aborted.add(builder.build().uploadId());
              return CompletableFuture.completedFuture(
                  AbortMultipartUploadResponse.builder().build());
            });
    final var store = store(1024, 1000);

    // when / then
    assertThatThrownBy(() -> store.putFile("seg/fail.seg", file))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("boom on part 2");
    assertThat(aborted).containsExactly("upload-fail");
    verify(client, never()).completeMultipartUpload(any(Consumer.class));
  }

  @Test
  void shouldBypassReadRateLimiterForPutStagedFileWhileLimitingPutFile(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var file = tempDir.resolve("staged.seg.tmp");
    final byte[] payload = randomBytes(1024);
    Files.write(file, payload);
    final var bytesReadThroughLimiter = new AtomicLong();
    final var limiter = countingLimiter(bytesReadThroughLimiter);
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final AsyncRequestBody body = invocation.getArgument(1);
              return drain(body)
                  .thenApply(ignored -> PutObjectResponse.builder().eTag("etag").build());
            });
    final var store =
        new S3ObjectStore(
            client,
            "bucket",
            "prefix/",
            ReplicationAwaiter.NONE,
            storeExecutor,
            limiter,
            Optional.empty(),
            16 * 1024,
            8 * 1024);

    // when - putStagedFile bypasses limiter; putFile charges limiter
    store.putStagedFile("seg/hot.seg", file);
    final long bytesAfterStaged = bytesReadThroughLimiter.get();
    store.putFile("snap/001.sst", file);

    // then
    assertThat(bytesAfterStaged).isZero();
    assertThat(bytesReadThroughLimiter.get()).isEqualTo(payload.length);
  }

  @Test
  void shouldNotStartLaterPartsAfterPartFails(@TempDir final Path tempDir) throws IOException {
    // given
    final var file = tempDir.resolve("fail-first.bin");
    Files.write(file, new byte[2500]);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-fail-first").build()));
    final var startedParts = new ConcurrentLinkedQueue<Integer>();
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              startedParts.add(uploadPartRequest(invocation.getArgument(0)).partNumber());
              return CompletableFuture.failedFuture(new RuntimeException("boom on part 1"));
            });
    when(client.abortMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(AbortMultipartUploadResponse.builder().build()));
    when(client.listParts(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.failedFuture(
                NoSuchUploadException.builder().message("gone").build()));
    final var store = store(1024, 1000);

    // when
    assertThatThrownBy(() -> store.putFile("seg/fail-first.seg", file))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("boom on part 1");

    // then
    assertThat(startedParts).containsExactly(1);
    final var order = inOrder(client);
    order.verify(client).abortMultipartUpload(any(Consumer.class));
    order.verify(client).listParts(any(Consumer.class));
    verify(client, never()).completeMultipartUpload(any(Consumer.class));
  }

  @Test
  void shouldRepeatAbortUntilNoPartsRemain(@TempDir final Path tempDir) throws IOException {
    // given
    final var file = tempDir.resolve("leftover.bin");
    Files.write(file, new byte[2500]);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-leftover").build()));
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));
    when(client.abortMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(AbortMultipartUploadResponse.builder().build()));
    when(client.listParts(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                ListPartsResponse.builder().parts(Part.builder().partNumber(1).build()).build()))
        .thenReturn(
            CompletableFuture.completedFuture(
                ListPartsResponse.builder().parts(List.of()).build()));
    final var store = store(1024, 1000);

    // when
    assertThatThrownBy(() -> store.putFile("seg/leftover.seg", file)).hasMessage("boom");

    // then
    verify(client, times(2)).abortMultipartUpload(any(Consumer.class));
  }

  @Test
  @Timeout(30)
  void shouldBoundBackupStoreObjectStoreToHalfTheConnectionsUntilStreamsAreClosed()
      throws Exception {
    // given - 4 connections leave 2 permits for transfers
    final var config =
        new S3BackupConfig.Builder().withBucketName(BUCKET).withMaxConcurrentConnections(4).build();
    final var backupStore = new S3BackupStore(config, client);
    when(client.getObject(any(Consumer.class), any(AsyncResponseTransformer.class)))
        .thenAnswer(
            invocation ->
                CompletableFuture.completedFuture(
                    new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(new byte[] {1})))));
    final var store = backupStore.objectStore();

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var first = store.openStream("a").orElseThrow();
      store.openStream("b").orElseThrow();
      final var blockedThread = new AtomicReference<Thread>();

      // when
      final var third =
          executor.submit(
              () -> {
                blockedThread.set(Thread.currentThread());
                return store.openStream("c").orElseThrow();
              });

      // then - the third stream waits for a permit before reaching the client
      Awaitility.await("third openStream waits for a transfer permit")
          .until(
              () ->
                  blockedThread.get() != null
                      && blockedThread.get().getState() == Thread.State.WAITING);
      verify(client, times(2)).getObject(any(Consumer.class), any(AsyncResponseTransformer.class));
      first.close();
      third.get(30, TimeUnit.SECONDS).close();
      verify(client, times(3)).getObject(any(Consumer.class), any(AsyncResponseTransformer.class));
    } finally {
      backupStore.closeAsync().join();
    }
  }

  @Test
  void shouldScopeBackupStoreObjectStoreUnderStreamingAndPlaceInnerLayerInsideLimiter() {
    // given
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName(BUCKET)
            .withMaxConcurrentConnections(7)
            .withBasePath("tenant-a")
            .build();
    final var backupStore = new S3BackupStore(config, client);
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenReturn(CompletableFuture.completedFuture(PutObjectResponse.builder().build()));
    final var wrappedDelegate = new AtomicReference<ObjectStore>();
    final var layered =
        backupStore.objectStore(
            delegate -> {
              wrappedDelegate.set(delegate);
              return delegate;
            });

    try {
      // when
      layered.put("c/t/1/h/0001.seg", new byte[] {1, 2});

      // then - inner layer wraps the raw S3ObjectStore directly, inside the concurrency limiter
      assertThat(wrappedDelegate.get()).isInstanceOf(S3ObjectStore.class);
      assertThat(layered).isInstanceOf(ConcurrencyLimitingObjectStore.class);
      assertThat(backupStore.maxConcurrentObjectStoreRequests()).isEqualTo(3);
      assertThat(backupStore.objectStore()).isInstanceOf(ConcurrencyLimitingObjectStore.class);
      final var request = ArgumentCaptor.forClass(Consumer.class);
      verify(client).putObject(request.capture(), any(AsyncRequestBody.class));
      final var builder = PutObjectRequest.builder();
      request.getValue().accept(builder);
      assertThat(builder.build().key()).isEqualTo("tenant-a/streaming/c/t/1/h/0001.seg");
    } finally {
      backupStore.closeAsync().join();
    }
  }

  @Test
  @Timeout(30)
  void shouldCompleteMultipartUploadWithASingleTransferPermit(@TempDir final Path tempDir)
      throws IOException {
    // given - 2 connections leave a single permit, held by the putFile call for all its parts
    final var file = tempDir.resolve("large.bin");
    try (final var raf = new RandomAccessFile(file.toFile(), "rw")) {
      raf.setLength(S3ObjectUploader.DEFAULT_MULTIPART_THRESHOLD_BYTES + 1);
    }
    final var config =
        new S3BackupConfig.Builder().withBucketName(BUCKET).withMaxConcurrentConnections(2).build();
    final var backupStore = new S3BackupStore(config, client);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-1").build()));
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenReturn(
            CompletableFuture.completedFuture(UploadPartResponse.builder().eTag("e").build()));
    when(client.completeMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(CompleteMultipartUploadResponse.builder().build()));

    try {
      // when
      backupStore.objectStore().putFile("rollups/large.seg", file);

      // then
      verify(client, times(3)).uploadPart(any(Consumer.class), any(AsyncRequestBody.class));
      verify(client).completeMultipartUpload(any(Consumer.class));
    } finally {
      backupStore.closeAsync().join();
    }
  }

  @Test
  void shouldUploadRateLimitedMultipartPartsOneAtATime(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var file = Files.write(tempDir.resolve("limited.bin"), randomBytes(4000));
    final var inFlight = new AtomicInteger();
    final var maxInFlight = new AtomicInteger();
    stubMultipartUpload();
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var request = uploadPartRequest(invocation.getArgument(0));
              maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
              return drain(invocation.getArgument(1))
                  .thenApply(
                      ignored -> {
                        inFlight.decrementAndGet();
                        return UploadPartResponse.builder()
                            .eTag("e" + request.partNumber())
                            .build();
                      });
            });
    final var store =
        new S3ObjectStore(
            client,
            BUCKET,
            BASE_PATH,
            ReplicationAwaiter.NONE,
            storeExecutor,
            BackupReadRateLimiter.of(1L << 40),
            Optional.empty(),
            1024,
            1000);

    // when
    store.putFile("snap/limited.sst", file);

    // then
    verify(client, times(4)).uploadPart(any(Consumer.class), any(AsyncRequestBody.class));
    assertThat(maxInFlight).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void shouldUploadUnthrottledMultipartPartsOneAtATime(
      final boolean staged, @TempDir final Path tempDir) throws IOException {
    // given
    final var file = Files.write(tempDir.resolve("unthrottled.bin"), randomBytes(4000));
    final var inFlight = new AtomicInteger();
    final var maxInFlight = new AtomicInteger();
    stubMultipartUpload();
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var request = uploadPartRequest(invocation.getArgument(0));
              maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
              return CompletableFuture.supplyAsync(
                  () -> {
                    inFlight.decrementAndGet();
                    return UploadPartResponse.builder().eTag("e" + request.partNumber()).build();
                  },
                  CompletableFuture.delayedExecutor(10, TimeUnit.MILLISECONDS));
            });
    final var store =
        staged
            ? new S3ObjectStore(
                client,
                BUCKET,
                BASE_PATH,
                ReplicationAwaiter.NONE,
                storeExecutor,
                BackupReadRateLimiter.of(1L << 40),
                Optional.empty(),
                1024,
                1000)
            : store(1024, 1000);

    // when - putStagedFile bypasses the limiter, putFile on an unlimited store never had one
    if (staged) {
      store.putStagedFile("seg/unthrottled.seg", file);
    } else {
      store.putFile("seg/unthrottled.seg", file);
    }

    // then
    verify(client, times(4)).uploadPart(any(Consumer.class), any(AsyncRequestBody.class));
    assertThat(maxInFlight).hasValue(1);
  }

  @Test
  void shouldReadSingleAndMultipartUploadsThroughTheReadRateLimiter(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var small = Files.write(tempDir.resolve("small.bin"), randomBytes(900));
    final var large = Files.write(tempDir.resolve("large.bin"), randomBytes(2500));
    final var uploaded = new ConcurrentHashMap<String, byte[]>();
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var request = PutObjectRequest.builder();
              invocation.<Consumer<PutObjectRequest.Builder>>getArgument(0).accept(request);
              return drain(invocation.getArgument(1))
                  .thenApply(
                      bytes -> {
                        uploaded.put(request.build().key(), bytes);
                        return PutObjectResponse.builder().build();
                      });
            });
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-limited").build()));
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var request = uploadPartRequest(invocation.getArgument(0));
              return drain(invocation.getArgument(1))
                  .thenApply(
                      bytes -> {
                        uploaded.put("part-" + request.partNumber(), bytes);
                        return UploadPartResponse.builder().eTag("e").build();
                      });
            });
    when(client.completeMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(CompleteMultipartUploadResponse.builder().build()));
    final var bytesRead = new AtomicLong();
    final var store =
        new S3ObjectStore(
            client,
            BUCKET,
            BASE_PATH,
            ReplicationAwaiter.NONE,
            storeExecutor,
            countingLimiter(bytesRead),
            Optional.of(Duration.ofMinutes(1)),
            1024,
            1000);

    // when
    store.putFile("small", small);
    store.putFile("large", large);

    // then
    assertThat(uploaded.get(BASE_PATH + "small")).isEqualTo(Files.readAllBytes(small));
    final var largeContent = Files.readAllBytes(large);
    assertThat(uploaded.get("part-1")).isEqualTo(Arrays.copyOfRange(largeContent, 0, 1000));
    assertThat(uploaded.get("part-2")).isEqualTo(Arrays.copyOfRange(largeContent, 1000, 2000));
    assertThat(uploaded.get("part-3")).isEqualTo(Arrays.copyOfRange(largeContent, 2000, 2500));
    assertThat(bytesRead).hasValue(900 + 2500);
  }

  @Test
  void shouldReportMissingObjectButFailOnMissingBucket() {
    // given
    when(client.getObject(any(Consumer.class), any(AsyncResponseTransformer.class)))
        .thenReturn(
            CompletableFuture.failedFuture(NoSuchKeyException.builder().statusCode(404).build()))
        .thenReturn(
            CompletableFuture.failedFuture(NoSuchBucketException.builder().statusCode(404).build()))
        .thenReturn(
            CompletableFuture.failedFuture(
                S3Exception.builder()
                    .statusCode(404)
                    .awsErrorDetails(AwsErrorDetails.builder().errorCode("NoSuchBucket").build())
                    .build()));
    when(client.headObject(any(Consumer.class)))
        .thenReturn(CompletableFuture.failedFuture(S3Exception.builder().statusCode(404).build()));
    final var store = store();

    // when / then
    assertThat(store.get("missing")).isEmpty();
    assertThatThrownBy(() -> store.get("missing")).isInstanceOf(NoSuchBucketException.class);
    assertThatThrownBy(() -> store.get("missing"))
        .isInstanceOf(S3Exception.class)
        .satisfies(
            e ->
                assertThat(((S3Exception) e).awsErrorDetails().errorCode())
                    .isEqualTo("NoSuchBucket"));
    assertThat(store.head("missing")).isEmpty();
  }

  @Test
  void shouldStopPollingReplicationWhenInterrupted() {
    // given
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName(BUCKET)
            .withWaitForReplication(true)
            .withReplicationPollInterval(Duration.ofMillis(10))
            .withReplicationTimeout(Duration.ofMinutes(15))
            .build();
    final var store = new S3BackupStore(config, client);
    final var head = new CompletableFuture<HeadObjectResponse>();
    when(client.headObject(any(Consumer.class))).thenReturn(head);

    // when
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> store.objectStore().awaitReplication(List.of("a/b.seg")))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
    } finally {
      Thread.interrupted();
    }

    // then
    assertThat(head).isCancelled();
    verify(client, times(1)).headObject(any(Consumer.class));
  }

  @Test
  void shouldFailSelectiveAndPrefixDeletesWhenBatchReportsErrors() {
    // given
    when(client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                ListObjectsV2Response.builder()
                    .contents(
                        S3Object.builder()
                            .key(BASE_PATH + "p/a")
                            .size(1L)
                            .lastModified(Instant.now())
                            .build())
                    .isTruncated(false)
                    .build()));
    when(client.deleteObjects(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                DeleteObjectsResponse.builder()
                    .errors(
                        S3Error.builder()
                            .key(BASE_PATH + "p/a")
                            .code("AccessDenied")
                            .message("denied")
                            .build())
                    .build()));
    final var store = store();

    // when / then
    assertThatThrownBy(() -> store.delete(List.of("p/a", "p/b")))
        .isInstanceOf(BackupDeletionIncomplete.class)
        .hasMessage("Failed to delete 1 objects: tenant-a/p/a (AccessDenied: denied)");
    verify(client).deleteObjects(ArgumentMatchers.<Consumer<DeleteObjectsRequest.Builder>>any());
    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BackupDeletionIncomplete.class)
        .hasMessage(
            "Failed to delete 1 objects under prefix 'p/': tenant-a/p/a (AccessDenied: denied)");
  }

  @Test
  void shouldCancelFuturePreservingInterruptFlagOnInterrupt() {
    // given
    final var pending = new CompletableFuture<HeadObjectResponse>();
    when(client.headObject(any(Consumer.class))).thenReturn(pending);
    final var store = store();

    // when / then
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> store.head("a/b"))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(pending).isCancelled();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldAwaitReplicationWithBasePathPrefix() {
    // given
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName(BUCKET)
            .withBasePath("tenant-a")
            .withWaitForReplication(true)
            .withReplicationPollInterval(Duration.ofMillis(10))
            .withReplicationTimeout(Duration.ofSeconds(5))
            .build();
    final var store = new S3BackupStore(config, client);
    final var polls = new ConcurrentHashMap<String, AtomicInteger>();
    when(client.headObject(any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              final Consumer<HeadObjectRequest.Builder> consumer = invocation.getArgument(0);
              final var builder = HeadObjectRequest.builder();
              consumer.accept(builder);
              final var key = builder.build().key();
              final int count =
                  polls.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
              final var status =
                  count == 1 ? ReplicationStatus.PENDING : ReplicationStatus.COMPLETED;
              return CompletableFuture.completedFuture(
                  HeadObjectResponse.builder().replicationStatus(status).build());
            });

    // when
    store
        .objectStore()
        .awaitReplication(List.of("c/t/1/h/0001.seg", "c/t/1/snapshots/manifests/s1.json"));

    // then
    assertThat(polls.keySet())
        .containsExactlyInAnyOrder(
            "tenant-a/streaming/c/t/1/h/0001.seg",
            "tenant-a/streaming/c/t/1/snapshots/manifests/s1.json");
    assertThat(polls.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(2));
  }

  @Test
  void shouldFailAwaitReplicationOnFailedObject() {
    // given
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName(BUCKET)
            .withWaitForReplication(true)
            .withReplicationPollInterval(Duration.ofMillis(10))
            .withReplicationTimeout(Duration.ofSeconds(5))
            .build();
    final var store = new S3BackupStore(config, client);
    when(client.headObject(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                HeadObjectResponse.builder().replicationStatus(ReplicationStatus.FAILED).build()));

    // when / then
    assertThatThrownBy(() -> store.objectStore().awaitReplication(List.of("a/b.seg")))
        .isInstanceOf(BackupReplicationFailed.class);
  }

  @Test
  void shouldTimeOutAwaitReplicationWhenObjectStaysPending() {
    // given
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName(BUCKET)
            .withWaitForReplication(true)
            .withReplicationPollInterval(Duration.ofMillis(20))
            .withReplicationTimeout(Duration.ofMillis(100))
            .build();
    final var store = new S3BackupStore(config, client);
    when(client.headObject(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                HeadObjectResponse.builder().replicationStatus(ReplicationStatus.PENDING).build()));

    // when / then
    assertThatThrownBy(() -> store.objectStore().awaitReplication(List.of("a/b.seg")))
        .isInstanceOf(BackupReplicationTimedOut.class);
  }

  @Test
  void shouldSkipHeadRequestsWhenWaitForReplicationIsDisabled() {
    // given
    final var config =
        new S3BackupConfig.Builder().withBucketName(BUCKET).withWaitForReplication(false).build();
    final var store = new S3BackupStore(config, client);

    // when
    store.objectStore().awaitReplication(List.of("a/b.seg"));

    // then
    verify(client, never()).headObject(any(Consumer.class));
  }

  @Test
  void shouldReplayRateLimitedSinglePutBodyWhenSdkRetries(@TempDir final Path tempDir)
      throws Exception {
    // given
    final var payload = randomBytes(256 * 1024);
    final var file = Files.write(tempDir.resolve("single.bin"), payload);
    final var secondAttemptBytes = new AtomicReference<byte[]>();
    final var limiter = BackupReadRateLimiter.of(1L << 40);
    final var store =
        new S3ObjectStore(
            client,
            BUCKET,
            BASE_PATH,
            ReplicationAwaiter.NONE,
            storeExecutor,
            limiter,
            Optional.empty(),
            payload.length,
            payload.length);
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final AsyncRequestBody body = invocation.getArgument(1);
              assertThat(drain(body).join()).isEqualTo(payload);
              secondAttemptBytes.set(drain(body).join());
              return CompletableFuture.completedFuture(PutObjectResponse.builder().build());
            });

    // when
    store.putFile("a/single.bin", file);

    // then
    assertThat(secondAttemptBytes.get()).isEqualTo(payload);
  }

  @Test
  void shouldReplayRateLimitedMultipartPartBodyWhenSdkRetries(@TempDir final Path tempDir)
      throws Exception {
    // given
    final int partSize = 128 * 1024;
    final var payload = randomBytes(partSize * 2 + 1024);
    final var file = Files.write(tempDir.resolve("multi.bin"), payload);
    final var retriedParts = new ConcurrentHashMap<Integer, byte[]>();
    final var limiter = BackupReadRateLimiter.of(1L << 40);
    final var store =
        new S3ObjectStore(
            client,
            BUCKET,
            BASE_PATH,
            ReplicationAwaiter.NONE,
            storeExecutor,
            limiter,
            Optional.empty(),
            partSize,
            partSize);
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("u1").build()));
    when(client.uploadPart(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var req = uploadPartRequest(invocation.getArgument(0));
              final AsyncRequestBody body = invocation.getArgument(1);
              final byte[] firstRead = drain(body).join();
              final byte[] secondRead = drain(body).join();
              assertThat(secondRead).isEqualTo(firstRead);
              retriedParts.put(req.partNumber(), secondRead);
              return CompletableFuture.completedFuture(
                  UploadPartResponse.builder().eTag("etag-" + req.partNumber()).build());
            });
    when(client.completeMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(CompleteMultipartUploadResponse.builder().build()));

    // when
    store.putFile("a/multi.bin", file);

    // then
    final var reassembled = new ByteArrayOutputStream();
    for (int part = 1; part <= 3; part++) {
      reassembled.writeBytes(retriedParts.get(part));
    }
    assertThat(reassembled.toByteArray()).isEqualTo(payload);
  }

  private S3ObjectStore store() {
    return store(
        S3ObjectUploader.DEFAULT_MULTIPART_THRESHOLD_BYTES,
        S3ObjectUploader.DEFAULT_MULTIPART_PART_SIZE_BYTES);
  }

  private S3ObjectStore store(final long multipartThreshold, final long partSize) {
    return new S3ObjectStore(
        client,
        BUCKET,
        BASE_PATH,
        ReplicationAwaiter.NONE,
        storeExecutor,
        BackupReadRateLimiter.unlimited(),
        Optional.empty(),
        multipartThreshold,
        partSize,
        new DeleteRetry(ignored -> {}));
  }

  private void stubMultipartUpload() {
    when(client.createMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                CreateMultipartUploadResponse.builder().uploadId("upload-1").build()));
    when(client.completeMultipartUpload(any(Consumer.class)))
        .thenReturn(
            CompletableFuture.completedFuture(CompleteMultipartUploadResponse.builder().build()));
  }

  private static UploadPartRequest uploadPartRequest(
      final Consumer<UploadPartRequest.Builder> consumer) {
    final var builder = UploadPartRequest.builder();
    consumer.accept(builder);
    return builder.build();
  }

  /** A limiter that never waits and counts the bytes read through its streams. */
  private static BackupReadRateLimiter countingLimiter(final AtomicLong bytesRead)
      throws IOException {
    final var realLimiter = BackupReadRateLimiter.of(1L << 40);
    final var limiter = mock(BackupReadRateLimiter.class);
    when(limiter.wrap(any()))
        .then(
            invocation ->
                realLimiter.wrap(
                    new FilterInputStream(invocation.getArgument(0)) {
                      @Override
                      public int read(final byte[] buffer, final int offset, final int length)
                          throws IOException {
                        final int count = super.read(buffer, offset, length);
                        bytesRead.addAndGet(Math.max(0, count));
                        return count;
                      }

                      @Override
                      public int read() throws IOException {
                        final int value = super.read();
                        if (value >= 0) {
                          bytesRead.incrementAndGet();
                        }
                        return value;
                      }
                    }));
    return limiter;
  }

  private static byte[] randomBytes(final int size) {
    final var bytes = new byte[size];
    new Random(size).nextBytes(bytes);
    return bytes;
  }

  private static CompletableFuture<byte[]> drain(final AsyncRequestBody body) {
    final var result = new CompletableFuture<byte[]>();
    final var content = new ByteArrayOutputStream();
    body.subscribe(
        new Subscriber<>() {
          @Override
          public void onSubscribe(final Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
          }

          @Override
          public void onNext(final ByteBuffer buffer) {
            final var bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            content.writeBytes(bytes);
          }

          @Override
          public void onError(final Throwable error) {
            result.completeExceptionally(error);
          }

          @Override
          public void onComplete() {
            result.complete(content.toByteArray());
          }
        });
    return result;
  }
}

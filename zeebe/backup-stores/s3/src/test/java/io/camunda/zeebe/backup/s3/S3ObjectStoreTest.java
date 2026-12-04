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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupDeletionIncomplete;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationFailed;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationTimedOut;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.ReplicationStatus;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

@ExtendWith(MockitoExtension.class)
final class S3ObjectStoreTest {

  private static final String BUCKET = "test-bucket";
  private static final String BASE_PATH = "tenant-a/";

  @Mock private S3AsyncClient client;

  @Test
  void shouldUseSinglePutAtOrBelowMultipartThreshold(@TempDir final Path tempDir)
      throws IOException {
    final var file = tempDir.resolve("small.bin");
    Files.write(file, new byte[1024]);
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenReturn(CompletableFuture.completedFuture(PutObjectResponse.builder().build()));

    final var store =
        new S3ObjectStore(client, BUCKET, BASE_PATH, ReplicationAwaiter.NONE, 1024, 512, 2);

    store.putFile("seg/small.seg", file);

    verify(client, times(1)).putObject(any(Consumer.class), any(AsyncRequestBody.class));
    verify(client, never()).createMultipartUpload(any(Consumer.class));
  }

  @Test
  void shouldUseMultipartUploadAboveThresholdAndCompletePartsInOrder(@TempDir final Path tempDir)
      throws IOException {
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

    final var store =
        new S3ObjectStore(client, BUCKET, BASE_PATH, ReplicationAwaiter.NONE, 1024, 1000, 2);

    store.putFile("seg/large.seg", file);

    verify(client, never()).putObject(any(Consumer.class), any(AsyncRequestBody.class));
    assertThat(uploadedSizes)
        .containsEntry(1, 1000L)
        .containsEntry(2, 1000L)
        .containsEntry(3, 500L);
    assertThat(completedPartNumbers).containsExactly(1, 2, 3);
  }

  @Test
  void shouldAbortMultipartUploadWhenPartFails(@TempDir final Path tempDir) throws IOException {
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

    final var store =
        new S3ObjectStore(client, BUCKET, BASE_PATH, ReplicationAwaiter.NONE, 1024, 1000, 2);

    assertThatThrownBy(() -> store.putFile("seg/fail.seg", file))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("boom on part 2");
    assertThat(aborted).containsExactly("upload-fail");
    verify(client, never()).completeMultipartUpload(any(Consumer.class));
  }

  @Test
  void shouldFailDeletePrefixWhenBatchDeleteReportsErrors() {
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

    final var store = new S3ObjectStore(client, BUCKET, BASE_PATH, ReplicationAwaiter.NONE, 2);

    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BackupDeletionIncomplete.class)
        .hasMessageContaining("AccessDenied");
  }

  @Test
  void shouldCancelFutureAndPreserveInterruptFlagOnInterrupt() {
    final var pending = new CompletableFuture<PutObjectResponse>();
    when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class))).thenReturn(pending);
    final var store = new S3ObjectStore(client, BUCKET, BASE_PATH, ReplicationAwaiter.NONE, 2);

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> store.put("a/b", new byte[] {1}))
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

    store
        .objectStore()
        .awaitReplication(List.of("c/t/1/h/0001.seg", "c/t/1/snapshots/s1/manifest.json"));

    assertThat(polls.keySet())
        .containsExactlyInAnyOrder(
            "tenant-a/c/t/1/h/0001.seg", "tenant-a/c/t/1/snapshots/s1/manifest.json");
    assertThat(polls.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(2));
  }

  @Test
  void shouldFailAwaitReplicationOnFailedOrUntrackedObject() {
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

    assertThatThrownBy(() -> store.objectStore().awaitReplication(List.of("a/b.seg")))
        .isInstanceOf(BackupReplicationFailed.class);
  }

  @Test
  void shouldTimeOutAwaitReplicationWhenObjectStaysPending() {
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

    assertThatThrownBy(() -> store.objectStore().awaitReplication(List.of("a/b.seg")))
        .isInstanceOf(BackupReplicationTimedOut.class);
  }

  @Test
  void shouldSkipHeadRequestsWhenWaitForReplicationIsDisabled() {
    final var config =
        new S3BackupConfig.Builder().withBucketName(BUCKET).withWaitForReplication(false).build();
    final var store = new S3BackupStore(config, client);

    store.objectStore().awaitReplication(List.of("a/b.seg"));

    verify(client, never()).headObject(any(Consumer.class));
  }
}

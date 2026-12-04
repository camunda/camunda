/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.api.gax.paging.Page;
import com.google.cloud.BatchResult.Callback;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.Storage.BlobTargetOption;
import com.google.cloud.storage.StorageBatch;
import com.google.cloud.storage.StorageBatchResult;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.gcs.GcsBackupConfig.Retry;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.BatchOperationException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class GcsObjectStoreTest {

  private static final int BUFFER_SIZE = 64 * 1024;
  private static final Retry DEFAULT_RETRY = new Retry(Optional.empty(), Optional.empty());

  @Mock private Storage client;

  @Test
  @SuppressWarnings("unchecked")
  void shouldFailDeletePrefixBatchWhenNonNotFoundErrorOccurs() {
    // given
    final var blobNotFound = mock(Blob.class);
    final var blobForbidden = mock(Blob.class);
    when(blobNotFound.getBlobId()).thenReturn(BlobId.of("bucket", "base/p/gone"));
    when(blobForbidden.getBlobId()).thenReturn(BlobId.of("bucket", "base/p/denied"));
    final Page<Blob> page = mock(Page.class);
    when(page.iterateAll()).thenReturn(List.of(blobNotFound, blobForbidden));
    when(client.list(eq("bucket"), any(BlobListOption[].class))).thenReturn(page);
    final var batch = mock(StorageBatch.class);
    when(client.batch()).thenReturn(batch);
    final StorageBatchResult<Boolean> notFoundResult = mock(StorageBatchResult.class);
    doAnswer(
            inv -> {
              final Callback<Boolean, StorageException> cb = inv.getArgument(0);
              cb.error(new StorageException(404, "Not Found"));
              return null;
            })
        .when(notFoundResult)
        .notify(any());
    final StorageBatchResult<Boolean> forbiddenResult = mock(StorageBatchResult.class);
    doAnswer(
            inv -> {
              final Callback<Boolean, StorageException> cb = inv.getArgument(0);
              cb.error(new StorageException(403, "Forbidden"));
              return null;
            })
        .when(forbiddenResult)
        .notify(any());
    when(batch.delete(BlobId.of("bucket", "base/p/gone"))).thenReturn(notFoundResult);
    when(batch.delete(BlobId.of("bucket", "base/p/denied"))).thenReturn(forbiddenResult);
    final var store = store(DEFAULT_RETRY);

    // when / then
    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BatchOperationException.class)
        .hasRootCauseMessage("Forbidden");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldSucceedWhenDeletePrefixBatchOnlyEncountersNotFound() {
    // given
    final var blobNotFound = mock(Blob.class);
    when(blobNotFound.getBlobId()).thenReturn(BlobId.of("bucket", "base/p/gone"));
    final Page<Blob> page = mock(Page.class);
    when(page.iterateAll()).thenReturn(List.of(blobNotFound));
    when(client.list(eq("bucket"), any(BlobListOption[].class))).thenReturn(page);
    final var batch = mock(StorageBatch.class);
    when(client.batch()).thenReturn(batch);
    final StorageBatchResult<Boolean> notFoundResult = mock(StorageBatchResult.class);
    doAnswer(
            inv -> {
              final Callback<Boolean, StorageException> cb = inv.getArgument(0);
              cb.error(new StorageException(404, "Not Found"));
              return null;
            })
        .when(notFoundResult)
        .notify(any());
    when(batch.delete(BlobId.of("bucket", "base/p/gone"))).thenReturn(notFoundResult);
    final var store = store(DEFAULT_RETRY);

    // when / then
    store.deletePrefix("p/");
  }

  @Test
  void shouldRetryTransientIoErrorOnIdempotentPut() {
    // given
    final var attempts = new AtomicInteger();
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenAnswer(
            inv -> {
              if (attempts.incrementAndGet() == 1) {
                throw new StorageException(
                    new SocketException("Unexpected end of file from server"));
              }
              return mock(Blob.class);
            });
    final var store = store(DEFAULT_RETRY);

    // when
    store.put("a/b", new byte[] {1, 2, 3});

    // then
    verify(client, times(2))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }

  @Test
  void shouldNotRetryClientErrorOnPut() {
    // given
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenThrow(new StorageException(403, "Forbidden"));
    final var store = store(DEFAULT_RETRY);

    // when / then
    assertThatThrownBy(() -> store.put("a/b", new byte[] {1}))
        .isInstanceOf(StorageException.class)
        .hasMessage("Forbidden");
    verify(client, times(1))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }

  @Test
  void shouldNotRetryWritesBeyondConfiguredMaxAttempts() {
    // given
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenThrow(new StorageException(503, "Unavailable"));
    final var store = store(new Retry(Optional.empty(), Optional.of(2)));

    // when
    assertThatThrownBy(() -> store.put("a/b", new byte[] {1})).hasMessage("Unavailable");

    // then
    verify(client, times(2))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }

  @Test
  void shouldNotRetryWritesOnceConfiguredTotalTimeoutIsExhausted() {
    // given
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenThrow(new StorageException(503, "Unavailable"));
    final var store = store(new Retry(Optional.of(Duration.ofMillis(1)), Optional.of(5)));

    // when
    assertThatThrownBy(() -> store.put("a/b", new byte[] {1})).hasMessage("Unavailable");

    // then
    verify(client, times(1))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }

  @Test
  void shouldThrowInterruptedIOExceptionWhenInterruptedWhileRetryingWrite() {
    // given
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenThrow(new StorageException(503, "Unavailable"));
    final var store = store(DEFAULT_RETRY);

    // when
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> store.put("a/b", new byte[] {1}))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);

      // then
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldUploadSmallFileWithSingleRequestAndLargeFileResumably(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var small = Files.write(tempDir.resolve("small.bin"), new byte[BUFFER_SIZE]);
    final var large = Files.write(tempDir.resolve("large.bin"), new byte[BUFFER_SIZE + 1]);
    final var store = store(DEFAULT_RETRY);

    // when
    store.putFile("small", small);
    store.putFile("large", large);

    // then
    verify(client).create(any(BlobInfo.class), eq(new byte[BUFFER_SIZE]));
    verify(client).createFrom(any(BlobInfo.class), any(InputStream.class), eq(BUFFER_SIZE));
    verify(client, never())
        .createFrom(any(BlobInfo.class), any(Path.class), any(Storage.BlobWriteOption[].class));
  }

  @Test
  void shouldDeleteTemporaryFileWhenDownloadFailsUnexpectedly(@TempDir final Path tempDir)
      throws IOException {
    // given
    doAnswer(
            invocation -> {
              Files.write(invocation.<Path>getArgument(1), new byte[] {1});
              throw new IllegalStateException("boom");
            })
        .when(client)
        .downloadTo(any(BlobId.class), any(Path.class));
    final var store = store(DEFAULT_RETRY);

    // when
    assertThatThrownBy(() -> store.getToFile("a/b", tempDir.resolve("target"))).hasMessage("boom");

    // then
    try (final var files = Files.list(tempDir)) {
      assertThat(files).isEmpty();
    }
  }

  @Test
  void shouldReadLargeRangeOfSmallObjectWithoutAllocatingIt() throws IOException {
    // given
    final var reader = mock(ReadChannel.class);
    when(client.reader(any(BlobId.class))).thenReturn(reader);
    final var reads = new AtomicInteger();
    when(reader.read(any(ByteBuffer.class)))
        .thenAnswer(
            invocation -> {
              if (reads.getAndIncrement() > 0) {
                return -1;
              }
              final ByteBuffer buffer = invocation.getArgument(0);
              buffer.put(new byte[] {1, 2, 3});
              return 3;
            });
    final var store = store(DEFAULT_RETRY);

    // when
    final var range = store.getRange("a/b", 0, Integer.MAX_VALUE);

    // then
    assertThat(range).hasValue(new byte[] {1, 2, 3});
  }

  @Test
  void shouldKeepTheTransferPermitUntilTheStreamIsClosed() throws IOException {
    // given
    final var reader = mock(ReadChannel.class);
    when(client.reader(any(BlobId.class))).thenReturn(reader);
    when(reader.read(any(ByteBuffer.class)))
        .thenAnswer(
            invocation -> {
              invocation.<ByteBuffer>getArgument(0).put((byte) 1);
              return 1;
            });
    final var permits = new Semaphore(1);
    final var store = ConcurrencyLimitingObjectStore.layer(permits).wrap(store(DEFAULT_RETRY));

    // when
    final var stream = store.openStream("a/b").orElseThrow();
    final int permitsWhileOpen = permits.availablePermits();
    stream.close();

    // then
    assertThat(permitsWhileOpen).isZero();
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldRetryWriteWhenTotalTimeoutIsAtMostTwoSeconds() {
    // given: totalTimeout <= 2 s still leaves room for initial 50 ms backoff
    final var attempts = new AtomicInteger();
    when(client.create(any(BlobInfo.class), any(byte[].class)))
        .thenAnswer(
            invocation -> {
              if (attempts.incrementAndGet() == 1) {
                throw new StorageException(503, "transient");
              }
              return null;
            });
    final var store = store(new Retry(Optional.of(Duration.ofSeconds(1)), Optional.of(3)));

    // when
    store.put("a/b", new byte[] {1, 2, 3});

    // then
    assertThat(attempts.get()).isEqualTo(2);
  }

  @Test
  void shouldReopenFileStreamFromStartWhenResumableUploadRetriesMidStream(
      @TempDir final Path tempDir) throws IOException {
    // given: file larger than BUFFER_SIZE uses client.createFrom(BlobInfo, InputStream, int)
    final var payload = new byte[BUFFER_SIZE + 512];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31);
    }
    final var file = Files.write(tempDir.resolve("large.bin"), payload);
    final var attempts = new AtomicInteger();
    final var secondAttemptBytes = new AtomicReference<byte[]>();
    when(client.createFrom(any(BlobInfo.class), any(InputStream.class), anyInt()))
        .thenAnswer(
            invocation -> {
              final InputStream in = invocation.getArgument(1);
              if (attempts.incrementAndGet() == 1) {
                // Consume part of the stream before failing with a retryable error.
                assertThat(in.readNBytes(256)).hasSize(256);
                throw new StorageException(503, "mid-stream reset");
              }
              secondAttemptBytes.set(in.readAllBytes());
              return null;
            });
    final var store = store(DEFAULT_RETRY);

    // when
    store.putFile("a/large.bin", file);

    // then
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(secondAttemptBytes.get()).isEqualTo(payload);
  }

  @Test
  void shouldScopeBackupStoreObjectStoreUnderStreamingAndPlaceInnerLayerInsideLimiter() {
    // given
    final var config =
        new GcsBackupConfig.Builder()
            .withBucketName("bucket")
            .withBasePath("tenant-a")
            .withoutAuthentication()
            .build();
    final var backupStore = new GcsBackupStore(config, client);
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

      // then: inner layer wraps raw GcsObjectStore directly, inside ConcurrencyLimitingObjectStore
      assertThat(wrappedDelegate.get()).isInstanceOf(GcsObjectStore.class);
      assertThat(layered).isInstanceOf(ConcurrencyLimitingObjectStore.class);
      verify(client)
          .create(
              BlobInfo.newBuilder(BlobId.of("bucket", "tenant-a/streaming/c/t/1/h/0001.seg"))
                  .setContentType("application/octet-stream")
                  .build(),
              new byte[] {1, 2});
    } finally {
      backupStore.closeAsync().join();
    }
  }

  private GcsObjectStore store(final Retry retry) {
    return new GcsObjectStore(client, "bucket", "base/", BUFFER_SIZE, retry);
  }
}

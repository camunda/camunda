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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.api.gax.paging.Page;
import com.google.cloud.BatchResult.Callback;
import com.google.cloud.ReadChannel;
import com.google.cloud.WriteChannel;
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
import io.camunda.zeebe.backup.common.DeleteRetry;
import io.camunda.zeebe.backup.gcs.GcsBackupConfig.Retry;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.BatchOperationException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class GcsObjectStoreTest {

  private static final int BUFFER_SIZE = 64 * 1024;
  private static final Retry DEFAULT_RETRY = new Retry(Optional.empty(), Optional.empty());

  @Mock private Storage client;

  @ParameterizedTest
  @ValueSource(ints = {429, 500, 503, 599})
  void shouldRetryOnlyFailedDeletes(final int status) {
    // given
    final var batch = givenDeleteFailure(status, 1);

    // when
    store(DEFAULT_RETRY).delete(List.of("a", "b"));

    // then
    verify(batch).delete(BlobId.of("bucket", "base/a"));
    verify(batch, times(2)).delete(BlobId.of("bucket", "base/b"));
    verify(batch, times(2)).submit();
  }

  @Test
  void shouldReportOnlyRemainingDeletesAfterRetries() {
    // given
    final var batch = givenDeleteFailure(429, 4);

    // when / then
    assertThatThrownBy(() -> store(DEFAULT_RETRY).delete(List.of("a", "b")))
        .isInstanceOf(BatchOperationException.class)
        .hasMessage("Failed to delete 1 objects: b (429: busy)");
    verify(batch, times(4)).submit();
  }

  @SuppressWarnings("unchecked")
  private StorageBatch givenDeleteFailure(final int status, final int attempts) {
    final var batch = mock(StorageBatch.class);
    when(client.batch()).thenReturn(batch);
    final StorageBatchResult<Boolean> success = mock(StorageBatchResult.class);
    when(batch.delete(BlobId.of("bucket", "base/a"))).thenReturn(success);
    final StorageBatchResult<Boolean> result = mock(StorageBatchResult.class);
    final var remaining = new AtomicInteger(attempts);
    doAnswer(
            inv -> {
              final Callback<Boolean, StorageException> callback = inv.getArgument(0);
              if (remaining.getAndDecrement() > 0) {
                callback.error(new StorageException(status, "busy"));
              } else {
                callback.success(true);
              }
              return null;
            })
        .when(result)
        .notify(any());
    when(batch.delete(BlobId.of("bucket", "base/b"))).thenReturn(result);
    return batch;
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldFailSelectiveAndPrefixDeletesWhenNonNotFoundErrorOccurs() {
    // given
    final var blobNotFound = mock(Blob.class);
    final var blobForbidden = mock(Blob.class);
    when(blobNotFound.getName()).thenReturn("base/p/gone");
    when(blobNotFound.getBlobId()).thenReturn(BlobId.of("bucket", "base/p/gone"));
    when(blobForbidden.getName()).thenReturn("base/p/denied");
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
    assertThatThrownBy(() -> store.delete(List.of("p/gone", "p/denied")))
        .isInstanceOf(BatchOperationException.class)
        .hasRootCauseMessage("Forbidden");
    verify(batch).submit();
    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BatchOperationException.class)
        .hasRootCauseMessage("Forbidden")
        .hasMessage("Failed to delete 1 objects under prefix 'p/': p/denied (403: Forbidden)");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldReportCountAndOnlySampleOfFailedKeysWhenDeletePrefixBatchFails() {
    // given
    final var blobs = new ArrayList<Blob>();
    final var batch = mock(StorageBatch.class);
    when(client.batch()).thenReturn(batch);
    for (int i = 0; i < 7; i++) {
      final var blob = mock(Blob.class);
      final var blobId = BlobId.of("bucket", "base/p/" + i);
      when(blob.getName()).thenReturn(blobId.getName());
      when(blob.getBlobId()).thenReturn(blobId);
      blobs.add(blob);
      final StorageBatchResult<Boolean> result = mock(StorageBatchResult.class);
      doAnswer(
              inv -> {
                final Callback<Boolean, StorageException> cb = inv.getArgument(0);
                cb.error(new StorageException(403, "Forbidden"));
                return null;
              })
          .when(result)
          .notify(any());
      when(batch.delete(blobId)).thenReturn(result);
    }
    final Page<Blob> page = mock(Page.class);
    when(page.iterateAll()).thenReturn(blobs);
    when(client.list(eq("bucket"), any(BlobListOption[].class))).thenReturn(page);
    final var store = store(DEFAULT_RETRY);

    // when / then
    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BatchOperationException.class)
        .hasMessageStartingWith(
            "Failed to delete 7 objects under prefix 'p/': p/0 (403: Forbidden)")
        .hasMessageContaining("p/4 (403: Forbidden)")
        .hasMessageNotContaining("p/5");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldNotDeleteFolderMarkersWhenDeletingPrefix() {
    // given
    final var folderMarker = mock(Blob.class);
    final var object = mock(Blob.class);
    when(folderMarker.getName()).thenReturn("base/p/folder/");
    when(object.getName()).thenReturn("base/p/object");
    when(object.getBlobId()).thenReturn(BlobId.of("bucket", "base/p/object"));
    final Page<Blob> page = mock(Page.class);
    when(page.iterateAll()).thenReturn(List.of(folderMarker, object));
    when(client.list(eq("bucket"), any(BlobListOption[].class))).thenReturn(page);
    final var batch = mock(StorageBatch.class);
    when(client.batch()).thenReturn(batch);
    final StorageBatchResult<Boolean> result = mock(StorageBatchResult.class);
    when(batch.delete(BlobId.of("bucket", "base/p/object"))).thenReturn(result);
    final var store = store(DEFAULT_RETRY);

    // when
    store.deletePrefix("p/");

    // then
    verify(batch).delete(BlobId.of("bucket", "base/p/object"));
    verify(batch, times(1)).delete(any(BlobId.class));
    verify(batch).submit();
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldSucceedWhenDeletePrefixBatchOnlyEncountersNotFound() {
    // given
    final var blobNotFound = mock(Blob.class);
    when(blobNotFound.getName()).thenReturn("base/p/gone");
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
  void shouldUploadFileUpToBufferSizeWithSingleRequestAndRetryIt(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var small = Files.write(tempDir.resolve("small.bin"), new byte[BUFFER_SIZE]);
    final var attempts = new AtomicInteger();
    when(client.create(any(BlobInfo.class), eq(new byte[BUFFER_SIZE])))
        .thenAnswer(
            inv -> {
              if (attempts.incrementAndGet() == 1) {
                throw new StorageException(503, "transient");
              }
              return null;
            });
    final var store = store(DEFAULT_RETRY);

    // when
    store.putFile("small", small);

    // then
    assertThat(attempts.get()).isEqualTo(2);
    verify(client, never()).writer(any(BlobInfo.class), any(Storage.BlobWriteOption[].class));
  }

  @Test
  void shouldRejectNonRegularFileWithoutCallingGcs(@TempDir final Path tempDir) {
    // given
    final var store = store(DEFAULT_RETRY);

    // when / then
    assertThatThrownBy(() -> store.putFile("a/b", tempDir))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("not a regular file");
    verifyNoInteractions(client);
  }

  @Test
  void shouldUploadFileLargerThanBufferSizeInChunksThroughResumableSession(
      @TempDir final Path tempDir) throws IOException {
    // given
    final var payload = new byte[3 * BUFFER_SIZE + 512];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31);
    }
    final var file = Files.write(tempDir.resolve("large.bin"), payload);
    final var writer = recordingWriter(new ByteArrayOutputStream());
    when(client.writer(any(BlobInfo.class), any(Storage.BlobWriteOption[].class)))
        .thenReturn(writer.channel());
    final var store = store(DEFAULT_RETRY);

    // when
    store.putFile("a/large.bin", file);

    // then
    assertThat(writer.written().toByteArray()).isEqualTo(payload);
    verify(writer.channel()).setChunkSize(BUFFER_SIZE);
    verify(writer.channel()).close();
    verify(client, never()).create(any(BlobInfo.class), any(byte[].class));
  }

  @Test
  void shouldRetryOpeningResumableSessionOnTransientError(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var payload = new byte[BUFFER_SIZE + 512];
    final var file = Files.write(tempDir.resolve("large.bin"), payload);
    final var writer = recordingWriter(new ByteArrayOutputStream());
    final var attempts = new AtomicInteger();
    when(client.writer(any(BlobInfo.class), any(Storage.BlobWriteOption[].class)))
        .thenAnswer(
            inv -> {
              if (attempts.incrementAndGet() == 1) {
                throw new StorageException(503, "transient");
              }
              return writer.channel();
            });
    final var store = store(DEFAULT_RETRY);

    // when
    store.putFile("a/large.bin", file);

    // then
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(writer.written().toByteArray()).isEqualTo(payload);
  }

  @Test
  void shouldNotRestartUploadFromStartWhenWritingToOpenSessionFails(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var file = Files.write(tempDir.resolve("large.bin"), new byte[BUFFER_SIZE + 512]);
    final var writer = mock(WriteChannel.class);
    when(writer.write(any(ByteBuffer.class)))
        .thenThrow(new StorageException(503, "mid-stream reset"));
    when(client.writer(any(BlobInfo.class), any(Storage.BlobWriteOption[].class)))
        .thenReturn(writer);
    final var store = store(DEFAULT_RETRY);

    // when / then
    assertThatThrownBy(() -> store.putFile("a/large.bin", file))
        .isInstanceOf(StorageException.class)
        .hasMessage("mid-stream reset");
    verify(client, times(1)).writer(any(BlobInfo.class), any(Storage.BlobWriteOption[].class));
    verify(writer, times(1)).write(any(ByteBuffer.class));
    verify(writer, never()).close();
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
  void shouldScopeBackupStoreObjectStoreUnderStreamingAndPlaceInnerLayerInsideLimiter() {
    // given
    final var config =
        new GcsBackupConfig.Builder()
            .withBucketName("bucket")
            .withMaxConcurrentTransfers(7)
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
      assertThat(backupStore.maxConcurrentObjectStoreRequests()).isEqualTo(7);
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

  private static RecordingWriter recordingWriter(final ByteArrayOutputStream written)
      throws IOException {
    final var channel = mock(WriteChannel.class);
    when(channel.write(any(ByteBuffer.class)))
        .thenAnswer(
            inv -> {
              final ByteBuffer buffer = inv.getArgument(0);
              final int count = buffer.remaining();
              final var bytes = new byte[count];
              buffer.get(bytes);
              written.write(bytes);
              return count;
            });
    return new RecordingWriter(channel, written);
  }

  private GcsObjectStore store(final Retry retry) {
    return new GcsObjectStore(
        client, "bucket", "base/", BUFFER_SIZE, retry, new DeleteRetry(ignored -> {}));
  }

  private record RecordingWriter(WriteChannel channel, ByteArrayOutputStream written) {}
}

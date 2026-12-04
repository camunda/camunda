/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.api.gax.paging.Page;
import com.google.cloud.BatchResult.Callback;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.Storage.BlobTargetOption;
import com.google.cloud.storage.StorageBatch;
import com.google.cloud.storage.StorageBatchResult;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.BatchOperationException;
import java.net.SocketException;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class GcsObjectStoreTest {

  @Mock private Storage client;

  @Test
  @SuppressWarnings("unchecked")
  void shouldIgnoreNotFoundAndFailOnRealErrorsInDeletePrefixBatch() {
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

    final var store = new GcsObjectStore(client, "bucket", "base/", 64 * 1024, new Semaphore(4));

    assertThatThrownBy(() -> store.deletePrefix("p/"))
        .isInstanceOf(BatchOperationException.class)
        .hasRootCauseMessage("Forbidden");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldSucceedWhenDeletePrefixBatchOnlyEncountersNotFound() {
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

    final var store = new GcsObjectStore(client, "bucket", "base/", 64 * 1024, new Semaphore(4));
    store.deletePrefix("p/");
  }

  @Test
  void shouldRetryTransientIoErrorOnIdempotentPut() {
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

    final var store = new GcsObjectStore(client, "bucket", "base/", 64 * 1024, new Semaphore(4));
    store.put("a/b", new byte[] {1, 2, 3});

    verify(client, times(2))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }

  @Test
  void shouldNotRetryClientErrorOnPut() {
    when(client.create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class)))
        .thenThrow(new StorageException(403, "Forbidden"));

    final var store = new GcsObjectStore(client, "bucket", "base/", 64 * 1024, new Semaphore(4));
    assertThatThrownBy(() -> store.put("a/b", new byte[] {1}))
        .isInstanceOf(StorageException.class)
        .hasMessage("Forbidden");

    verify(client, times(1))
        .create(any(BlobInfo.class), any(byte[].class), any(BlobTargetOption[].class));
  }
}

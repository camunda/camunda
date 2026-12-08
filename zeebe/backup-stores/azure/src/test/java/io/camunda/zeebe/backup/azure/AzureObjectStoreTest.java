/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.Response;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.batch.BlobBatch;
import com.azure.storage.blob.batch.BlobBatchClient;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class AzureObjectStoreTest {

  private static final long MIB = 1024L * 1024;

  private final BlobContainerClient container = mock(BlobContainerClient.class, RETURNS_DEEP_STUBS);
  private final BlobBatchClient batchClient = mock(BlobBatchClient.class);
  private final BlobBatch batch = mock(BlobBatch.class);
  private final AzureObjectStore store = new AzureObjectStore(container, batchClient, () -> {});

  @ParameterizedTest
  @CsvSource({
    "0, 4",
    "1, 4",
    // 4 MiB blocks suffice up to 50,000 blocks of 4 MiB
    "209715200000, 4",
    // a file of 1 TiB needs blocks larger than 4 MiB to stay within 50,000 blocks
    "1099511627776, 21",
    // block size never exceeds the 4000 MiB maximum
    "9223372036854775807, 4000",
  })
  void shouldChooseBlockSizeWithinAzureBlockLimits(final long fileSize, final long expectedMiB) {
    // when
    final long blockSize = AzureObjectStore.blockSize(fileSize);

    // then
    assertThat(Math.ceilDiv(blockSize, MIB)).isEqualTo(expectedMiB);
    if (blockSize < 4000 * MIB) {
      assertThat(Math.ceilDiv(fileSize, blockSize)).isLessThanOrEqualTo(50_000);
    }
  }

  @Test
  void shouldIgnoreMissingBlobsButFailOnOtherErrorsInDeleteBatch() {
    // given
    givenBlobs(3);
    final var forbidden = failure(403);
    givenBatchResponses(
        List.of(failedResponse(failure(404)), failedResponse(forbidden), okResponse()));

    // when / then
    assertThatThrownBy(() -> store.deletePrefix("p/")).isSameAs(forbidden);
  }

  @Test
  void shouldContinueWithLaterBatchesAfterMissingBlobs() {
    // given
    final int blobCount = FileSetManager.MAX_DELETE_BATCH_SIZE + 1;
    givenBlobs(blobCount);
    final var responses = new ArrayList<Response<Void>>();
    IntStream.range(0, blobCount).forEach(i -> responses.add(failedResponse(failure(404))));
    givenBatchResponses(responses);

    // when
    store.deletePrefix("p/");

    // then
    verify(batchClient, times(2)).submitBatchWithResponse(eq(batch), eq(false), isNull(), isNull());
  }

  @ParameterizedTest
  @ValueSource(strings = {"/abs/", "a/../b/", "a//b/", "a\\b/"})
  void shouldRejectInvalidPrefixInDeletePrefix(final String invalidPrefix) {
    // when / then
    assertThatThrownBy(() -> store.deletePrefix(invalidPrefix))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldNormalizeInterruptedSdkCallAfterPermitAcquired() {
    // given
    final var permits = new Semaphore(1, true);
    final var limitedStore = ConcurrencyLimitingObjectStore.layer(permits).wrap(store);
    when(container.getBlobClient("a/b").downloadContent())
        .thenThrow(new RuntimeException(new InterruptedException("sdk interrupted")));

    // when / then
    try {
      assertThatThrownBy(() -> limitedStore.get("a/b"))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(permits.availablePermits()).isEqualTo(1);
    } finally {
      Thread.interrupted();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "/leading", "a//b", "a/../b", "a\\b", "a\0b"})
  void shouldRejectInvalidKeysAcrossSingleObjectOperations(final String invalidKey) {
    // when / then
    assertThatThrownBy(() -> store.get(invalidKey)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.openStream(invalidKey))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.getRange(invalidKey, 0, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.openRange(invalidKey, 0, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.head(invalidKey)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.delete(invalidKey)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.put(invalidKey, new byte[] {1}))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.putFile(invalidKey, Path.of("unused")))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(container);
  }

  @SuppressWarnings("unchecked")
  private void givenBlobs(final int count) {
    final var items =
        IntStream.range(0, count).mapToObj(i -> new BlobItem().setName("p/" + i)).toList();
    final PagedIterable<BlobItem> pages = mock(PagedIterable.class);
    when(pages.iterator()).thenAnswer(ignored -> items.iterator());
    when(container.listBlobs(any(ListBlobsOptions.class), any())).thenReturn(pages);
    when(container.getBlobClient(anyString()).getBlobUrl()).thenReturn("https://blob/p");
  }

  private void givenBatchResponses(final List<Response<Void>> responses) {
    when(batchClient.getBlobBatch()).thenReturn(batch);
    final var next = responses.iterator();
    when(batch.deleteBlob(anyString())).thenAnswer(ignored -> next.next());
  }

  private static BlobStorageException failure(final int status) {
    final var exception = mock(BlobStorageException.class);
    when(exception.getStatusCode()).thenReturn(status);
    return exception;
  }

  @SuppressWarnings("unchecked")
  private static Response<Void> failedResponse(final BlobStorageException failure) {
    final Response<Void> response = mock(Response.class);
    when(response.getStatusCode()).thenThrow(failure);
    return response;
  }

  @SuppressWarnings("unchecked")
  private static Response<Void> okResponse() {
    final Response<Void> response = mock(Response.class);
    when(response.getStatusCode()).thenReturn(202);
    return response;
  }
}

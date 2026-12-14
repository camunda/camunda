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

import com.azure.core.http.HttpResponse;
import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.Response;
import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.batch.BlobBatch;
import com.azure.storage.blob.batch.BlobBatchClient;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobItemProperties;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.options.BlobDownloadToFileOptions;
import com.azure.storage.blob.options.BlobUploadFromFileOptions;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.DeleteRetry;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class AzureObjectStoreTest {

  private static final long MIB = 1024L * 1024;

  private final BlobContainerClient container = mock(BlobContainerClient.class, RETURNS_DEEP_STUBS);
  private final BlobBatchClient batchClient = mock(BlobBatchClient.class);
  private final BlobBatch batch = mock(BlobBatch.class);
  private final AzureObjectStore store =
      new AzureObjectStore(container, batchClient, "", () -> {}, new DeleteRetry(ignored -> {}));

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

  @ParameterizedTest
  @ValueSource(ints = {429, 500, 502, 503, 504})
  void shouldRetryOnlyFailedDeletes(final int status) {
    // given
    when(container.getBlobClient("a").getBlobUrl()).thenReturn("https://blob/a");
    when(container.getBlobClient("b").getBlobUrl()).thenReturn("https://blob/b");
    givenBatchResponses(List.of(okResponse(), failedResponse(failure(status)), okResponse()));

    // when
    store.delete(List.of("a", "b"));

    // then
    verify(batch).deleteBlob("https://blob/a");
    verify(batch, times(2)).deleteBlob("https://blob/b");
    verify(batchClient, times(2)).submitBatchWithResponse(eq(batch), eq(false), isNull(), isNull());
  }

  @Test
  void shouldReportOnlyRemainingDeletesAfterRetries() {
    // given
    when(container.getBlobClient(anyString()).getBlobUrl()).thenReturn("https://blob/p");
    final var busy = failedResponse(failure(503));
    givenBatchResponses(List.of(okResponse(), busy, busy, busy, busy));

    // when / then
    assertThatThrownBy(() -> store.delete(List.of("p/a", "p/b")))
        .isInstanceOfSatisfying(
            BlobStorageException.class, error -> assertThat(error.getStatusCode()).isEqualTo(503))
        .hasMessageContaining("p/b")
        .hasMessageNotContaining("p/a");
    verify(batchClient, times(4)).submitBatchWithResponse(eq(batch), eq(false), isNull(), isNull());
  }

  @Test
  void shouldFailSelectiveDeleteOnPartialFailure() {
    // given
    when(container.getBlobClient(anyString()).getBlobUrl()).thenReturn("https://blob/p");
    final var forbidden = failure(403);
    givenBatchResponses(List.of(failedResponse(failure(404)), failedResponse(forbidden)));

    // when / then
    assertThatThrownBy(() -> store.delete(List.of("p/a", "p/b"))).isSameAs(forbidden);
    verify(batchClient).submitBatchWithResponse(eq(batch), eq(false), isNull(), isNull());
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
  @ValueSource(strings = {"", "no-slash", "a/b", "/abs/", "a/../b/", "a//b/", "a\\b/"})
  void shouldRejectInvalidPrefixInDeletePrefix(final String invalidPrefix) {
    // when / then
    assertThatThrownBy(() -> store.deletePrefix(invalidPrefix))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldScopeKeysUnderBasePathAndStripBasePathOnList() {
    // given
    final var scoped = new AzureObjectStore(container, batchClient, "streaming/", () -> {});
    final var now = OffsetDateTime.now();
    final var items =
        List.of(
            new BlobItem()
                .setName("streaming/p/a")
                .setProperties(new BlobItemProperties().setContentLength(4L).setLastModified(now)),
            new BlobItem()
                .setName("streaming/p/b")
                .setProperties(new BlobItemProperties().setContentLength(8L).setLastModified(now)));
    @SuppressWarnings("unchecked")
    final PagedIterable<BlobItem> pages = mock(PagedIterable.class);
    when(pages.iterator()).thenAnswer(ignored -> items.iterator());
    when(container.listBlobs(any(ListBlobsOptions.class), isNull())).thenReturn(pages);

    // when
    scoped.put("p/a", new byte[] {1, 2});
    final var listed = scoped.list("p/", "p/a", 10);

    // then
    verify(container).getBlobClient("streaming/p/a");
    final var optionsCaptor = ArgumentCaptor.forClass(ListBlobsOptions.class);
    verify(container).listBlobs(optionsCaptor.capture(), isNull());
    assertThat(optionsCaptor.getValue().getPrefix()).isEqualTo("streaming/p/");
    assertThat(optionsCaptor.getValue().getStartFrom()).isEqualTo("streaming/p/a");
    assertThat(listed).extracting(StoredObject::key).containsExactly("p/b");
  }

  @Test
  void shouldScopeBackupStoreObjectStoreUnderStreamingAndPlaceInnerLayerInsideLimiter() {
    // given
    final var serviceClient = mock(BlobServiceClient.class, RETURNS_DEEP_STUBS);
    when(serviceClient.getBlobContainerClient("container")).thenReturn(container);
    when(container.exists()).thenReturn(true);
    when(container.getBlobContainerUrl())
        .thenReturn("https://example.blob.core.windows.net/container");
    final var config =
        new AzureBackupConfig.Builder()
            .withEndpoint("https://example.blob.core.windows.net")
            .withContainerName("container")
            .withCreateContainer(false)
            .build();
    final var backupStore = new AzureBackupStore(config, serviceClient);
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

      // then: inner layer wraps raw AzureObjectStore directly, inside
      // ConcurrencyLimitingObjectStore
      assertThat(wrappedDelegate.get()).isInstanceOf(AzureObjectStore.class);
      assertThat(layered).isInstanceOf(ConcurrencyLimitingObjectStore.class);
      assertThat(backupStore.maxConcurrentObjectStoreRequests())
          .isEqualTo(AzureBackupStore.MAX_CONCURRENT_FILE_OPERATIONS);
      verify(container).getBlobClient("streaming/c/t/1/h/0001.seg");
    } finally {
      backupStore.closeAsync().join();
    }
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
    assertThatThrownBy(() -> store.getToFile(invalidKey, Path.of("unused")))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(container);
  }

  @Test
  void shouldReturnFalseAndLeaveNoTempFileWhenGetToFileFindsNoBlob(@TempDir final Path dir)
      throws Exception {
    // given
    final var target = dir.resolve("target");
    givenDownloadWritesTempFileThenFails(failure(404));

    // when
    final var found = store.getToFile("a/b", target);

    // then
    assertThat(found).isFalse();
    assertThat(target).doesNotExist();
    try (final var remaining = Files.list(dir)) {
      assertThat(remaining).isEmpty();
    }
  }

  @Test
  void shouldPropagateAndLeaveNoTempFileWhenGetToFileFailsWithOtherError(@TempDir final Path dir)
      throws Exception {
    // given
    final var target = dir.resolve("target");
    final var forbidden = failure(403);
    givenDownloadWritesTempFileThenFails(forbidden);

    // when / then
    assertThatThrownBy(() -> store.getToFile("a/b", target)).isSameAs(forbidden);
    assertThat(target).doesNotExist();
    try (final var remaining = Files.list(dir)) {
      assertThat(remaining).isEmpty();
    }
  }

  @Test
  void shouldEnsureContainerAndUploadBytesOnPut() {
    // given
    final var ensureContainer = mock(Runnable.class);
    final var storeWithHook = new AzureObjectStore(container, batchClient, ensureContainer);
    final var payload = "hello-azure".getBytes();

    // when
    storeWithHook.put("a/b", payload);

    // then
    verify(ensureContainer).run();
    final var dataCaptor = ArgumentCaptor.forClass(BinaryData.class);
    verify(container.getBlobClient("a/b")).upload(dataCaptor.capture(), eq(true));
    assertThat(dataCaptor.getValue().toBytes()).isEqualTo(payload);
  }

  @Test
  void shouldDownloadToNestedTargetAndReturnTrueOnGetToFile(@TempDir final Path dir)
      throws Exception {
    // given
    final var target = dir.resolve("nested/dir/target");
    when(container.getBlobClient("a/b").downloadToFileWithResponse(any(), isNull(), isNull()))
        .thenAnswer(
            invocation -> {
              Files.writeString(
                  Path.of(invocation.<BlobDownloadToFileOptions>getArgument(0).getFilePath()),
                  "hello");
              return null;
            });

    // when
    final boolean found = store.getToFile("a/b", target);

    // then
    assertThat(found).isTrue();
    assertThat(target).hasContent("hello");
    try (final var remaining = Files.list(target.getParent())) {
      assertThat(remaining).containsExactly(target);
    }
  }

  @Test
  void shouldDownloadWithSingleRequestConcurrencyOnGetToFile(@TempDir final Path dir) {
    // given
    final var target = dir.resolve("target");
    when(container.getBlobClient("a/b").downloadToFileWithResponse(any(), isNull(), isNull()))
        .thenAnswer(
            invocation -> {
              Files.createFile(
                  Path.of(invocation.<BlobDownloadToFileOptions>getArgument(0).getFilePath()));
              return null;
            });

    // when
    store.getToFile("a/b", target);

    // then
    final var optionsCaptor = ArgumentCaptor.forClass(BlobDownloadToFileOptions.class);
    verify(container.getBlobClient("a/b"))
        .downloadToFileWithResponse(optionsCaptor.capture(), isNull(), isNull());
    final var options = optionsCaptor.getValue();
    assertThat(options.getParallelTransferOptions().getMaxConcurrency()).isEqualTo(1);
    assertThat(options.getOpenOptions())
        .containsExactlyInAnyOrder(
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE);
  }

  @Test
  void shouldEnsureContainerAndUploadWithSingleRequestConcurrencyOnPutFile(@TempDir final Path dir)
      throws Exception {
    // given
    final var ensureContainer = mock(Runnable.class);
    final var storeWithHook = new AzureObjectStore(container, batchClient, ensureContainer);
    final var file = Files.writeString(dir.resolve("source"), "hello");

    // when
    storeWithHook.putFile("a/b", file);

    // then
    verify(ensureContainer).run();
    final var optionsCaptor = ArgumentCaptor.forClass(BlobUploadFromFileOptions.class);
    verify(container.getBlobClient("a/b"))
        .uploadFromFileWithResponse(optionsCaptor.capture(), isNull(), isNull());
    assertThat(optionsCaptor.getValue().getParallelTransferOptions().getMaxConcurrency())
        .isEqualTo(1);
  }

  @Test
  void shouldExcludeKeysUpToAndIncludingStartAfterOnList() {
    // given
    givenListedBlobs("p/a", "p/b", "p/c", "p/d");

    // when
    final var listed = store.list("p/", "p/b", 10);

    // then
    assertThat(listed).extracting(StoredObject::key).containsExactly("p/c", "p/d");
  }

  @Test
  void shouldExcludeKeysBeforeStartAfterWhenStartAfterIsNotAnExistingKey() {
    // given
    givenListedBlobs("p/a", "p/b", "p/d");

    // when
    final var listed = store.list("p/", "p/c", 10);

    // then
    assertThat(listed).extracting(StoredObject::key).containsExactly("p/d");
  }

  @Test
  void shouldStopListingAtLimit() {
    // given
    givenListedBlobs("p/a", "p/b", "p/c", "p/d");

    // when
    final var listed = store.list("p/", "p/a", 2);

    // then
    assertThat(listed).extracting(StoredObject::key).containsExactly("p/b", "p/c");
    final var optionsCaptor = ArgumentCaptor.forClass(ListBlobsOptions.class);
    verify(container).listBlobs(optionsCaptor.capture(), isNull());
    // Request limit + 1 so an inclusive startAfter match can be dropped without a second page
    assertThat(optionsCaptor.getValue().getMaxResultsPerPage()).isEqualTo(3);
  }

  @Test
  void shouldRejectInvalidPrefixInList() {
    // when / then
    assertThatThrownBy(() -> store.list("/abs/", null, 10))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(container);
  }

  @Test
  void shouldRejectInvalidStartAfterInList() {
    // when / then
    assertThatThrownBy(() -> store.list("p/", "", 10)).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(container);
  }

  @Test
  void shouldRejectInvalidLimitInList() {
    // when / then
    assertThatThrownBy(() -> store.list("p/", null, 0))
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

  private void givenDownloadWritesTempFileThenFails(final BlobStorageException failure) {
    when(container.getBlobClient("a/b").downloadToFileWithResponse(any(), isNull(), isNull()))
        .thenAnswer(
            invocation -> {
              Files.writeString(
                  Path.of(invocation.<BlobDownloadToFileOptions>getArgument(0).getFilePath()),
                  "partial");
              throw failure;
            });
  }

  @SuppressWarnings("unchecked")
  private void givenListedBlobs(final String... names) {
    final var now = OffsetDateTime.now();
    final var items =
        Arrays.stream(names)
            .map(
                name ->
                    new BlobItem()
                        .setName(name)
                        .setProperties(
                            new BlobItemProperties().setContentLength(1L).setLastModified(now)))
            .toList();
    final PagedIterable<BlobItem> pages = mock(PagedIterable.class);
    when(pages.iterator()).thenAnswer(ignored -> items.iterator());
    when(container.listBlobs(any(ListBlobsOptions.class), isNull())).thenReturn(pages);
  }

  private void givenBatchResponses(final List<Response<Void>> responses) {
    when(batchClient.getBlobBatch()).thenReturn(batch);
    final var next = responses.iterator();
    when(batch.deleteBlob(anyString())).thenAnswer(ignored -> next.next());
  }

  private static BlobStorageException failure(final int status) {
    final var response = mock(HttpResponse.class);
    when(response.getStatusCode()).thenReturn(status);
    return new BlobStorageException("Delete failed", response, null);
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

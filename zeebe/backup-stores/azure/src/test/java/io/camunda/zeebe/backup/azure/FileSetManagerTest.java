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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.batch.BlobBatch;
import com.azure.storage.blob.batch.BlobBatchClient;
import com.azure.storage.blob.batch.BlobBatchStorageException;
import com.azure.storage.blob.options.BlobDownloadToFileOptions;
import com.azure.storage.blob.specialized.BlockBlobClient;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.FileSet;
import io.camunda.zeebe.backup.common.FileSet.NamedFile;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class FileSetManagerTest {

  @Mock private BlobContainerClient containerClient;
  @Mock private BlobBatchClient blobBatchClient;

  private FileSetManager manager;

  @BeforeEach
  void setUp() {
    manager = new FileSetManager(containerClient, blobBatchClient, false, Runnable::run, 1);
  }

  @Test
  void shouldSplitDeleteAcrossMultipleBatches() {
    // given - 257 URLs exceeds MAX_DELETE_BATCH_SIZE (256)
    final var blobBatch = mock(BlobBatch.class);
    when(blobBatchClient.getBlobBatch()).thenReturn(blobBatch);
    final var urls =
        IntStream.range(0, 257)
            .mapToObj(i -> "https://test.blob.core.windows.net/container/file" + i)
            .toList();

    // when
    manager.deleteBlobs(urls);

    // then - submitBatch called twice: first 256, then 1
    verify(blobBatchClient, times(2)).submitBatch(any());
  }

  @SuppressWarnings("unchecked")
  @Test
  void shouldThrowWhenBlobDeletionResponseIndicatesFailure() {
    // given
    final var blobBatch = mock(BlobBatch.class);
    when(blobBatchClient.getBlobBatch()).thenReturn(blobBatch);
    doThrow(mock(BlobBatchStorageException.class)).when(blobBatchClient).submitBatch(any());
    final var url = "https://test.blob.core.windows.net/container/file1";

    // when/then
    assertThatThrownBy(() -> manager.deleteBlobs(List.of(url)))
        .isInstanceOf(BlobBatchStorageException.class);
  }

  @Test
  void shouldCapRestoreDownloadConcurrencyAndOverwriteExistingFiles(@TempDir final Path target) {
    // given
    final var blobClient = mock(BlobClient.class);
    final var blockBlobClient = mock(BlockBlobClient.class);
    when(containerClient.getBlobClient(any())).thenReturn(blobClient);
    when(blobClient.getBlockBlobClient()).thenReturn(blockBlobClient);
    final var fileSet = new FileSet(List.of(new NamedFile("segment-1")));

    // when
    manager.restore(new BackupIdentifierImpl(1, 2, 3), "segments", fileSet, target);

    // then
    final var optionsCaptor = ArgumentCaptor.forClass(BlobDownloadToFileOptions.class);
    verify(blockBlobClient).downloadToFileWithResponse(optionsCaptor.capture(), isNull(), isNull());
    final var options = optionsCaptor.getValue();
    assertThat(options.getFilePath()).isEqualTo(target.resolve("segment-1").toString());
    assertThat(options.getParallelTransferOptions().getMaxConcurrency()).isEqualTo(2);
    assertThat(options.getOpenOptions())
        .containsExactlyInAnyOrder(
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE);
  }
}

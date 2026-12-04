/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.azure;

import com.azure.core.http.rest.PagedIterable;
import com.azure.core.http.rest.Response;
import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.batch.BlobBatchClient;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobRange;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.azure.storage.blob.options.BlobInputStreamOptions;
import com.azure.storage.blob.options.BlobUploadFromFileOptions;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed directly by an Azure Blob Storage container. The container root is the
 * base path (Azure backup store maps {@code basePath} to {@code containerName}). Concurrency is
 * bounded via a {@link Semaphore} shared with {@link FileSetManager} so virtual-thread fan-out
 * cannot exhaust connections.
 *
 * <p>{@link ListBlobsOptions#setStartFrom(String)} is inclusive, so any boundary blob equal to
 * {@code startAfter} is dropped client-side to satisfy the exclusive {@link ObjectStore#list}
 * contract.
 */
@NullMarked
final class AzureObjectStore implements ObjectStore {

  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final int MAX_RESULTS_PER_PAGE = 5000;
  private static final int MAX_DELETE_BATCH_SIZE = FileSetManager.MAX_DELETE_BATCH_SIZE;
  private static final long MIB = 1024L * 1024;
  private static final ParallelTransferOptions CHUNKED_FILE_OPTS =
      new ParallelTransferOptions()
          .setBlockSizeLong(4 * MIB)
          .setMaxSingleUploadSizeLong(8 * MIB)
          .setMaxConcurrency(2);
  private static final String DOWNLOAD_TEMP_SUFFIX = ".download-tmp";

  private final BlobContainerClient container;
  private final BlobBatchClient batchClient;
  private final Semaphore concurrencyLimit;
  private final Runnable ensureContainer;

  AzureObjectStore(
      final BlobContainerClient container,
      final BlobBatchClient batchClient,
      final Semaphore concurrencyLimit,
      final Runnable ensureContainer) {
    this.container = Objects.requireNonNull(container, "container");
    this.batchClient = Objects.requireNonNull(batchClient, "batchClient");
    this.concurrencyLimit = Objects.requireNonNull(concurrencyLimit, "concurrencyLimit");
    this.ensureContainer = Objects.requireNonNull(ensureContainer, "ensureContainer");
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    withPermit(
        () -> {
          ensureContainer.run();
          container.getBlobClient(key).upload(BinaryData.fromBytes(content), true);
        });
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    withPermit(() -> doPutFile(key, file));
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(
        () -> {
          try {
            return Optional.of(container.getBlobClient(key).downloadContent().toBytes());
          } catch (final BlobStorageException e) {
            return notFound(e);
          }
        });
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
    return withPermit(() -> doGetToFile(key, target));
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(
        () -> {
          try {
            return Optional.<InputStream>of(container.getBlobClient(key).openInputStream());
          } catch (final BlobStorageException e) {
            if (e.getStatusCode() == HTTP_RANGE_NOT_SATISFIABLE) {
              return Optional.of(InputStream.nullInputStream());
            }
            return notFound(e);
          }
        });
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    return withPermit(
        () -> {
          try (final var out = new ByteArrayOutputStream()) {
            container
                .getBlobClient(key)
                .downloadStreamWithResponse(
                    out, new BlobRange(offset, (long) length), null, null, false, null, null);
            return Optional.of(out.toByteArray());
          } catch (final BlobStorageException e) {
            // Azure answers 416 (InvalidRange) when offset is at or past the end of the blob.
            if (e.getStatusCode() == HTTP_RANGE_NOT_SATISFIABLE) {
              return Optional.of(new byte[0]);
            }
            return notFound(e);
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    ObjectStore.validateKey(key);
    ObjectStore.validateRange(offset, length);
    return withPermit(
        () -> {
          try {
            final var options =
                new BlobInputStreamOptions().setRange(new BlobRange(offset, length));
            return Optional.<InputStream>of(container.getBlobClient(key).openInputStream(options));
          } catch (final BlobStorageException e) {
            if (e.getStatusCode() == HTTP_RANGE_NOT_SATISFIABLE) {
              return Optional.of(InputStream.nullInputStream());
            }
            return notFound(e);
          }
        });
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    ObjectStore.validateKey(key);
    return withPermit(
        () -> {
          try {
            final var props = container.getBlobClient(key).getProperties();
            return Optional.of(
                new StoredObject(key, props.getBlobSize(), props.getLastModified().toInstant()));
          } catch (final BlobStorageException e) {
            return notFound(e);
          }
        });
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    ObjectStore.validatePrefix(prefix);
    ObjectStore.validateStartAfter(startAfter);
    ObjectStore.validateLimit(limit);
    return withPermit(() -> doList(prefix, startAfter, limit));
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    withPermit(
        () -> {
          try {
            container.getBlobClient(key).deleteIfExists();
          } catch (final BlobStorageException e) {
            // A missing container means the blob does not exist.
            notFound(e);
          }
        });
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validatePrefix(prefix);
    withPermit(() -> doDeletePrefix(prefix));
  }

  private <T> T withPermit(final Supplier<T> action) {
    try {
      concurrencyLimit.acquire();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var io =
          new InterruptedIOException("Interrupted while waiting for Azure transfer slot");
      io.initCause(e);
      throw new UncheckedIOException(io);
    }
    try {
      return action.get();
    } finally {
      concurrencyLimit.release();
    }
  }

  private void withPermit(final Runnable action) {
    withPermit(
        () -> {
          action.run();
          return null;
        });
  }

  private void doPutFile(final String key, final Path file) {
    try {
      if (!Files.exists(file)) {
        throw new NoSuchFileException(file.toString());
      }
      if (!Files.isRegularFile(file)) {
        throw new IOException("Source path is not a regular file: " + file);
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    ensureContainer.run();
    final var options =
        new BlobUploadFromFileOptions(file.toString())
            .setParallelTransferOptions(CHUNKED_FILE_OPTS)
            .setHeaders(new BlobHttpHeaders().setContentType("application/octet-stream"));
    container.getBlobClient(key).uploadFromFileWithResponse(options, null, null);
  }

  private boolean doGetToFile(final String key, final Path target) {
    final var normalizedTarget = target.toAbsolutePath().normalize();
    Path temp = null;
    try {
      final var parent = normalizedTarget.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      temp =
          normalizedTarget.resolveSibling(
              normalizedTarget.getFileName() + "." + UUID.randomUUID() + DOWNLOAD_TEMP_SUFFIX);
      container.getBlobClient(key).downloadToFile(temp.toString(), true);
      moveAtomically(temp, normalizedTarget);
      return true;
    } catch (final BlobStorageException e) {
      deleteQuietly(temp);
      if (e.getStatusCode() == HTTP_NOT_FOUND) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      deleteQuietly(temp);
      throw new UncheckedIOException(e);
    }
  }

  private List<StoredObject> doList(
      final String prefix, final @Nullable String startAfter, final int limit) {
    final int pageSize = Math.min(limit, MAX_RESULTS_PER_PAGE - 1) + 1;
    final var options = new ListBlobsOptions().setPrefix(prefix).setMaxResultsPerPage(pageSize);
    if (startAfter != null) {
      options.setStartFrom(startAfter);
    }
    final var result = new ArrayList<StoredObject>();
    try {
      final PagedIterable<BlobItem> items = container.listBlobs(options, null);
      for (final var item : items) {
        final var name = item.getName();
        if (name.endsWith("/")) {
          continue;
        }
        if (startAfter != null && name.compareTo(startAfter) <= 0) {
          continue;
        }
        final var props = item.getProperties();
        result.add(
            new StoredObject(name, props.getContentLength(), props.getLastModified().toInstant()));
        if (result.size() == limit) {
          break;
        }
      }
    } catch (final BlobStorageException e) {
      notFound(e);
    }
    return result;
  }

  private void doDeletePrefix(final String prefix) {
    final var batchUrls = new ArrayList<String>(MAX_DELETE_BATCH_SIZE);
    try {
      for (final var item : container.listBlobs(new ListBlobsOptions().setPrefix(prefix), null)) {
        batchUrls.add(container.getBlobClient(item.getName()).getBlobUrl());
        if (batchUrls.size() == MAX_DELETE_BATCH_SIZE) {
          submitDeleteBatch(batchUrls);
          batchUrls.clear();
        }
      }
      if (!batchUrls.isEmpty()) {
        submitDeleteBatch(batchUrls);
      }
    } catch (final BlobStorageException e) {
      notFound(e);
    }
  }

  private void submitDeleteBatch(final List<String> blobUrls) {
    final var batch = batchClient.getBlobBatch();
    final var responses = new ArrayList<Response<Void>>(blobUrls.size());
    for (final var url : blobUrls) {
      responses.add(batch.deleteBlob(url));
    }
    batchClient.submitBatchWithResponse(batch, false, null, null);
    for (final var response : responses) {
      final int status = response.getStatusCode();
      if (status >= 400 && status != HTTP_NOT_FOUND) {
        // Throws the sub-response's BlobStorageException with Azure's error code and message.
        response.getValue();
      }
    }
  }

  private static <T> Optional<T> notFound(final BlobStorageException e) {
    if (e.getStatusCode() == HTTP_NOT_FOUND) {
      return Optional.empty();
    }
    throw e;
  }

  private static void moveAtomically(final Path temp, final Path target) throws IOException {
    try {
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (final AtomicMoveNotSupportedException ignored) {
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteQuietly(final @Nullable Path temp) {
    if (temp != null) {
      try {
        Files.deleteIfExists(temp);
      } catch (final IOException ignored) {
        // best-effort temp cleanup
      }
    }
  }
}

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
import io.camunda.zeebe.backup.common.BackupStoreFiles;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * {@link ObjectStore} backed by an Azure Blob Storage container, optionally scoped under a {@code
 * basePath} prefix (such as {@code streaming/} when created by {@link AzureBackupStore}, isolating
 * streaming-backup objects from {@code contents/}, {@code manifests/}, and {@code metadata/}). It
 * does not bound its own concurrency; {@link AzureBackupStore} wraps it in a {@link
 * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore} sharing the transfer semaphore of
 * {@link FileSetManager} so virtual-thread fan-out cannot exhaust connections.
 *
 * <p>{@link ListBlobsOptions#setStartFrom(String)} is inclusive, so blobs up to and including
 * {@code startAfter} are dropped client-side (in UTF-8 byte order) to satisfy the exclusive {@link
 * ObjectStore#list} contract, also against servers that ignore {@code startFrom}, such as Azurite.
 */
@NullMarked
final class AzureObjectStore implements ObjectStore {

  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
  private static final int MAX_RESULTS_PER_PAGE = 5000;
  private static final int MAX_DELETE_BATCH_SIZE = FileSetManager.MAX_DELETE_BATCH_SIZE;
  private static final long MIB = 1024L * 1024;
  private static final long MIN_BLOCK_SIZE = 4 * MIB;
  // limits of a block blob, see
  // https://learn.microsoft.com/en-us/rest/api/storageservices/understanding-block-blobs--append-blobs--and-page-blobs
  private static final long MAX_BLOCK_SIZE = 4000 * MIB;
  private static final int MAX_BLOCKS = 50_000;
  private static final long MAX_SINGLE_UPLOAD_SIZE = 8 * MIB;
  private static final int MAX_UPLOAD_CONCURRENCY = 2;
  private static final int MAX_CAUSE_DEPTH = 20;

  private final BlobContainerClient container;
  private final BlobBatchClient batchClient;
  private final String basePath;
  private final Runnable ensureContainer;

  AzureObjectStore(
      final BlobContainerClient container,
      final BlobBatchClient batchClient,
      final Runnable ensureContainer) {
    this(container, batchClient, "", ensureContainer);
  }

  AzureObjectStore(
      final BlobContainerClient container,
      final BlobBatchClient batchClient,
      final String basePath,
      final Runnable ensureContainer) {
    this.container = Objects.requireNonNull(container, "container");
    this.batchClient = Objects.requireNonNull(batchClient, "batchClient");
    Objects.requireNonNull(basePath, "basePath");
    if (!basePath.isEmpty() && !basePath.endsWith("/")) {
      throw new IllegalArgumentException(
          "basePath must be empty or end with '/', got '%s'".formatted(basePath));
    }
    this.basePath = basePath;
    this.ensureContainer = Objects.requireNonNull(ensureContainer, "ensureContainer");
  }

  private String blobName(final String key) {
    return basePath + key;
  }

  @Override
  public void put(final String key, final byte[] content) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(content, "content");
    executeSdk(
        () -> {
          ensureContainer.run();
          container.getBlobClient(blobName(key)).upload(BinaryData.fromBytes(content), true);
        });
  }

  @Override
  public void putFile(final String key, final Path file) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(file, "file");
    final long fileSize;
    try {
      final var attributes = Files.readAttributes(file, BasicFileAttributes.class);
      if (!attributes.isRegularFile()) {
        throw new IOException("Source path is not a regular file: " + file);
      }
      fileSize = attributes.size();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    executeSdk(
        () -> {
          ensureContainer.run();
          final var options =
              new BlobUploadFromFileOptions(file.toString())
                  .setParallelTransferOptions(
                      new ParallelTransferOptions()
                          .setBlockSizeLong(blockSize(fileSize))
                          .setMaxSingleUploadSizeLong(MAX_SINGLE_UPLOAD_SIZE)
                          .setMaxConcurrency(MAX_UPLOAD_CONCURRENCY))
                  .setHeaders(new BlobHttpHeaders().setContentType("application/octet-stream"));
          container.getBlobClient(blobName(key)).uploadFromFileWithResponse(options, null, null);
        });
  }

  @Override
  public Optional<byte[]> get(final String key) {
    ObjectStore.validateKey(key);
    return executeSdk(
        () -> {
          try {
            return Optional.of(container.getBlobClient(blobName(key)).downloadContent().toBytes());
          } catch (final BlobStorageException e) {
            return notFound(e);
          }
        });
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    ObjectStore.validateKey(key);
    Objects.requireNonNull(target, "target");
    return executeSdk(
        () -> {
          final var normalizedTarget = target.toAbsolutePath().normalize();
          final var temp = ObjectStore.temporarySibling(normalizedTarget);
          boolean moved = false;
          try {
            final var parent = normalizedTarget.getParent();
            if (parent != null) {
              Files.createDirectories(parent);
            }
            container.getBlobClient(blobName(key)).downloadToFile(temp.toString(), true);
            BackupStoreFiles.moveAtomically(temp, normalizedTarget);
            moved = true;
            return true;
          } catch (final BlobStorageException e) {
            if (e.getStatusCode() == HTTP_NOT_FOUND) {
              return false;
            }
            throw e;
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          } finally {
            if (!moved) {
              BackupStoreFiles.deleteQuietly(temp);
            }
          }
        });
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    ObjectStore.validateKey(key);
    return executeSdk(
        () -> {
          try {
            return Optional.of(container.getBlobClient(blobName(key)).openInputStream());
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
    return executeSdk(
        () -> {
          try (final var out = new ByteArrayOutputStream()) {
            container
                .getBlobClient(blobName(key))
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
    return executeSdk(
        () -> {
          try {
            final var options =
                new BlobInputStreamOptions().setRange(new BlobRange(offset, length));
            return Optional.of(container.getBlobClient(blobName(key)).openInputStream(options));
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
    return executeSdk(
        () -> {
          try {
            final var props = container.getBlobClient(blobName(key)).getProperties();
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
    return executeSdk(
        () -> {
          final int pageSize = Math.min(limit, MAX_RESULTS_PER_PAGE - 1) + 1;
          final var options =
              new ListBlobsOptions().setPrefix(basePath + prefix).setMaxResultsPerPage(pageSize);
          if (startAfter != null) {
            options.setStartFrom(basePath + startAfter);
          }
          final var result = new ArrayList<StoredObject>();
          try {
            final PagedIterable<BlobItem> items = container.listBlobs(options, null);
            for (final var item : items) {
              final var name = item.getName();
              if (name.endsWith("/") || !name.startsWith(basePath)) {
                continue;
              }
              final var relativeKey = name.substring(basePath.length());
              if (relativeKey.isEmpty()
                  || (startAfter != null
                      && ObjectStore.compareKeysUtf8(relativeKey, startAfter) <= 0)) {
                continue;
              }
              final var props = item.getProperties();
              result.add(
                  new StoredObject(
                      relativeKey, props.getContentLength(), props.getLastModified().toInstant()));
              if (result.size() == limit) {
                break;
              }
            }
          } catch (final BlobStorageException e) {
            notFound(e);
          }
          return result;
        });
  }

  @Override
  public void delete(final String key) {
    ObjectStore.validateKey(key);
    executeSdk(
        () -> {
          try {
            container.getBlobClient(blobName(key)).deleteIfExists();
          } catch (final BlobStorageException e) {
            // A missing container means the blob does not exist.
            notFound(e);
          }
        });
  }

  @Override
  public void deletePrefix(final String prefix) {
    ObjectStore.validateDeletePrefix(prefix);
    executeSdk(
        () -> {
          final var batchUrls = new ArrayList<String>(MAX_DELETE_BATCH_SIZE);
          try {
            for (final var item :
                container.listBlobs(new ListBlobsOptions().setPrefix(basePath + prefix), null)) {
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
        });
  }

  /**
   * Returns the block size of a chunked upload of a file of the given size: at least {@link
   * #MIN_BLOCK_SIZE}, and large enough to stay within the {@link #MAX_BLOCKS} blocks of a blob.
   */
  static long blockSize(final long fileSize) {
    return Math.clamp(Math.ceilDiv(fileSize, MAX_BLOCKS), MIN_BLOCK_SIZE, MAX_BLOCK_SIZE);
  }

  private void submitDeleteBatch(final List<String> blobUrls) {
    final var batch = batchClient.getBlobBatch();
    final var responses = new ArrayList<Response<Void>>(blobUrls.size());
    for (final var url : blobUrls) {
      responses.add(batch.deleteBlob(url));
    }
    batchClient.submitBatchWithResponse(batch, false, null, null);
    BlobStorageException failure = null;
    for (final var response : responses) {
      try {
        // a failed sub-response throws its BlobStorageException with Azure's error code
        response.getStatusCode();
      } catch (final BlobStorageException e) {
        if (e.getStatusCode() == HTTP_NOT_FOUND) {
          continue; // deleted concurrently
        }
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static <T> Optional<T> notFound(final BlobStorageException e) {
    if (e.getStatusCode() == HTTP_NOT_FOUND) {
      return Optional.empty();
    }
    throw e;
  }

  private static void executeSdk(final Runnable action) {
    executeSdk(
        () -> {
          action.run();
          return null;
        });
  }

  private static <T> T executeSdk(final Supplier<T> action) {
    try {
      return action.get();
    } catch (final RuntimeException e) {
      if (isInterruption(e)) {
        Thread.currentThread().interrupt();
        if (e instanceof final UncheckedIOException uio
            && uio.getCause() instanceof InterruptedIOException) {
          throw uio;
        }
        final var interrupted = new InterruptedIOException("Interrupted during Azure SDK request");
        interrupted.initCause(e);
        throw new UncheckedIOException(interrupted);
      }
      throw e;
    }
  }

  private static boolean isInterruption(final Throwable error) {
    return Thread.currentThread().isInterrupted()
        || Stream.iterate(error, Objects::nonNull, Throwable::getCause)
            .limit(MAX_CAUSE_DEPTH)
            .anyMatch(
                cause ->
                    cause instanceof InterruptedException
                        || cause instanceof InterruptedIOException);
  }
}

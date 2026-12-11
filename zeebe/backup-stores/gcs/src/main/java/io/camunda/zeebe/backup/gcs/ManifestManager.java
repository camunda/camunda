/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static io.camunda.zeebe.backup.common.BackupStorePaths.manifestPath;
import static io.camunda.zeebe.backup.common.BackupStorePaths.manifestPathPattern;
import static io.camunda.zeebe.backup.common.BackupStorePaths.manifestsPrefix;
import static io.camunda.zeebe.backup.common.BackupStorePaths.parseManifestPath;

import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.google.api.gax.paging.Page;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.Storage.BlobTargetOption;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.InProgressManifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.backup.common.PagedReads;
import io.camunda.zeebe.backup.common.SemaphoreLeasedScheduler;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import io.camunda.zeebe.util.retry.RetryDecorator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ManifestManager {

  public static final String ERROR_MSG_MANIFEST_ALREADY_EXISTS =
      "Expected to create new manifest for backup '%s', but already exists.";
  public static final String ERROR_MSG_MANIFEST_MODIFICATION =
      "Expected to complete manifest for backup '%s', but modification was detected unexpectedly.";
  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS)
          .setSerializationInclusion(Include.NON_ABSENT);
  public static final int PRECONDITION_FAILED = 412;
  private static final int NOT_FOUND = 404;
  private static final int LIST_MAX_RETRIES = 6;
  private static final int LIST_PAGE_SIZE = 1000;
  private static final int MANIFEST_READ_PARALLELISM = 16;
  private static final int MAX_CAUSE_DEPTH = 20;
  private static final Duration MIN_LIST_RETRY_DELAY = Duration.ofMillis(100);
  private static final Duration MAX_LIST_RETRY_DELAY = Duration.ofSeconds(2);
  private static final RetryDecorator MANIFEST_LIST_RETRY =
      new RetryDecorator(manifestListRetryConfiguration())
          .withRetryOnException(ManifestManager::shouldRetryListOperation);
  private static final Logger LOG = LoggerFactory.getLogger(ManifestManager.class);

  private final BucketInfo bucketInfo;
  private final Storage client;
  private final String basePath;
  private final ExecutorService executor;
  private final Semaphore manifestReadConcurrencyLimit = new Semaphore(MANIFEST_READ_PARALLELISM);

  ManifestManager(
      final Storage client,
      final BucketInfo bucketInfo,
      final String basePath,
      final ExecutorService executor) {
    this.bucketInfo = bucketInfo;
    this.client = client;
    this.basePath = basePath;
    this.executor = executor;
  }

  PersistedManifest createInitialManifest(final Backup backup) {
    final var manifest = Manifest.createInProgress(backup);
    final var blobInfo = manifestBlobInfoWithMetadata(backup.id(), manifest);
    try {
      final var blob =
          client.create(
              blobInfo, MAPPER.writeValueAsBytes(manifest), BlobTargetOption.doesNotExist());
      return new PersistedManifest(blob.getGeneration(), manifest);
    } catch (final StorageException e) {
      if (e.getCode() == PRECONDITION_FAILED) { // blob must already exist
        throw new UnexpectedManifestState(ERROR_MSG_MANIFEST_ALREADY_EXISTS.formatted(backup.id()));
      }
      throw e;
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  void completeManifest(final PersistedManifest persistedManifest) {
    writeIfGenerationMatches(
        persistedManifest.manifest().complete(), persistedManifest.generation());
  }

  void completeInProgressManifest(final Backup backup) {
    final var blob = client.get(manifestBlobInfo(backup.id()).getBlobId());
    if (blob == null) {
      throw new UnexpectedManifestState("Manifest does not exist for backup " + backup.id());
    }
    final Manifest existing;
    try {
      existing = MAPPER.readValue(blob.getContent(), Manifest.class);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    writeIfGenerationMatches(existing.asInProgress().complete(backup), blob.getGeneration());
  }

  /**
   * Writes the completed {@code manifest} only if its blob is still at {@code generation}, so a
   * manifest modified since it was read is never overwritten.
   */
  private void writeIfGenerationMatches(final Manifest manifest, final long generation) {
    try {
      client.create(
          manifestBlobInfoWithMetadata(manifest.id(), manifest),
          MAPPER.writeValueAsBytes(manifest),
          BlobTargetOption.generationMatch(generation));
    } catch (final StorageException e) {
      if (e.getCode() == PRECONDITION_FAILED) { // blob must have changed
        throw new UnexpectedManifestState(ERROR_MSG_MANIFEST_MODIFICATION.formatted(manifest.id()));
      }
      throw e;
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  Manifest getManifest(final BackupIdentifier id) {
    final var blob = client.get(manifestBlobInfo(id).getBlobId());
    if (blob == null) {
      return null;
    }

    try {
      return MAPPER.readValue(blob.getContent(), Manifest.class);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void markAsFailed(final BackupIdentifier id, final String failureReason) {
    final var blob = client.get(manifestBlobInfo(id).getBlobId());
    try {
      if (blob == null) {
        final var failed = Manifest.createFailed(id, failureReason);
        final var blobInfo = manifestBlobInfoWithMetadata(id, failed);
        client.create(blobInfo, MAPPER.writeValueAsBytes(failed), BlobTargetOption.doesNotExist());
      } else {
        final var existingManifest = MAPPER.readValue(blob.getContent(), Manifest.class);
        markAsFailed(existingManifest, failureReason);
      }
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void markAsFailed(final Manifest existingManifest, final String failureReason) {
    final var updatedManifest =
        switch (existingManifest.statusCode()) {
          case FAILED -> existingManifest.asFailed();
          case COMPLETED -> existingManifest.asCompleted().fail(failureReason);
          case IN_PROGRESS -> existingManifest.asInProgress().fail(failureReason);
          case DELETED ->
              throw new UnexpectedManifestState(
                  "Cannot fail a deleted manifest" + existingManifest.id());
        };

    if (existingManifest != updatedManifest) {
      try {
        client.create(
            manifestBlobInfoWithMetadata(existingManifest.id(), updatedManifest),
            MAPPER.writeValueAsBytes(updatedManifest));
      } catch (final JsonProcessingException e) {
        throw new RuntimeException(e);
      }
    }
  }

  /**
   * Marks the backup as failed only if its manifest is still {@code IN_PROGRESS}, with a write
   * conditional on the generation it was read at, so a manifest completed, failed, or deleted in
   * the meantime is left as it is.
   */
  void markAsFailedIfInProgress(final BackupIdentifier id, final String failureReason) {
    final var blob = client.get(manifestBlobInfo(id).getBlobId());
    if (blob == null) {
      return;
    }
    final byte[] content;
    try {
      content = blob.getContent();
    } catch (final StorageException e) {
      if (e.getCode() != NOT_FOUND) {
        throw e;
      }
      LOG.debug("Manifest of backup {} was deleted before it was read", id);
      return;
    }
    final Manifest existing;
    try {
      existing = MAPPER.readValue(content, Manifest.class);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    if (existing.statusCode() != StatusCode.IN_PROGRESS) {
      return;
    }
    try {
      writeIfGenerationMatches(existing.asInProgress().fail(failureReason), blob.getGeneration());
    } catch (final UnexpectedManifestState e) {
      LOG.debug("Manifest of backup {} changed after it was read as IN_PROGRESS, leaving it", id);
    } catch (final StorageException e) {
      if (e.getCode() != NOT_FOUND) {
        throw e;
      }
      LOG.debug("Manifest of backup {} was deleted after it was read as IN_PROGRESS", id);
    }
  }

  /**
   * Lists the page of backup statuses selected by the options. All matching blobs are enumerated
   * page by page, but only the selected ones become statuses: from their metadata where present,
   * otherwise by downloading the manifest, up to {@link #manifestReadConcurrencyLimit} at a time.
   */
  public List<BackupStatus> listBackupStatuses(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    final var pathPattern = manifestPathPattern(basePath, wildcard);
    LOG.debug("Listing backup statuses for wildcard {} with {}", wildcard, options);
    final var manifestBlobs = new ArrayList<ManifestBlob>();
    forEachManifestBlobPage(
        wildcardPrefix(wildcard),
        page -> {
          for (final var blob : page.getValues()) {
            final var matcher = pathPattern.matcher(blob.getName());
            if (!matcher.matches()) {
              continue;
            }
            final var id = parseManifestPath(matcher);
            if (id.isEmpty()) {
              LOG.warn(
                  "Tried interpreting blob {} as a backup manifest but failed", blob.getName());
              continue;
            }
            if (wildcard.matches(id.get())) {
              manifestBlobs.add(new ManifestBlob(id.get(), blob));
            }
          }
        });

    final var statuses =
        PagedReads.readPageAsync(manifestBlobs, ManifestBlob::id, options, this::readStatus).join();
    LOG.debug("Found {} matching backup statuses for wildcard {}", statuses.size(), wildcard);
    return statuses;
  }

  /**
   * Reads one blob's status: from its metadata where present, otherwise by downloading the
   * manifest. Empty if the manifest was deleted between listing and this read — retention's own
   * deletes race with its next sweep, so this is expected, not a failure. Skip it, like {@link
   * #getManifest} does.
   */
  private CompletableFuture<Optional<BackupStatus>> readStatus(final ManifestBlob manifestBlob) {
    return ManifestMetadata.toBackupStatus(manifestBlob.blob(), manifestBlob.id())
        .map(status -> CompletableFuture.completedFuture(Optional.of(status)))
        // Fallback: download the manifest for blobs without metadata
        .orElseGet(() -> downloadManifestStatus(manifestBlob.blob()));
  }

  private void forEachManifestBlobPage(final String prefix, final Consumer<Page<Blob>> onPage) {
    var pageToken = Optional.<String>empty();
    while (true) {
      final var page = listManifestBlobPageWithRetry(prefix, pageToken);
      onPage.accept(page);
      if (!page.hasNextPage()) {
        return;
      }
      pageToken = Optional.of(page.getNextPageToken());
    }
  }

  private Page<Blob> listManifestBlobPageWithRetry(
      final String prefix, final Optional<String> pageToken) {
    try {
      final var operationName =
          "list GCS backup manifests from bucket '%s' with prefix '%s'"
              .formatted(bucketInfo.getName(), prefix);
      return MANIFEST_LIST_RETRY.decorate(
          operationName, () -> listManifestBlobPage(prefix, pageToken), ignored -> false);
    } catch (final RuntimeException e) {
      throw e;
    } catch (final Exception e) {
      throw new RuntimeException(
          "Failed to list GCS backup manifests from bucket '%s' with prefix '%s'"
              .formatted(bucketInfo.getName(), prefix),
          e);
    }
  }

  private Page<Blob> listManifestBlobPage(final String prefix, final Optional<String> pageToken) {
    final var options = new ArrayList<BlobListOption>();
    options.add(BlobListOption.prefix(prefix));
    options.add(BlobListOption.pageSize(LIST_PAGE_SIZE));
    pageToken.map(BlobListOption::pageToken).ifPresent(options::add);
    return client.list(bucketInfo.getName(), options.toArray(BlobListOption[]::new));
  }

  private static boolean shouldRetryListOperation(final Throwable error) {
    return causes(error)
        .anyMatch(
            current ->
                current instanceof final StorageException storageException
                    && shouldRetryStorageException(storageException));
  }

  private static boolean shouldRetryStorageException(final StorageException storageException) {
    return storageException.isRetryable()
        || isServerError(storageException)
        || isNonHttpIoError(storageException);
  }

  private static boolean isServerError(final StorageException e) {
    final var statusCode = e.getCode();
    return statusCode >= 500 && statusCode < 600;
  }

  private static boolean isNonHttpIoError(final StorageException e) {
    return e.getCode() == 0 && hasCause(e, IOException.class);
  }

  private static boolean hasCause(
      final Throwable error, final Class<? extends Throwable> causeType) {
    return causes(error).anyMatch(causeType::isInstance);
  }

  private static Stream<Throwable> causes(final Throwable error) {
    return Stream.iterate(error, Objects::nonNull, Throwable::getCause).limit(MAX_CAUSE_DEPTH);
  }

  private static RetryConfiguration manifestListRetryConfiguration() {
    final var retryConfiguration = new RetryConfiguration();
    retryConfiguration.setMaxRetries(LIST_MAX_RETRIES);
    retryConfiguration.setMinRetryDelay(MIN_LIST_RETRY_DELAY);
    retryConfiguration.setMaxRetryDelay(MAX_LIST_RETRY_DELAY);
    return retryConfiguration;
  }

  /**
   * Downloads and parses a manifest without status metadata. Empty, not exceptional, if the
   * manifest was deleted between listing and this read: {@link StorageException} is unchecked, so
   * without this the racing deletion would fail the whole page instead of skipping one entry, the
   * way {@link #getManifest} already tolerates a 404 by returning null.
   */
  private CompletableFuture<Optional<BackupStatus>> downloadManifestStatus(final Blob blob) {
    return SemaphoreLeasedScheduler.schedule(
        () -> {
          try {
            final var manifest =
                MAPPER.readValue(client.readAllBytes(blob.getBlobId()), Manifest.class);
            return Optional.of(Manifest.toStatus(manifest));
          } catch (final StorageException e) {
            if (e.getCode() == NOT_FOUND) {
              return Optional.<BackupStatus>empty();
            }
            throw e;
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }
        },
        executor,
        manifestReadConcurrencyLimit);
  }

  public void deleteManifest(final Manifest manifest) {
    final var blobInfo = manifestBlobInfo(manifest.id());
    client.delete(blobInfo.getBlobId());
  }

  public void markAsDeleted(final Manifest manifest) {
    final var deletedManifest =
        switch (manifest.statusCode()) {
          case DELETED -> manifest;
          case COMPLETED -> manifest.asCompleted().delete();
          case IN_PROGRESS -> manifest.asInProgress().delete();
          case FAILED -> manifest.asFailed().delete();
        };
    if (manifest != deletedManifest) {
      try {
        client.create(
            manifestBlobInfoWithMetadata(manifest.id(), deletedManifest),
            MAPPER.writeValueAsBytes(deletedManifest));
      } catch (final JsonProcessingException e) {
        throw new RuntimeException(e);
      }
    }
  }

  private BlobInfo manifestBlobInfo(final BackupIdentifier id) {
    return BlobInfo.newBuilder(bucketInfo, manifestPath(basePath, id))
        .setContentType("application/json")
        .build();
  }

  private BlobInfo manifestBlobInfoWithMetadata(
      final BackupIdentifier id, final Manifest manifest) {
    return BlobInfo.newBuilder(bucketInfo, manifestPath(basePath, id))
        .setContentType("application/json")
        .setMetadata(ManifestMetadata.fromManifest(manifest))
        .build();
  }

  /**
   * Tries to build the longest possible prefix based on the given wildcard. If the first component
   * of prefix is not present in the wildcard, the prefix will be empty. If the second component of
   * the prefix is empty, the prefix will only contain the first prefix component and so forth.
   */
  private String wildcardPrefix(final BackupIdentifierWildcard wildcard) {
    return manifestsPrefix(basePath, wildcard);
  }

  record PersistedManifest(Long generation, InProgressManifest manifest) {}

  private record ManifestBlob(BackupIdentifier id, Blob blob) {}
}

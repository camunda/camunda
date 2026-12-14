/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static io.camunda.zeebe.backup.common.BackupStorePaths.SEGMENTS_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SNAPSHOT_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.formatBasePath;
import static io.camunda.zeebe.backup.common.BackupStorePaths.metadataPath;

import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.gax.retrying.RetrySettings;
import com.google.cloud.ServiceOptions;
import com.google.cloud.http.HttpTransportOptions;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.StorageOptions;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.InProgressCompletion;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.backup.common.SemaphoreLeasedScheduler;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.ConfigurationException;
import io.camunda.zeebe.backup.gcs.GcsConnectionConfig.Authentication.None;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GcsBackupStore implements BackupStore {
  public static final String ERROR_MSG_BACKUP_NOT_FOUND =
      "Expected to restore from backup with id '%s', but does not exist.";
  public static final String ERROR_MSG_BACKUP_WRONG_STATE_TO_RESTORE =
      "Expected to restore from completed backup with id '%s', but was in state '%s'";
  public static final String ERROR_VALIDATION_FAILED =
      "Invalid configuration for GcsBackupStore: %s";

  /**
   * Retention hands the leader a batch of up to a thousand deletions at once. Each deletion makes
   * several requests to GCS, and the client opens a connection per concurrent request, so without a
   * bound the leader fails with connection errors instead of draining the batch.
   */
  static final int DELETE_PARALLELISM = 16;

  private static final Logger LOG = LoggerFactory.getLogger(GcsBackupStore.class);

  private final ExecutorService executor;
  private final Semaphore deleteConcurrencyLimit = new Semaphore(DELETE_PARALLELISM);
  private final ManifestManager manifestManager;
  private final FileSetManager fileSetManager;
  private final Semaphore transferConcurrencyLimit;
  private final ObjectStore rawObjectStore;
  private final ObjectStore objectStore;
  private final Storage client;
  private final BucketInfo bucketInfo;
  private final String basePath;
  private final GcsBackupConfig config;

  GcsBackupStore(final GcsBackupConfig config) {
    this(config, buildClient(config));
  }

  GcsBackupStore(final GcsBackupConfig config, final Storage client) {
    this.config = config;
    bucketInfo = BucketInfo.of(config.bucketName());
    basePath = formatBasePath(Optional.ofNullable(config.basePath()));
    this.client = client;
    executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("zeebe-backup-gcs-", 0).factory());
    manifestManager = new ManifestManager(client, bucketInfo, basePath, executor);
    transferConcurrencyLimit = new Semaphore(config.maxConcurrentTransfers(), true);
    fileSetManager =
        new FileSetManager(
            client, bucketInfo, basePath, executor, transferConcurrencyLimit, config.bufferSize());
    rawObjectStore =
        new GcsObjectStore(
            client,
            config.bucketName(),
            basePath + STREAMING_DIRECTORY_NAME + "/",
            config.bufferSize(),
            config.retry());
    objectStore =
        ConcurrencyLimitingObjectStore.layer(transferConcurrencyLimit).wrap(rawObjectStore);
  }

  public static BackupStore of(final GcsBackupConfig config) {
    return new GcsBackupStore(config);
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return config.maxConcurrentTransfers();
  }

  /**
   * Returns the {@link ObjectStore} of the streaming backup log.
   *
   * <p>It shares {@code maxConcurrentTransfers} permits with regular backups. {@code openStream}
   * and {@code openRange} hold a permit until the returned stream is closed, so callers must close
   * streams promptly and before issuing nested store operations; otherwise permits run out and
   * regular backups block.
   */
  @Override
  public ObjectStore objectStore() {
    return objectStore;
  }

  /**
   * Like {@link #objectStore()}, with {@code innerLayer} applied between the transfer limiter and
   * the GCS store. The same permit rules apply: the transfer permits are shared with regular
   * backups, and streams opened by {@code openStream} and {@code openRange} hold one until closed,
   * so callers must close them promptly and before issuing nested store operations.
   */
  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    Objects.requireNonNull(innerLayer, "innerLayer");
    return ConcurrencyLimitingObjectStore.layer(transferConcurrencyLimit)
        .wrap(innerLayer.wrap(rawObjectStore));
  }

  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return CompletableFuture.supplyAsync(
            () -> manifestManager.createInitialManifest(backup), executor)
        .thenComposeAsync(
            persistedManifest -> {
              final var snapshotFuture =
                  CompletableFuture.runAsync(
                      () ->
                          fileSetManager.save(
                              backup.id(), SNAPSHOT_FILESET_NAME, backup.snapshot()),
                      executor);
              final var segmentsFuture =
                  CompletableFuture.runAsync(
                      () ->
                          fileSetManager.save(
                              backup.id(), SEGMENTS_FILESET_NAME, backup.segments()),
                      executor);

              return CompletableFuture.allOf(snapshotFuture, segmentsFuture)
                  .handleAsync(
                      (ignored, error) -> {
                        if (error != null) {
                          manifestManager.markAsFailed(
                              persistedManifest.manifest(), error.getMessage());
                          throw new GcsBackupStoreException.UploadException(
                              "Failed to save backup contents", error);
                        }
                        return persistedManifest;
                      },
                      executor);
            },
            executor)
        .thenAcceptAsync(
            persistedManifest -> {
              try {
                manifestManager.completeManifest(persistedManifest);
              } catch (final Exception e) {
                manifestManager.markAsFailed(persistedManifest.manifest(), e.getMessage());
                throw e;
              }
            },
            executor);
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return CompletableFuture.runAsync(
        () -> {
          try {
            manifestManager.createInitialManifest(backup);
          } catch (final UnexpectedManifestState e) {
            // the create-only write fails with this exception only if a manifest already exists
            throw new ManifestAlreadyExistsException(backup.id(), e);
          }
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return InProgressCompletion.withoutFiles(
        backup,
        () ->
            CompletableFuture.runAsync(
                () -> manifestManager.completeInProgressManifest(backup), executor));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            return BackupStatusImpl.doesNotExist(id);
          }
          return Manifest.toStatus(manifest);
        },
        executor);
  }

  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    return CompletableFuture.supplyAsync(
        () -> manifestManager.listBackupStatuses(wildcard, options), executor);
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return SemaphoreLeasedScheduler.schedule(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            return null;
          } else if (manifest.statusCode() != StatusCode.DELETED) {
            throw new UnexpectedManifestState(
                "Cannot delete Backup with id '%s', must be marked as deleted."
                    .formatted(id.toString()));
          }
          final var snapshotIds = fileSetManager.collectBlobIds(id, SNAPSHOT_FILESET_NAME);
          final var segmentIds = fileSetManager.collectBlobIds(id, SEGMENTS_FILESET_NAME);
          final List<BlobId> allIds = new ArrayList<>(snapshotIds);
          allIds.addAll(segmentIds);
          fileSetManager.deleteBlobs(allIds);
          manifestManager.deleteManifest(manifest);
          return null;
        },
        executor,
        deleteConcurrencyLimit);
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            throw new RuntimeException(ERROR_MSG_BACKUP_NOT_FOUND.formatted(id));
          }
          return switch (manifest.statusCode()) {
            case FAILED, DELETED, IN_PROGRESS ->
                throw new RuntimeException(
                    ERROR_MSG_BACKUP_WRONG_STATE_TO_RESTORE.formatted(id, manifest.statusCode()));
            case COMPLETED -> {
              final var completed = manifest.asCompleted();
              final var snapshotFuture =
                  CompletableFuture.supplyAsync(
                      () ->
                          fileSetManager.restore(
                              id, SNAPSHOT_FILESET_NAME, completed.snapshot(), targetFolder),
                      executor);
              final var segmentsFuture =
                  CompletableFuture.supplyAsync(
                      () ->
                          fileSetManager.restore(
                              id, SEGMENTS_FILESET_NAME, completed.segments(), targetFolder),
                      executor);

              // Wait for both to complete
              CompletableFuture.allOf(snapshotFuture, segmentsFuture).join();

              yield new BackupImpl(
                  id, manifest.descriptor(), snapshotFuture.join(), segmentsFuture.join());
            }
          };
        },
        executor);
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return CompletableFuture.supplyAsync(
        () -> {
          manifestManager.markAsFailed(id, failureReason);
          return BackupStatusCode.FAILED;
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return CompletableFuture.runAsync(
        () -> manifestManager.markAsFailedIfInProgress(id, failureReason), executor);
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return SemaphoreLeasedScheduler.schedule(
        () -> {
          final var manifest = manifestManager.getManifest(id);
          if (manifest == null) {
            throw new RuntimeException(ERROR_MSG_BACKUP_NOT_FOUND.formatted(id));
          }
          manifestManager.markAsDeleted(manifest);
          return BackupStatusCode.DELETED;
        },
        executor,
        deleteConcurrencyLimit);
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    return CompletableFuture.runAsync(
        () -> {
          final var blobInfo = backupMetadataBlobInfo(partitionId);
          client.create(blobInfo, content);
        },
        executor);
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return CompletableFuture.supplyAsync(
        () -> {
          final var blobId = backupMetadataBlobInfo(partitionId).getBlobId();
          final var blob = client.get(blobId);
          if (blob == null || !blob.exists()) {
            return Optional.empty();
          }
          return Optional.of(blob.getContent());
        },
        executor);
  }

  @Override
  public CompletableFuture<Void> closeAsync() {
    return CompletableFuture.runAsync(
        () -> {
          try {
            executor.shutdown();
            final var closed = executor.awaitTermination(1, TimeUnit.MINUTES);
            if (!closed) {
              executor.shutdownNow();
            }
            client.close();
          } catch (final Exception e) {
            throw new RuntimeException(e);
          }
        });
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return CompletableFuture.runAsync(
            () -> {
              try {
                // Trigger a list operation to verify connection
                final var ignored =
                    client
                        .list(config.bucketName(), BlobListOption.pageSize(1))
                        .iterateAll()
                        .iterator()
                        .hasNext();
              } catch (final Exception e) {
                throw new ConfigurationException(
                    "Unable to connect to GCS bucket '%s': %s"
                        .formatted(config.bucketName(), e.getMessage()),
                    e);
              }
            },
            executor)
        .orTimeout(10, TimeUnit.SECONDS)
        .exceptionally(
            error -> {
              if (error instanceof TimeoutException) {
                throw new ConfigurationException(
                    "Failed to connect to GCS: connection timed out after 10 seconds");
              }
              throw new ConfigurationException(
                  "Failed to connect to GCS with the provided configuration '%s'".formatted(config),
                  error);
            });
  }

  private BlobInfo backupMetadataBlobInfo(final int partitionId) {
    return BlobInfo.newBuilder(bucketInfo, metadataPath(basePath, partitionId)).build();
  }

  /**
   * Transport options capping how long a single request may stall, or empty to leave the
   * google-http-client defaults in place. Slow storage backends can stall a response past its
   * default of 20s, or stall a content upload indefinitely, which fails the whole backup.
   */
  static Optional<HttpTransportOptions> transportOptions(final GcsBackupConfig config) {
    if (config.readTimeout().isEmpty() && config.writeTimeout().isEmpty()) {
      return Optional.empty();
    }

    final var optionsBuilder = HttpTransportOptions.newBuilder();
    config.readTimeout().ifPresent(timeout -> optionsBuilder.setReadTimeout(toMillis(timeout)));
    // HttpTransportOptions has no write timeout, even though the underlying request supports one.
    return Optional.of(
        config
            .writeTimeout()
            .map(timeout -> writeTimeoutOptions(optionsBuilder, toMillis(timeout)))
            .orElseGet(optionsBuilder::build));
  }

  /**
   * Retry settings bounding how long the client keeps retrying a failing request, or empty to leave
   * the library defaults in place. The defaults retry for up to 50s, which delays reporting an
   * unreachable endpoint.
   */
  static Optional<RetrySettings> retrySettings(final GcsBackupConfig config) {
    if (config.retry().totalTimeout().isEmpty() && config.retry().maxAttempts().isEmpty()) {
      return Optional.empty();
    }

    final var settings = ServiceOptions.getDefaultRetrySettings().toBuilder();
    config.retry().totalTimeout().ifPresent(settings::setTotalTimeoutDuration);
    config.retry().maxAttempts().ifPresent(settings::setMaxAttempts);
    return Optional.of(settings.build());
  }

  private static HttpTransportOptions writeTimeoutOptions(
      final HttpTransportOptions.Builder optionsBuilder, final int writeTimeoutMillis) {
    return new HttpTransportOptions(optionsBuilder) {
      @Override
      public HttpRequestInitializer getHttpRequestInitializer(
          final ServiceOptions<?, ?> serviceOptions) {
        final var delegate = super.getHttpRequestInitializer(serviceOptions);
        return request -> {
          delegate.initialize(request);
          request.setWriteTimeout(writeTimeoutMillis);
        };
      }
    };
  }

  private static int toMillis(final Duration timeout) {
    return Math.toIntExact(timeout.toMillis());
  }

  public static Storage buildClient(final GcsBackupConfig config) {
    final var builder =
        StorageOptions.newBuilder()
            .setHost(config.connection().host())
            .setCredentials(config.connection().auth().credentials());

    transportOptions(config).ifPresent(builder::setTransportOptions);
    retrySettings(config).ifPresent(builder::setRetrySettings);

    // Without authentication, we need to set the project ID explicitly
    if (config.connection().auth() instanceof None(final String projectId)) {
      builder.setProjectId(projectId);
    }

    return builder.build().getService();
  }

  public static void validateConfig(final GcsBackupConfig config) {
    if (config == null) {
      throw new IllegalArgumentException(ERROR_VALIDATION_FAILED.formatted("config is null"));
    }

    if (config.bucketName() == null || config.bucketName().isBlank()) {
      throw new IllegalArgumentException(
          ERROR_VALIDATION_FAILED.formatted("bucketName must not be null or empty"));
    }

    if (config.connection() == null) {
      throw new IllegalArgumentException(
          ERROR_VALIDATION_FAILED.formatted("connection configuration must not be null"));
    }

    if (config.connection().auth() == null) {
      throw new IllegalArgumentException(
          ERROR_VALIDATION_FAILED.formatted("authentication configuration must not be null"));
    }

    // Validate None authentication has projectId
    if (config.connection().auth() instanceof None(final var projectId)) {
      if (projectId == null || projectId.isBlank()) {
        throw new IllegalArgumentException(
            ERROR_VALIDATION_FAILED.formatted(
                "projectId must be provided when using no authentication"));
      }
    }

    // Max concurrent transfers validation
    if (config.maxConcurrentTransfers() <= 0) {
      throw new IllegalArgumentException(
          ERROR_VALIDATION_FAILED.formatted(
              "maxConcurrentTransfers must be positive, got " + config.maxConcurrentTransfers()));
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.azure;

import static io.camunda.zeebe.backup.common.BackupStorePaths.SEGMENTS_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SNAPSHOT_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.metadataPath;

import com.azure.core.http.HttpClient;
import com.azure.core.util.BinaryData;
import com.azure.core.util.HttpClientOptions;
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.batch.BlobBatchClientBuilder;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.common.StorageSharedKeyCredential;
import com.azure.storage.common.policy.RequestRetryOptions;
import com.azure.storage.common.policy.RetryPolicyType;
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
import io.camunda.zeebe.backup.azure.AzureBackupStoreException.ConfigurationException;
import io.camunda.zeebe.backup.azure.AzureBackupStoreException.ContainerDoesNotExist;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.InProgressCompletion;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.backup.common.SemaphoreLeasedScheduler;
import java.nio.file.Path;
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
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link BackupStore} for Azure. Stores all backups in a given bucket.
 *
 * <p>All created object keys are prefixed by the {@link BackupIdentifier}, with the following
 * scheme: {@code basePath/partitionId/checkpointId/nodeId}.
 *
 * <p>The transfer permits ({@link #MAX_CONCURRENT_FILE_OPERATIONS}) belong to the store instance,
 * so a {@code AzureBackupStore} shared per tenant shares them across all partitions of the physical
 * tenant.
 */
public final class AzureBackupStore implements BackupStore {
  public static final String ERROR_MSG_BACKUP_NOT_FOUND =
      "Expected to find backup with id '%s', but does not exist.";
  public static final String ERROR_MSG_BACKUP_NOT_COMPLETED =
      "Expected to find completed backup with id '%s', but was in state '%s'";

  /**
   * Bounds concurrent file transfers by admission: each admitted transfer holds one permit. {@link
   * AzureObjectStore} streaming transfers use one HTTP connection each and legacy {@link
   * FileSetManager} transfers at most two, so at most {@code 50 × 2 = 100} connections are in use,
   * well below the 500 of Reactor Netty's default pool. Matches the default of GCS and S3.
   */
  static final int MAX_CONCURRENT_FILE_OPERATIONS = 50;

  /**
   * Retention hands the leader a batch of up to a thousand deletions at once, only waiting for the
   * commands to be processed, not for the backups to be gone, so every deletion starts right away.
   * Each one makes several requests, so without a bound a large batch opens far more connections
   * than the client can sustain. Bounded to the same width GCS uses for the same reason.
   */
  static final int DELETE_PARALLELISM = 16;

  private static final Logger LOG = LoggerFactory.getLogger(AzureBackupStore.class);
  private final ExecutorService executor;
  private final ExecutorService credentialExecutor;
  private final Semaphore deleteConcurrencyLimit = new Semaphore(DELETE_PARALLELISM);
  private final ReentrantLock containerCreationLock = new ReentrantLock();
  private final FileSetManager fileSetManager;
  private final ManifestManager manifestManager;
  private final Semaphore transferConcurrencyLimit;
  private final ObjectStore rawObjectStore;
  private final ObjectStore objectStore;
  private final BlobContainerClient blobContainerClient;
  private volatile boolean containerCreated;

  AzureBackupStore(final AzureBackupConfig config) {
    this(config, newCredentialExecutor());
  }

  private AzureBackupStore(
      final AzureBackupConfig config, final ExecutorService credentialExecutor) {
    this(config, buildClient(config, credentialExecutor), credentialExecutor);
  }

  AzureBackupStore(final AzureBackupConfig config, final BlobServiceClient client) {
    this(config, client, null);
  }

  AzureBackupStore(
      final AzureBackupConfig config,
      final BlobServiceClient client,
      final ExecutorService credentialExecutor) {
    this.credentialExecutor = credentialExecutor;
    executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("zeebe-backup-azure-", 0).factory());
    blobContainerClient = getContainerClient(client, config);
    final boolean createContainer = isCreateContainer(config);
    containerCreated = !createContainer;

    final var blobBatchClient = new BlobBatchClientBuilder(client).buildClient();
    transferConcurrencyLimit = new Semaphore(MAX_CONCURRENT_FILE_OPERATIONS, true);
    fileSetManager =
        new FileSetManager(
            blobContainerClient,
            blobBatchClient,
            createContainer,
            executor,
            transferConcurrencyLimit);
    manifestManager = new ManifestManager(blobContainerClient, createContainer, executor);
    rawObjectStore =
        new AzureObjectStore(
            blobContainerClient,
            // container-scoped, so container (service or user delegation) SAS tokens work
            new BlobBatchClientBuilder(blobContainerClient).buildClient(),
            STREAMING_DIRECTORY_NAME + "/",
            this::assureContainerCreated);
    objectStore =
        ConcurrencyLimitingObjectStore.layer(transferConcurrencyLimit).wrap(rawObjectStore);
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return MAX_CONCURRENT_FILE_OPERATIONS;
  }

  /**
   * Returns the {@link ObjectStore} of the streaming backup log.
   *
   * <p>It shares {@link #MAX_CONCURRENT_FILE_OPERATIONS} permits with {@link FileSetManager}, each
   * admitting one transfer using at most one HTTP connection. A store shared per tenant shares the
   * permits across all partitions of the physical tenant. {@code openStream} and {@code openRange}
   * hold a permit until the returned stream is closed, so callers must close streams promptly and
   * before issuing nested store operations; otherwise permits run out and regular backups block.
   */
  @Override
  public ObjectStore objectStore() {
    return objectStore;
  }

  /**
   * Like {@link #objectStore()}, with {@code innerLayer} applied between the transfer limiter and
   * the Azure store. The same permit rules apply: the transfer permits are shared with {@link
   * FileSetManager}, and streams opened by {@code openStream} and {@code openRange} hold one until
   * closed, so callers must close them promptly and before issuing nested store operations.
   */
  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    Objects.requireNonNull(innerLayer, "innerLayer");
    return ConcurrencyLimitingObjectStore.layer(transferConcurrencyLimit)
        .wrap(innerLayer.wrap(rawObjectStore));
  }

  /**
   * Retry options bounding the attempts of a failing request, or empty to leave the SDK defaults in
   * place. The SDK default of 4 attempts with exponential backoff delays reporting an unreachable
   * endpoint.
   */
  static Optional<RequestRetryOptions> retryOptions(final AzureBackupConfig config) {
    return config
        .retry()
        .maxAttempts()
        .map(
            maxAttempts ->
                new RequestRetryOptions(
                    RetryPolicyType.EXPONENTIAL, maxAttempts, (Integer) null, null, null, null));
  }

  public static BlobServiceClient buildClient(
      final AzureBackupConfig config, final ExecutorService credentialExecutor) {
    final var builder = new BlobServiceClientBuilder();

    httpClientOptions(config).map(HttpClient::createDefault).ifPresent(builder::httpClient);
    retryOptions(config).ifPresent(builder::retryOptions);

    // BlobServiceClientBuilder has their own validations, for building the client
    if (config.sasTokenConfig() != null) {
      return builder
          .sasToken(config.sasTokenConfig().value())
          .endpoint(config.endpoint())
          .buildClient();
    } else if (config.connectionString() != null) {
      return builder.connectionString(config.connectionString()).buildClient();
    } else if (config.accountName() != null || config.accountKey() != null) {
      final var credential =
          new StorageSharedKeyCredential(
              Objects.requireNonNull(
                  config.accountName(),
                  "Account key is specified but no account name was provided."),
              Objects.requireNonNull(
                  config.accountKey(),
                  "Account name is specified but no account key was provided."));
      return builder.endpoint(config.endpoint()).credential(credential).buildClient();
    } else {
      LOG.info(
          "No connection string, sas token or account credentials are configured, using DefaultAzureCredentialBuilder for authentication.");
      return builder
          .endpoint(config.endpoint())
          .credential(
              new DefaultAzureCredentialBuilder().executorService(credentialExecutor).build())
          .buildClient();
    }
  }

  // The SDK shared pool runs token tasks on virtual threads, which can deadlock when all carriers
  // are pinned: https://github.com/Azure/azure-sdk-for-java/issues/46231
  // The pool creates threads on demand and reaps them after 60s idle. The store owns the result
  // and shuts it down in closeAsync.
  static ExecutorService newCredentialExecutor() {
    return Executors.newCachedThreadPool(
        Thread.ofPlatform().daemon().name("zeebe-backup-azure-credential-", 0).factory());
  }

  BlobContainerClient getContainerClient(
      final BlobServiceClient client, final AzureBackupConfig config) {
    final BlobContainerClient blobContainerClient =
        client.getBlobContainerClient(config.containerName());

    if (!config.createContainer()) {
      LOG.debug(
          "Setting up Azure Store with existing container: {}",
          blobContainerClient.getBlobContainerName());
      // (delegation and service) sas token don't have the permissions to list containers,
      //  we trust that the user has created the container beforehand.
      if ((config.sasTokenConfig() == null || config.sasTokenConfig().type().isAccount())
          && !blobContainerClient.exists()) {
        throw new ContainerDoesNotExist(
            ("The container %s does not exist. Please create it before using "
                    + "the backup store. Otherwise set createContainer to true, "
                    + "to enable the creation of the container during Azure "
                    + "backup store initialization.")
                .formatted(blobContainerClient.getBlobContainerName()));
      }
    }

    return blobContainerClient;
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
                  .whenCompleteAsync(
                      (ignored, error) -> {
                        if (error != null) {
                          manifestManager.markAsFailed(
                              persistedManifest.manifest().id(), error.getMessage());
                        }
                      },
                      executor)
                  .thenApplyAsync(ignored -> persistedManifest, executor);
            },
            executor)
        .thenAcceptAsync(
            persistedManifest -> {
              try {
                manifestManager.completeManifest(persistedManifest);
              } catch (final Exception e) {
                manifestManager.markAsFailed(persistedManifest.manifest().id(), e.getMessage());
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
        () ->
            manifestManager.listManifests(wildcard, options).stream()
                .map(Manifest::toStatus)
                .toList(),
        executor);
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
          final var snapshotUrls = fileSetManager.collectBlobUrls(id, SNAPSHOT_FILESET_NAME);
          final var segmentUrls = fileSetManager.collectBlobUrls(id, SEGMENTS_FILESET_NAME);
          final List<String> allUrls = new ArrayList<>(snapshotUrls);
          allUrls.addAll(segmentUrls);
          fileSetManager.deleteBlobs(allUrls);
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
            throw new UnexpectedManifestState(ERROR_MSG_BACKUP_NOT_FOUND.formatted(id));
          }
          return switch (manifest.statusCode()) {
            case FAILED, IN_PROGRESS, DELETED ->
                throw new UnexpectedManifestState(
                    ERROR_MSG_BACKUP_NOT_COMPLETED.formatted(id, manifest.statusCode()));
            case COMPLETED -> {
              final var completed = manifest.asCompleted();
              final var snapshot =
                  fileSetManager.restore(
                      id, SNAPSHOT_FILESET_NAME, completed.snapshot(), targetFolder);
              final var segments =
                  fileSetManager.restore(
                      id, SEGMENTS_FILESET_NAME, completed.segments(), targetFolder);
              yield new BackupImpl(id, manifest.descriptor(), snapshot, segments);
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
            throw new UnexpectedManifestState(ERROR_MSG_BACKUP_NOT_FOUND.formatted(id));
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
          assureContainerCreated();
          final var blobName = backupMetadataPath(partitionId);
          final var blobClient = blobContainerClient.getBlobClient(blobName);
          blobClient.upload(BinaryData.fromBytes(content), true);
        },
        executor);
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return CompletableFuture.supplyAsync(
        () -> {
          assureContainerCreated();
          final var blobName = backupMetadataPath(partitionId);
          final var blobClient = blobContainerClient.getBlobClient(blobName);
          if (!blobClient.exists()) {
            return Optional.empty();
          }
          return Optional.of(blobClient.downloadContent().toBytes());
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
              LOG.warn("Failed to orderly shutdown Azure Store Executor within one minute.");
              executor.shutdownNow();
            }
          } catch (final Exception e) {
            LOG.error("Failed to shutdown of Azure Store Executor.");
            throw new RuntimeException(e);
          } finally {
            if (credentialExecutor != null) {
              shutdownCredentialExecutor();
            }
          }
        });
  }

  private void shutdownCredentialExecutor() {
    try {
      credentialExecutor.shutdown();
      final var closed = credentialExecutor.awaitTermination(1, TimeUnit.MINUTES);
      if (!closed) {
        LOG.warn("Failed to orderly shutdown Azure Credential Executor within one minute.");
        credentialExecutor.shutdownNow();
      }
    } catch (final Exception e) {
      LOG.warn("Failed to shutdown Azure Credential Executor.", e);
      credentialExecutor.shutdownNow();
    }
  }

  @Override
  @SuppressWarnings("ReturnValueIgnored")
  public CompletableFuture<Void> verifyConnection() {
    return CompletableFuture.runAsync(
            () -> {
              try {
                blobContainerClient
                    .listBlobs(new ListBlobsOptions().setMaxResultsPerPage(1), null)
                    .stream()
                    .findFirst();
              } catch (final Exception e) {
                throw new ConfigurationException(
                    "Failed to connect to Azure Blob Storage with the provided configuration", e);
              }
            },
            executor)
        .orTimeout(10, TimeUnit.SECONDS)
        .exceptionally(
            error -> {
              if (error instanceof TimeoutException) {
                throw new ConfigurationException(
                    "Failed to connect to Azure Blob Storage: connection timed out after 10 seconds");
              }
              throw new ConfigurationException(
                  "Failed to connect to Azure Blob Storage with the provided configuration", error);
            });
  }

  private String backupMetadataPath(final int partitionId) {
    return metadataPath(partitionId);
  }

  private void assureContainerCreated() {
    if (!containerCreated) {
      containerCreationLock.lock();
      try {
        if (!containerCreated) {
          blobContainerClient.createIfNotExists();
          containerCreated = true;
        }
      } finally {
        containerCreationLock.unlock();
      }
    }
  }

  public static void validateConfig(final AzureBackupConfig config) {
    if (config.sasTokenConfig() != null && !config.sasTokenConfig().type().isAccount()) {
      LOG.info(
          "User delegation or service SAS tokens are enabled, which do "
              + "not have permissions to access/create containers. The "
              + "creation and checks of the container existence will be skipped.");
    }
    if (moreThanOneNonNull(
        config.accountKey(), config.connectionString(), config.sasTokenConfig())) {
      LOG.warn(
          "More than one authentication method is configured, if present account SAS token will be used, "
              + "followed by connection string, and then account name with account key.");
    }
    if (config.connectionString() == null && config.endpoint() == null) {
      throw new IllegalArgumentException("Connection string or endpoint is required");
    }
    if (config.accountKey() != null && config.accountName() == null) {
      throw new IllegalArgumentException("Account key is specified but account name is missing");
    }
    if (config.accountName() != null && config.accountKey() == null) {
      throw new IllegalArgumentException("Account name is specified but account key is missing");
    }
    if (config.containerName() == null) {
      throw new IllegalArgumentException("Container name cannot be null.");
    }
  }

  private boolean isCreateContainer(final AzureBackupConfig config) {
    // if sas token is enabled, and its of the type delegation or service, then we don't create the
    // container.
    if (config.sasTokenConfig() != null && !config.sasTokenConfig().type().isAccount()) {
      return false;
    } else {
      return config.createContainer();
    }
  }

  private static boolean moreThanOneNonNull(final Object... values) {
    int count = 0;
    for (final Object value : values) {
      if (value != null) {
        count++;
      }
      if (count > 1) {
        return true;
      }
    }
    return false;
  }

  static Optional<HttpClientOptions> httpClientOptions(final AzureBackupConfig config) {
    if (config.readTimeout().isEmpty() && config.writeTimeout().isEmpty()) {
      return Optional.empty();
    }

    final var options = new HttpClientOptions();
    config
        .readTimeout()
        .ifPresent(timeout -> options.setResponseTimeout(timeout).setReadTimeout(timeout));
    config.writeTimeout().ifPresent(options::setWriteTimeout);
    return Optional.of(options);
  }

  public static BackupStore of(final AzureBackupConfig storeConfig) {
    return new AzureBackupStore(storeConfig);
  }
}

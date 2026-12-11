/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static io.camunda.zeebe.backup.common.BackupStorePaths.CONTENTS_DIRECTORY_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.MANIFESTS_DIRECTORY_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.MANIFEST_OBJECT_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SEGMENTS_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.SNAPSHOT_FILESET_NAME;
import static io.camunda.zeebe.backup.common.BackupStorePaths.formatBasePath;
import static io.camunda.zeebe.backup.common.BackupStorePaths.manifestPathPattern;
import static io.camunda.zeebe.backup.common.BackupStorePaths.manifestsPrefix;
import static io.camunda.zeebe.backup.common.BackupStorePaths.metadataPath;
import static io.camunda.zeebe.backup.common.BackupStorePaths.parseManifestPath;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.InProgressCompletion;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupDeletionIncomplete;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupInInvalidStateException;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReadException;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.ConfigurationException;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.ManifestParseException;
import io.camunda.zeebe.backup.s3.manifest.CompletedBackupManifest;
import io.camunda.zeebe.backup.s3.manifest.FileSet;
import io.camunda.zeebe.backup.s3.manifest.InProgressBackupManifest;
import io.camunda.zeebe.backup.s3.manifest.Manifest;
import io.camunda.zeebe.backup.s3.manifest.NoBackupManifest;
import io.camunda.zeebe.backup.s3.manifest.ValidBackupManifest;
import io.camunda.zeebe.backup.s3.util.AsyncAggregatingSubscriber;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.core.async.SdkPublisher;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.LegacyMd5Plugin;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * {@link BackupStore} for S3. Stores all backups in a given bucket.
 *
 * <p>All created object keys are prefixed by the {@link BackupIdentifier}, with the following
 * scheme: {@code basePath/partitionId/checkpointId/memberId}, where {@code memberId} is {@code
 * zone_nodeId} for zone-aware clusters or just {@code nodeId} for single-zone clusters.
 *
 * <p>Each backup contains:
 *
 * <ol>
 *   <li>A 'manifest' object, containing {@link Manifest} serialized as JSON, for example
 *       <pre>partitionId/checkpointId/nodeId/manifest.json</pre>
 *   <li>Objects for snapshot files, additionally prefixed with 'snapshot', for example
 *       <pre>partitionId/checkpointId/nodeId/snapshots/snapshot-file-1</pre>
 *   <li>Objects for segment files, additionally prefixed with 'segments', for example
 *       <pre>partitionId/checkpointId/nodeId/segments/segment-file-1</pre>
 * </ol>
 */
public final class S3BackupStore implements BackupStore {

  static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS);
  static final String SNAPSHOT_PREFIX = SNAPSHOT_FILESET_NAME + "/";
  static final String SEGMENTS_PREFIX = SEGMENTS_FILESET_NAME + "/";
  private static final Logger LOG = LoggerFactory.getLogger(S3BackupStore.class);
  private static final int SCAN_PARALLELISM = 16;
  private static final int HTTP_NOT_FOUND = 404;
  private static final int HTTP_PRECONDITION_FAILED = 412;
  private static final int LIST_PAGE_SIZE = 1000;
  private static final int MAX_DELETE_BATCH_SIZE = 1000;
  private final Pattern backupIdentifierPattern;
  private final Pattern legacyCheckpointPrefixPattern;
  private final S3BackupConfig config;
  private final S3AsyncClient client;
  private final FileSetManager fileSetManager;
  private final ReplicationAwaiter replicationAwaiter;
  private final Semaphore transferPermits;
  private final S3ObjectStore rawObjectStore;
  private final ObjectStore objectStore;
  private final AtomicBoolean streamingCompressionNoticeLogged = new AtomicBoolean();
  private final String basePath;

  S3BackupStore(final S3BackupConfig config) {
    this(config, buildClient(config));
  }

  S3BackupStore(final S3BackupConfig config, final S3AsyncClient client) {
    this(config, client, BackupReadRateLimiter.unlimited());
  }

  S3BackupStore(
      final S3BackupConfig config,
      final S3AsyncClient client,
      final BackupReadRateLimiter readRateLimiter) {
    this.config = config;
    this.client = client;
    // the object store and the file set manager transfer through the same client and connection
    // pool, so they share one bound on concurrent transfers
    transferPermits = FileSetManager.uploadPermits(config);
    fileSetManager = new FileSetManager(client, config, readRateLimiter, transferPermits);
    replicationAwaiter = ReplicationAwaiter.of(client, config);
    basePath = formatBasePath(config.basePath());
    rawObjectStore =
        new S3ObjectStore(
            client,
            config.bucketName(),
            basePath + STREAMING_DIRECTORY_NAME + "/",
            replicationAwaiter,
            readRateLimiter,
            config.apiCallTimeout());
    objectStore = ConcurrencyLimitingObjectStore.layer(transferPermits).wrap(rawObjectStore);
    final var quotedBasePath = Pattern.quote(basePath);
    final var identifierSuffix =
        "(?:manifests/)?(?<partitionId>\\d+)/(?<checkpointId>\\d+)/(?<memberId>(%s)).*"
            .formatted(MemberId.regexPattern());
    backupIdentifierPattern = Pattern.compile("^" + quotedBasePath + identifierSuffix);
    legacyCheckpointPrefixPattern =
        Pattern.compile("^" + quotedBasePath + "(?<partitionId>\\d+)/(?<checkpointId>\\d+)/$");
  }

  public static BackupStore of(final S3BackupConfig config) {
    return new S3BackupStore(config);
  }

  /**
   * @param readRateLimiter limits how fast the store reads the files of a backup from the local
   *     disk; pass the same limiter to all stores that read from the same disk
   */
  public static BackupStore of(
      final S3BackupConfig config, final BackupReadRateLimiter readRateLimiter) {
    return new S3BackupStore(config, buildClient(config), readRateLimiter);
  }

  /**
   * Returns the {@link ObjectStore} of the streaming backup log.
   *
   * <p>It shares its transfer permits with {@link FileSetManager}, each allowing at most one HTTP
   * connection. {@code openStream} and {@code openRange} hold a permit until the returned stream is
   * closed, so callers must close streams promptly and before issuing nested store operations;
   * otherwise permits run out and regular backups block.
   */
  @Override
  public ObjectStore objectStore() {
    logStreamingCompressionNoticeOnce();
    return objectStore;
  }

  /**
   * Like {@link #objectStore()}, with {@code innerLayer} applied between the transfer limiter and
   * the S3 store. The same permit rules apply: the transfer permits are shared with {@link
   * FileSetManager}, and streams opened by {@code openStream} and {@code openRange} hold one until
   * closed, so callers must close them promptly and before issuing nested store operations.
   */
  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    Objects.requireNonNull(innerLayer, "innerLayer");
    logStreamingCompressionNoticeOnce();
    return ConcurrencyLimitingObjectStore.layer(transferPermits)
        .wrap(innerLayer.wrap(rawObjectStore));
  }

  private void logStreamingCompressionNoticeOnce() {
    if (config.compressionAlgorithm().isPresent()
        && streamingCompressionNoticeLogged.compareAndSet(false, true)) {
      LOG.info(
          "S3 backup compression '{}' does not apply to streaming backup objects; they are stored"
              + " verbatim so that ranged reads see exact byte offsets",
          config.compressionAlgorithm().get());
    }
  }

  private Optional<BackupIdentifier> tryParseKeyAsId(final String key) {
    final var matcher = backupIdentifierPattern.matcher(key);
    if (matcher.matches()) {
      try {
        final var memberId = BrokerMemberId.from(matcher.group("memberId"));
        final var partitionId = Integer.parseInt(matcher.group("partitionId"));
        final var checkpointId = Long.parseLong(matcher.group("checkpointId"));
        return Optional.of(
            new BackupIdentifierImpl(
                memberId.nodeIdx(), memberId.zone(), partitionId, checkpointId));
      } catch (final IllegalArgumentException e) {
        LOG.warn("Tried interpreting key {} as a BackupIdentifier but failed", key, e);
      }
    }
    return Optional.empty();
  }

  /**
   * Tries to build the longest possible prefix based on the given wildcard for the legacy backup
   * structure. The legacy backup structure stores manifests and backup contents in the same path.
   * Backups created prior to 8.9 use this structure so this is purely for maintaining backwards
   * compatibility.
   *
   * <p>If the first component of prefix is not present in the wildcard, the prefix will be empty.
   * If the second component of the prefix is empty, the prefix will only contain the first prefix
   * component and so forth.
   *
   * <p>Using the resulting prefix to list objects does not guarantee that returned objects actually
   * match the wildcard, use {@link S3BackupStore#tryParseKeyAsId(String objectKey)} and {@link
   * BackupIdentifierWildcard#matches(BackupIdentifier id)} to ensure that the listed object
   * matches.
   */
  private String legacyWildcardPrefix(final BackupIdentifierWildcard wildcard) {
    return basePath + BackupIdentifierWildcard.asPrefix(wildcard);
  }

  /**
   * Tries to build the longest possible prefix based on the given wildcard. If the first component
   * of prefix is not present in the wildcard, the prefix will be empty. If the second component of
   * the prefix is empty, the prefix will only contain the first prefix component and so forth.
   *
   * <p>Using the resulting prefix to list objects does not guarantee that returned objects actually
   * match the wildcard, use {@link S3BackupStore#tryParseKeyAsId(String objectKey)} and {@link
   * BackupIdentifierWildcard#matches(BackupIdentifier id)} to ensure that the listed object
   * matches.
   */
  private String wildcardPrefix(final BackupIdentifierWildcard wildcard) {
    return manifestsPrefix(basePath, wildcard);
  }

  /** Backwards compatible object path for backups generated prior to 8.9 */
  public String legacyObjectPrefix(final BackupIdentifier id) {
    final var base = config.basePath();
    final var brokerId = id.brokerId().id();
    return base.map(s -> "%s/%s/%s/%s/".formatted(s, id.partitionId(), id.checkpointId(), brokerId))
        .orElseGet(() -> "%s/%s/%s/".formatted(id.partitionId(), id.checkpointId(), brokerId));
  }

  public String objectPrefix(final BackupIdentifier id, final Directory directory) {
    final var base = config.basePath();
    final var brokerId = id.brokerId().id();
    return base.map(
            s ->
                "%s/%s/%s/%s/%s/"
                    .formatted(s, directory.name, id.partitionId(), id.checkpointId(), brokerId))
        .orElseGet(
            () ->
                "%s/%s/%s/%s/"
                    .formatted(directory.name, id.partitionId(), id.checkpointId(), brokerId));
  }

  public static void validateConfig(final S3BackupConfig config) {
    if (config.bucketName() == null || config.bucketName().isEmpty()) {
      throw new IllegalArgumentException(
          "Configuration for S3 backup store is incomplete. bucketName must not be empty.");
    }
    if (config.region().isEmpty()) {
      LOG.debug(
          "No region configured for S3 backup store. Region will be determined from environment (see https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/region-selection.html#automatically-determine-the-aws-region-from-the-environment)");
    }
    if (config.endpoint().isEmpty()) {
      LOG.debug(
          "No endpoint configured for S3 backup store. Endpoint will be determined from the region");
    }
    if (config.credentials().isEmpty()) {
      LOG.debug(
          "Access credentials (accessKey, secretKey) not configured for S3 backup store. Credentials will be determined from environment (see https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials.html#credentials-chain)");
    }
    // Create a throw away client to verify if all configurations are available. This will throw an
    // exception, if any of the required configuration is not available.
    buildClient(config).close();
  }

  /**
   * Saves the backup and marks it as completed. When {@link S3BackupConfig#waitForReplication()} is
   * enabled, the returned future only completes once all objects of the backup were replicated by
   * the bucket's replication: the contents are replicated before the manifest is marked as
   * completed, so that the replica site never sees a completed manifest without its contents. Then
   * the completed manifest itself must be replicated. If replication fails or times out, the backup
   * is marked as failed like any other failed save.
   */
  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return createInProgressManifest(backup)
        .thenComposeAsync(
            status ->
                saveContents(backup)
                    .exceptionallyComposeAsync(
                        throwable ->
                            updateManifestObject(
                                    backup.id(), manifest -> manifest.asFailed(throwable))
                                // Mark the returned future as failed.
                                .thenCompose(ignore -> CompletableFuture.failedStage(throwable))))
        // Discard status, it's either COMPLETED or the future is completed exceptionally
        .thenApply(ignored -> null);
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return createInProgressManifest(backup)
        .<Void>thenApply(ignored -> null)
        .exceptionallyCompose(
            error -> {
              final var cause = error instanceof CompletionException ? error.getCause() : error;
              // creating the manifest fails with this exception only if a manifest already exists
              return CompletableFuture.failedFuture(
                  cause instanceof BackupInInvalidStateException
                      ? new ManifestAlreadyExistsException(backup.id(), cause)
                      : error);
            });
  }

  /**
   * Creates the {@code IN_PROGRESS} manifest with a write conditional on no manifest existing yet,
   * so concurrent or delayed creates, by {@link #save} or {@link #saveInProgress}, can neither both
   * succeed nor overwrite a manifest written after the read, for example one a new leader marked as
   * failed.
   */
  private CompletableFuture<ValidBackupManifest> createInProgressManifest(final Backup backup) {
    return readManifestObject(backup.id())
        .thenApply(manifest -> Manifest.expectNoBackup(manifest).asInProgress(backup))
        .thenComposeAsync(
            inProgress ->
                writeManifestObject(inProgress, request -> request.ifNoneMatch("*"))
                    .exceptionallyCompose(
                        error ->
                            CompletableFuture.failedFuture(
                                isPreconditionFailed(error)
                                    ? new BackupInInvalidStateException(
                                        "Manifest of backup %s was created concurrently; refusing to overwrite it"
                                            .formatted(backup.id()))
                                    : error)));
  }

  /**
   * Completes the {@code IN_PROGRESS} manifest with a write conditional on the ETag it was read
   * with, so a former leader cannot overwrite a manifest that a new leader marked as failed in the
   * meantime. If the completed manifest then fails to replicate, it is marked as failed with a
   * write conditional on the ETag of the completed manifest, so a manifest that was deleted or
   * replaced while replication was awaited is left as it is. If it replicates, the completion only
   * succeeds if the completed manifest is still in place, see {@link #expectStillInPlace}.
   */
  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return InProgressCompletion.withoutFiles(backup, () -> completeInProgressManifest(backup));
  }

  private CompletableFuture<Void> completeInProgressManifest(final Backup backup) {
    final var deadline = replicationAwaiter.deadline();
    return readVersionedManifest(backup.id())
        .thenComposeAsync(current -> completeIfUnchanged(current, backup))
        .thenComposeAsync(
            completed ->
                replicationAwaiter
                    .awaitReplication(List.of(manifestKey(completed.manifest())), deadline)
                    .exceptionallyComposeAsync(
                        throwable ->
                            failIfUnchanged(completed, throwable)
                                .thenCompose(ignore -> CompletableFuture.failedStage(throwable)))
                    .thenComposeAsync(ignored -> expectStillInPlace(completed)))
        .thenApply(ignored -> null);
  }

  /**
   * When {@link S3BackupConfig#waitForReplication()} is enabled, awaits the replication of the
   * backup's manifest, which must be {@code COMPLETED}, and fails like a completion would if it
   * does not replicate in time or is replaced while its replication is awaited, see {@link
   * #expectStillInPlace}. Unlike a completion, never marks the backup as failed.
   */
  @Override
  public CompletableFuture<Void> awaitManifestReplication(final BackupIdentifier id) {
    if (!config.waitForReplication()) {
      return CompletableFuture.completedFuture(null);
    }
    final var deadline = replicationAwaiter.deadline();
    return readVersionedManifest(id)
        .thenApply(current -> expectCompleted(id, current))
        .thenComposeAsync(
            completed ->
                replicationAwaiter
                    .awaitReplication(List.of(manifestKey(completed.manifest())), deadline)
                    .thenComposeAsync(ignored -> expectStillInPlace(completed)));
  }

  private static WrittenManifest<CompletedBackupManifest> expectCompleted(
      final BackupIdentifier id, final VersionedManifest current) {
    if (!(current.manifest() instanceof final CompletedBackupManifest completed)) {
      throw new BackupInInvalidStateException(
          "Expected manifest of backup %s to be COMPLETED to await its replication, but it is %s"
              .formatted(id, current.manifest().statusCode()));
    }
    return new WrittenManifest<>(completed, current.eTag());
  }

  /**
   * Fails unless {@code completed} is still the manifest of its backup, as identified by its ETag.
   * The bucket reports the replication status of whichever manifest is current, so a manifest that
   * replaced the completed one while its replication was awaited, for example one marked as failed
   * or deleted, may have been the one that replicated.
   */
  private CompletableFuture<Void> expectStillInPlace(
      final WrittenManifest<CompletedBackupManifest> completed) {
    if (!config.waitForReplication()) {
      return CompletableFuture.completedFuture(null);
    }
    final var id = completed.manifest().id();
    return readVersionedManifest(id)
        .thenAccept(
            current -> {
              final var eTag = completed.eTag();
              if (current.manifest().statusCode() != BackupStatusCode.COMPLETED
                  || (eTag != null && !eTag.equals(current.eTag()))) {
                throw new BackupInInvalidStateException(
                    "Manifest of backup %s changed to %s while awaiting its replication"
                        .formatted(id, current.manifest().statusCode()));
              }
            });
  }

  /**
   * Marks {@code completed} as failed only while it is still the manifest that was written, as
   * identified by its ETag. Never fails: the caller reports {@code failure}, and a manifest that
   * was deleted or replaced in the meantime must not be turned into a failed one.
   */
  private CompletableFuture<Void> failIfUnchanged(
      final WrittenManifest<CompletedBackupManifest> completed, final Throwable failure) {
    final var id = completed.manifest().id();
    final var eTag = completed.eTag();
    if (eTag == null) {
      LOG.atWarn()
          .addKeyValue("backup", id)
          .setMessage("Cannot mark backup as failed: completed manifest has no ETag to fence it")
          .log();
      return CompletableFuture.completedFuture(null);
    }
    return putManifestObject(completed.manifest().asFailed(failure), r -> r.ifMatch(eTag))
        .handle(
            (ignored, error) -> {
              if (error == null) {
                return null;
              }
              if (isPreconditionFailed(error) || isNotFound(error)) {
                LOG.atDebug()
                    .addKeyValue("backup", id)
                    .setMessage("Manifest changed while awaiting replication, leaving it as it is")
                    .log();
              } else {
                LOG.atWarn()
                    .addKeyValue("backup", id)
                    .setCause(error)
                    .setMessage("Failed to mark backup as failed after its replication failed")
                    .log();
              }
              return null;
            });
  }

  private CompletableFuture<ValidBackupManifest> saveContents(final Backup backup) {
    return uploadContents(backup)
        .thenComposeAsync(
            contents -> {
              final var deadline = replicationAwaiter.deadline();
              return replicationAwaiter
                  .awaitReplication(contents.objectKeys(), deadline)
                  .thenComposeAsync(ignored -> markCompleted(contents))
                  .thenComposeAsync(
                      completed ->
                          replicationAwaiter
                              .awaitReplication(List.of(manifestKey(completed)), deadline)
                              .thenApply(ignored -> completed));
            });
  }

  private CompletableFuture<UploadedContents> uploadContents(final Backup backup) {
    final var snapshot = saveSnapshotFiles(backup);
    final var segments = saveSegmentFiles(backup);
    return snapshot.thenCombine(
        segments,
        (snapshotFiles, segmentFiles) ->
            new UploadedContents(
                backup.id(),
                derivePath(backup.descriptor(), backup.id(), Directory.CONTENTS),
                snapshotFiles,
                segmentFiles));
  }

  private CompletableFuture<ValidBackupManifest> markCompleted(final UploadedContents contents) {
    return updateManifestObject(
        contents.id(),
        Manifest::expectInProgress,
        inProgress -> inProgress.asCompleted(contents.snapshotFiles(), contents.segmentFiles()));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return readStatus(id);
  }

  /**
   * @implNote Even if S3 is unavailable, the returned future may complete successfully.
   */
  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    LOG.atTrace()
        .addKeyValue("pattern", wildcard)
        .addKeyValue("options", options)
        .setMessage("Listing backups")
        .log();
    return listManifestKeys(wildcard)
        .thenCompose(
            keys -> {
              final var candidates =
                  new ListOptions(options.order(), options.startExclusive(), OptionalInt.empty())
                      .selectCheckpointIds(keys.checkpointIds());
              return readPage(
                  wildcard,
                  keys,
                  candidates,
                  options.limit().orElse(candidates.size()),
                  new ArrayList<>());
            })
        .thenApply(statuses -> options.select(statuses, BackupStatus::id));
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return readManifestObject(id)
        .thenApply(
            manifest -> {
              if (manifest.statusCode() != BackupStatusCode.DELETED
                  && manifest.statusCode() != BackupStatusCode.DOES_NOT_EXIST) {
                throw new BackupInInvalidStateException(
                    "Cannot delete Backup with id '%s', must be marked as deleted."
                        .formatted(id.toString()));
              } else {
                return manifest;
              }
            })
        .thenComposeAsync(
            manifest ->
                listObjects(manifest, Directory.CONTENTS)
                    .thenComposeAsync(this::deleteBackupObjects)
                    .thenComposeAsync(
                        ignored ->
                            listObjects(manifest, Directory.MANIFESTS)
                                .thenComposeAsync(this::deleteBackupObjects)));
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return readManifestObject(id)
        .thenApply(Manifest::expectCompleted)
        .thenComposeAsync(
            manifest -> {
              final var backupContentsPrefix =
                  derivePath(manifest.descriptor(), manifest.id(), Directory.CONTENTS);

              return fileSetManager
                  .restore(
                      backupContentsPrefix + SEGMENTS_PREFIX, manifest.segmentFiles(), targetFolder)
                  .thenCombineAsync(
                      fileSetManager.restore(
                          backupContentsPrefix + SNAPSHOT_PREFIX,
                          manifest.snapshotFiles(),
                          targetFolder),
                      (segments, snapshot) ->
                          new BackupImpl(id, manifest.descriptor(), snapshot, segments));
            });
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return updateManifestObject(id, manifest -> manifest.asFailed(failureReason))
        .thenApply(Manifest::statusCode);
  }

  /**
   * Reads the stored manifest rather than the status reported to readers, which reports a completed
   * manifest that is still replicating as {@code IN_PROGRESS}, and marks it as failed with a write
   * conditional on the ETag it was read with, so a manifest completed, failed, or deleted in the
   * meantime is left as it is.
   */
  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return readVersionedManifest(id)
        .thenComposeAsync(current -> failIfInProgress(id, current, failureReason));
  }

  /**
   * Marks the manifest read as {@code current} as failed if it is {@code IN_PROGRESS} and still has
   * the ETag it was read with; a no-op otherwise.
   */
  CompletableFuture<Void> failIfInProgress(
      final BackupIdentifier id, final VersionedManifest current, final String failureReason) {
    if (!(current.manifest() instanceof final InProgressBackupManifest inProgress)) {
      return CompletableFuture.completedFuture(null);
    }
    final var eTag = current.eTag();
    if (eTag == null) {
      return CompletableFuture.failedFuture(
          new BackupInInvalidStateException(
              "Cannot mark backup %s as failed: manifest has no ETag to fence concurrent updates"
                  .formatted(id)));
    }
    return putManifestObject(inProgress.asFailed(failureReason), r -> r.ifMatch(eTag))
        .<Void>thenApply(response -> null)
        .exceptionallyCompose(
            error -> {
              if (isPreconditionFailed(error) || isNotFound(error)) {
                LOG.atDebug()
                    .addKeyValue("backup", id)
                    .setMessage("Manifest changed after it was read as IN_PROGRESS, leaving it")
                    .log();
                return CompletableFuture.completedFuture(null);
              }
              return CompletableFuture.failedFuture(error);
            });
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return readManifestObject(id)
        .thenCompose(
            manifest -> {
              if (manifest instanceof final ValidBackupManifest validManifest) {
                return updateManifestObject(id, m -> validManifest.asDeleted())
                    .thenApply(Manifest::statusCode);
              }
              return CompletableFuture.completedFuture(manifest.statusCode());
            });
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    final var key = backupMetadataKey(partitionId);
    return client
        .putObject(
            req -> req.bucket(config.bucketName()).key(key), AsyncRequestBody.fromBytes(content))
        .thenApply(resp -> null);
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    final var key = backupMetadataKey(partitionId);
    return client
        .getObject(
            req -> req.bucket(config.bucketName()).key(key), AsyncResponseTransformer.toBytes())
        .thenApply(response -> Optional.of(response.asByteArray()))
        .exceptionally(
            throwable -> {
              if (throwable.getCause() instanceof NoSuchKeyException) {
                return Optional.empty();
              }
              throw new RuntimeException(throwable);
            });
  }

  @Override
  public CompletableFuture<Void> closeAsync() {
    return CompletableFuture.runAsync(
        () -> {
          fileSetManager.close();
          rawObjectStore.close();
          client.close();
        });
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return client
        .headBucket(HeadBucketRequest.builder().bucket(config.bucketName()).build())
        .whenCompleteAsync(
            (final HeadBucketResponse ignore, @Nullable final Throwable err) -> {
              if (err != null) {
                throw new ConfigurationException("Failed to connect to S3", err);
              }
            })
        .thenApply(ignore -> null);
  }

  private String backupMetadataKey(final int partitionId) {
    return metadataPath(basePath, partitionId);
  }

  private CompletableFuture<List<ObjectIdentifier>> listObjects(
      final Manifest manifest, final Directory directory) {

    if (manifest instanceof final ValidBackupManifest validManifest
        && validManifest.backupDescriptor().isPresent()) {
      return listObjectsBasedOnDescriptor(
          validManifest.backupDescriptor().get(), manifest.id(), directory);
    }
    return listObjectsBasedOnId(manifest, directory);
  }

  private CompletableFuture<List<ObjectIdentifier>> listObjectsBasedOnDescriptor(
      final BackupDescriptor descriptor, final BackupIdentifier id, final Directory directory) {
    final var prefix = derivePath(descriptor, id, directory);
    return listBackupObjects(prefix);
  }

  private CompletableFuture<List<ObjectIdentifier>> listObjectsBasedOnId(
      final Manifest manifest, final Directory directory) {
    final var legacyPrefix = legacyObjectPrefix(manifest.id());
    final var prefix = objectPrefix(manifest.id(), directory);
    return listBackupObjects(prefix)
        .thenCombine(
            listBackupObjects(legacyPrefix),
            (objects, legacyObjects) -> {
              final var allObjects = new HashSet<>(objects);
              allObjects.addAll(legacyObjects);
              return allObjects.stream().toList();
            });
  }

  private CompletableFuture<List<ObjectIdentifier>> listBackupObjects(final String prefix) {
    final var aggregator = new AsyncAggregatingSubscriber<ObjectIdentifier>(SCAN_PARALLELISM);
    client
        .listObjectsV2Paginator(req -> req.bucket(config.bucketName()).prefix(prefix))
        .contents()
        .map(s3Object -> ObjectIdentifier.builder().key(s3Object.key()).build())
        .map(CompletableFuture::completedFuture)
        .subscribe(aggregator);
    return aggregator.result().thenApply(List::copyOf);
  }

  private CompletableFuture<Void> deleteBackupObjects(
      final Collection<ObjectIdentifier> objectIdentifiers) {
    LOG.atTrace()
        .addKeyValue("objects", objectIdentifiers::size)
        .setMessage("Deleting objects")
        .log();
    if (objectIdentifiers.isEmpty()) {
      // Nothing to delete, which we must handle because the delete request would be invalid
      return CompletableFuture.completedFuture(null);
    }
    final var list = List.copyOf(objectIdentifiers);
    final int size = list.size();
    CompletableFuture<Void> result = CompletableFuture.completedFuture(null);
    for (int i = 0; i < size; i += MAX_DELETE_BATCH_SIZE) {
      final var batch = list.subList(i, Math.min(i + MAX_DELETE_BATCH_SIZE, size));
      result = result.thenComposeAsync(ignored -> deleteBatch(batch));
    }
    return result;
  }

  private CompletableFuture<Void> deleteBatch(final List<ObjectIdentifier> batch) {
    return client
        .deleteObjects(
            req ->
                req.bucket(config.bucketName()).delete(delete -> delete.objects(batch).quiet(true)))
        .thenApplyAsync(
            response -> {
              if (!response.errors().isEmpty()) {
                LOG.atError()
                    .addKeyValue("errors", response.errors())
                    .setMessage("Failed to delete some backup objects")
                    .log();
                throw new BackupDeletionIncomplete(
                    "Not all objects belonging to the backup were deleted successfully: "
                        + response.errors());
              }
              return null;
            });
  }

  /**
   * Enumerates the manifest keys matching the wildcard without reading any manifest. Keys of the
   * current layout parse to complete identifiers. Legacy backups store their contents next to the
   * manifest, so listing them by key would walk every content object of every legacy backup; when
   * the wildcard names a partition they are enumerated by checkpoint id with a delimiter listing
   * instead, and the member copies of a checkpoint are resolved only once it is selected.
   */
  private CompletableFuture<ManifestKeys> listManifestKeys(
      final BackupIdentifierWildcard wildcard) {
    final Set<BackupIdentifier> identifiers = ConcurrentHashMap.newKeySet();
    final Set<Long> legacyCheckpointIds = ConcurrentHashMap.newKeySet();
    final var manifestPathPattern = manifestPathPattern(basePath, wildcard);
    final var current =
        forEachPage(
            wildcardPrefix(wildcard),
            Optional.empty(),
            page ->
                collectManifestIdentifiers(
                    page,
                    wildcard,
                    key -> parseManifestKey(manifestPathPattern, key),
                    identifiers));
    final CompletableFuture<Void> legacy;
    if (wildcard.partitionId().isPresent()) {
      legacy =
          forEachPage(
              legacyCheckpointPrefix(wildcard),
              Optional.of("/"),
              page ->
                  page.commonPrefixes().stream()
                      .map(CommonPrefix::prefix)
                      .map(this::tryParseLegacyCheckpointId)
                      .flatMap(Optional::stream)
                      .filter(wildcard.checkpointPattern()::matches)
                      .forEach(legacyCheckpointIds::add));
    } else {
      // Without a partition the legacy prefix spans the whole bucket, there is no cheaper walk
      legacy =
          forEachPage(
              legacyWildcardPrefix(wildcard),
              Optional.empty(),
              page ->
                  collectManifestIdentifiers(page, wildcard, this::tryParseKeyAsId, identifiers));
    }
    return current.thenCombine(
        legacy,
        (ignoredCurrent, ignoredLegacy) ->
            new ManifestKeys(
                identifiers.stream()
                    .collect(
                        Collectors.groupingBy(BackupIdentifier::checkpointId, Collectors.toSet())),
                legacyCheckpointIds));
  }

  private void collectManifestIdentifiers(
      final ListObjectsV2Response page,
      final BackupIdentifierWildcard wildcard,
      final Function<String, Optional<BackupIdentifier>> parseKey,
      final Set<BackupIdentifier> identifiers) {
    page.contents().stream()
        .map(S3Object::key)
        .filter(key -> key.endsWith(MANIFEST_OBJECT_NAME))
        .map(parseKey)
        .flatMap(Optional::stream)
        .filter(wildcard::matches)
        .forEach(identifiers::add);
  }

  private Optional<BackupIdentifier> parseManifestKey(final Pattern pattern, final String key) {
    final var matcher = pattern.matcher(key);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    final var id = parseManifestPath(matcher);
    if (id.isEmpty()) {
      LOG.warn("Tried interpreting key {} as a BackupIdentifier but failed", key);
    }
    return id;
  }

  private CompletableFuture<List<BackupStatus>> readPage(
      final BackupIdentifierWildcard wildcard,
      final ManifestKeys keys,
      final List<Long> candidates,
      final int remaining,
      final List<BackupStatus> statuses) {
    if (remaining == 0 || candidates.isEmpty()) {
      return CompletableFuture.completedFuture(List.copyOf(statuses));
    }
    final var selected = candidates.subList(0, Math.min(remaining, candidates.size()));
    return resolveIdentifiers(wildcard, keys, selected)
        .thenCompose(this::readStatuses)
        .thenCompose(
            read -> {
              final var existing =
                  read.stream()
                      .filter(status -> status.statusCode() != BackupStatusCode.DOES_NOT_EXIST)
                      .toList();
              statuses.addAll(existing);
              // Legacy prefixes may have no matching broker or only content left after deletion.
              // Count existing checkpoints, not candidates or individual broker copies.
              final var found =
                  existing.stream()
                      .map(status -> status.id().checkpointId())
                      .collect(Collectors.toSet())
                      .size();
              return readPage(
                  wildcard,
                  keys,
                  candidates.subList(selected.size(), candidates.size()),
                  remaining - found,
                  statuses);
            });
  }

  /** Resolves only the selected checkpoints to the identifiers of all their matching copies. */
  private CompletableFuture<List<BackupIdentifier>> resolveIdentifiers(
      final BackupIdentifierWildcard wildcard, final ManifestKeys keys, final List<Long> selected) {
    final var selectedLegacy =
        selected.stream().filter(keys.legacyCheckpointIds()::contains).toList();
    final var legacyMembers =
        new AsyncAggregatingSubscriber<Set<BackupIdentifier>>(SCAN_PARALLELISM);
    SdkPublisher.fromIterable(selectedLegacy)
        .map(checkpointId -> listLegacyMembers(wildcard, checkpointId))
        .subscribe(legacyMembers);
    return legacyMembers
        .result()
        .thenApply(
            members -> {
              final var byCheckpointId = new HashMap<Long, Set<BackupIdentifier>>();
              Stream.concat(
                      selected.stream()
                          .flatMap(
                              checkpointId ->
                                  keys
                                      .identifiersByCheckpointId()
                                      .getOrDefault(checkpointId, Set.of())
                                      .stream()),
                      members.stream().flatMap(Set::stream))
                  .forEach(
                      id ->
                          byCheckpointId
                              .computeIfAbsent(id.checkpointId(), ignored -> new LinkedHashSet<>())
                              .add(id));
              return selected.stream()
                  .flatMap(
                      checkpointId -> byCheckpointId.getOrDefault(checkpointId, Set.of()).stream())
                  .toList();
            });
  }

  private CompletableFuture<Set<BackupIdentifier>> listLegacyMembers(
      final BackupIdentifierWildcard wildcard, final long checkpointId) {
    final var prefix = basePath + wildcard.partitionId().orElseThrow() + "/" + checkpointId + "/";
    final Set<BackupIdentifier> members = ConcurrentHashMap.newKeySet();
    return forEachPage(
            prefix,
            Optional.of("/"),
            page ->
                page.commonPrefixes().stream()
                    .map(CommonPrefix::prefix)
                    .map(this::tryParseKeyAsId)
                    .flatMap(Optional::stream)
                    .filter(wildcard::matches)
                    .forEach(members::add))
        .thenApply(ignored -> members);
  }

  private CompletableFuture<List<BackupStatus>> readStatuses(final List<BackupIdentifier> ids) {
    final var statuses = new AsyncAggregatingSubscriber<BackupStatus>(SCAN_PARALLELISM);
    SdkPublisher.fromIterable(ids).map(this::readStatus).subscribe(statuses);
    return statuses.result().thenApply(List::copyOf);
  }

  /** Requests the pages of a listing one after another and hands each page to the consumer. */
  private CompletableFuture<Void> forEachPage(
      final String prefix,
      final Optional<String> delimiter,
      final Consumer<ListObjectsV2Response> onPage) {
    return forEachPage(prefix, delimiter, Optional.empty(), onPage);
  }

  private CompletableFuture<Void> forEachPage(
      final String prefix,
      final Optional<String> delimiter,
      final Optional<String> continuationToken,
      final Consumer<ListObjectsV2Response> onPage) {
    return client
        .listObjectsV2(
            request -> {
              request.bucket(config.bucketName()).prefix(prefix).maxKeys(LIST_PAGE_SIZE);
              delimiter.ifPresent(request::delimiter);
              continuationToken.ifPresent(request::continuationToken);
            })
        .thenCompose(
            response -> {
              onPage.accept(response);
              final var next = Optional.ofNullable(response.nextContinuationToken());
              if (next.isEmpty()) {
                return CompletableFuture.<Void>completedFuture(null);
              }
              return forEachPage(prefix, delimiter, next, onPage);
            });
  }

  /**
   * Prefix under which a delimiter listing yields one common prefix per legacy checkpoint of the
   * wildcard's partition, narrowed by the checkpoint pattern where it has a prefix.
   */
  private String legacyCheckpointPrefix(final BackupIdentifierWildcard wildcard) {
    return basePath
        + wildcard.partitionId().orElseThrow()
        + "/"
        + wildcard.checkpointPattern().prefix();
  }

  private Optional<Long> tryParseLegacyCheckpointId(final String commonPrefix) {
    final var matcher = legacyCheckpointPrefixPattern.matcher(commonPrefix);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Long.parseLong(matcher.group("checkpointId")));
    } catch (final NumberFormatException e) {
      LOG.warn("Tried interpreting prefix {} as a legacy checkpoint but failed", commonPrefix, e);
      return Optional.empty();
    }
  }

  private CompletableFuture<ResponseBytes<GetObjectResponse>> findManifestForBackup(
      final BackupIdentifier id) {
    LOG.atTrace().addKeyValue("backup", id).setMessage("Finding manifest").log();
    return client
        .getObject(
            req ->
                req.bucket(config.bucketName())
                    .key(objectPrefix(id, Directory.MANIFESTS) + MANIFEST_OBJECT_NAME),
            AsyncResponseTransformer.toBytes())
        .exceptionallyCompose(
            throwable -> {
              if (throwable.getCause() instanceof NoSuchKeyException) {
                LOG.debug("Manifest not found for backup {}, trying legacy path", id);
                return client.getObject(
                    req ->
                        req.bucket(config.bucketName())
                            .key(legacyObjectPrefix(id) + MANIFEST_OBJECT_NAME),
                    AsyncResponseTransformer.toBytes());
              }
              return CompletableFuture.failedFuture(throwable);
            });
  }

  CompletableFuture<Manifest> readManifestObject(final BackupIdentifier id) {
    return readManifest(id, (manifest, response) -> manifest);
  }

  /** Reads the manifest together with the ETag that conditional updates must match. */
  CompletableFuture<VersionedManifest> readVersionedManifest(final BackupIdentifier id) {
    return readManifest(
        id,
        (manifest, response) ->
            new VersionedManifest(manifest, response.map(GetObjectResponse::eTag).orElse(null)));
  }

  /**
   * Writes {@code backup}'s finalized descriptor into the manifest read as {@code current}, failing
   * with {@link BackupInInvalidStateException} if it is no longer {@code IN_PROGRESS} or was
   * modified since it was read.
   */
  CompletableFuture<WrittenManifest<CompletedBackupManifest>> completeIfUnchanged(
      final VersionedManifest current, final Backup backup) {
    final var inProgress = Manifest.expectInProgress(current.manifest());
    final var eTag = current.eTag();
    if (eTag == null) {
      return CompletableFuture.failedFuture(
          new BackupInInvalidStateException(
              "Cannot complete backup %s: manifest has no ETag to fence concurrent updates"
                  .formatted(backup.id())));
    }
    final var completed =
        inProgress.asCompleted(
            io.camunda.zeebe.backup.common.BackupDescriptorImpl.from(backup.descriptor()),
            FileSet.withoutMetadata(backup.snapshot().names()),
            FileSet.withoutMetadata(backup.segments().names()));
    return putManifestObject(completed, request -> request.ifMatch(eTag))
        .thenApply(response -> new WrittenManifest<>(completed, response.eTag()))
        .exceptionallyCompose(
            error -> {
              if (isPreconditionFailed(error) || isNotFound(error)) {
                return CompletableFuture.failedFuture(
                    new BackupInInvalidStateException(
                        "Manifest of backup %s changed or was deleted after it was read as IN_PROGRESS; refusing stale completion"
                            .formatted(backup.id())));
              }
              return CompletableFuture.failedFuture(error);
            });
  }

  private static boolean isPreconditionFailed(final Throwable error) {
    return hasStatusCode(error, HTTP_PRECONDITION_FAILED);
  }

  private static boolean isNotFound(final Throwable error) {
    return hasStatusCode(error, HTTP_NOT_FOUND);
  }

  private static boolean hasStatusCode(final Throwable error, final int statusCode) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof final S3Exception s3Exception
          && s3Exception.statusCode() == statusCode) {
        return true;
      }
    }
    return false;
  }

  /**
   * Reads the status of a backup as reported to readers. The bucket returns the manifest's
   * replication status on the same request, so taking replication into account costs nothing extra.
   */
  CompletableFuture<BackupStatus> readStatus(final BackupIdentifier id) {
    return readManifest(
        id,
        (manifest, response) ->
            replicationAwaiter.reportedStatus(
                manifest.toStatus(), response.map(GetObjectResponse::replicationStatus)));
  }

  private <T> CompletableFuture<T> readManifest(
      final BackupIdentifier id,
      final BiFunction<Manifest, Optional<GetObjectResponse>, T> mapper) {
    return findManifestForBackup(id)
        .thenApply(
            response -> {
              try {
                LOG.atTrace().addKeyValue("backup", id).setMessage("Reading manifest").log();
                final var manifest =
                    (Manifest)
                        MAPPER.readValue(response.asInputStream(), ValidBackupManifest.class);
                final var getResponse = response.response();
                return mapper.apply(manifest, Optional.ofNullable(getResponse));
              } catch (final IOException e) {
                LOG.atError()
                    .addKeyValue("backup", id)
                    .setCause(e)
                    .setMessage("Failed to parse manifest object")
                    .log();
                throw new ManifestParseException(
                    "Failed to read manifest object: %s".formatted(response.asUtf8String()), e);
              }
            })
        .exceptionally(
            throwable -> {
              // throwable is a `CompletionException`, `getCause` to handle the underlying exception
              if (throwable.getCause() instanceof NoSuchKeyException) {
                LOG.atTrace().addKeyValue("backup", id).setMessage("Found no manifest").log();
                return mapper.apply(
                    new NoBackupManifest(BackupIdentifierImpl.from(id)), Optional.empty());
              } else if (throwable.getCause() instanceof final S3BackupStoreException e) {
                LOG.atError()
                    .addKeyValue("backup", id)
                    .setCause(e)
                    .setMessage("Failed to read manifest")
                    .log();
                // Exception was already wrapped, no need to re-wrap
                throw e;
              } else {
                LOG.atError()
                    .addKeyValue("backup", id)
                    .setCause(throwable)
                    .setMessage("Failed to read manifest")
                    .log();
                throw new BackupReadException(
                    "Failed to read manifest of %s".formatted(id), throwable);
              }
            });
  }

  <T> CompletableFuture<ValidBackupManifest> updateManifestObject(
      final BackupIdentifier id,
      final Function<Manifest, T> typeExpectation,
      final Function<T, ValidBackupManifest> update) {
    return updateManifestObject(id, manifest -> update.apply(typeExpectation.apply(manifest)));
  }

  CompletableFuture<ValidBackupManifest> updateManifestObject(
      final BackupIdentifier id, final Function<Manifest, ValidBackupManifest> update) {
    return readManifestObject(id).thenApply(update).thenComposeAsync(this::writeManifestObject);
  }

  CompletableFuture<ValidBackupManifest> writeManifestObject(final ValidBackupManifest manifest) {
    return writeManifestObject(manifest, request -> {});
  }

  /** Writes {@code manifest} with the given conditional-write {@code precondition}. */
  private CompletableFuture<ValidBackupManifest> writeManifestObject(
      final ValidBackupManifest manifest, final Consumer<PutObjectRequest.Builder> precondition) {
    return putManifestObject(manifest, precondition).thenApply(response -> manifest);
  }

  private CompletableFuture<PutObjectResponse> putManifestObject(
      final ValidBackupManifest manifest, final Consumer<PutObjectRequest.Builder> precondition) {
    LOG.atTrace()
        .addKeyValue("backup", manifest.id())
        .addKeyValue("status", manifest.statusCode())
        .setMessage("Updating manifest")
        .log();
    final AsyncRequestBody body;
    try {
      body = AsyncRequestBody.fromBytes(MAPPER.writeValueAsBytes(manifest));
    } catch (final JsonProcessingException e) {
      return CompletableFuture.failedFuture(e);
    }

    return client.putObject(
        request -> {
          request.bucket(config.bucketName()).key(manifestKey(manifest));
          precondition.accept(request);
        },
        body);
  }

  private String manifestKey(final ValidBackupManifest manifest) {
    return manifest
            .backupDescriptor()
            .map(descriptor -> derivePath(descriptor, manifest.id(), Directory.MANIFESTS))
            .orElseGet(() -> objectPrefix(manifest.id(), Directory.MANIFESTS))
        + MANIFEST_OBJECT_NAME;
  }

  private CompletableFuture<FileSet> saveSnapshotFiles(final Backup backup) {
    LOG.atTrace().addKeyValue("backup", backup.id()).setMessage("Saving snapshot files").log();
    final var prefix =
        derivePath(backup.descriptor(), backup.id(), Directory.CONTENTS) + SNAPSHOT_PREFIX;
    return fileSetManager.save(prefix, backup.snapshot());
  }

  private CompletableFuture<FileSet> saveSegmentFiles(final Backup backup) {
    LOG.atTrace().addKeyValue("backup", backup.id()).setMessage("Saving segment files").log();
    final var prefix =
        derivePath(backup.descriptor(), backup.id(), Directory.CONTENTS) + SEGMENTS_PREFIX;
    return fileSetManager.save(prefix, backup.segments());
  }

  public String derivePath(
      final BackupDescriptor descriptor, final BackupIdentifier id, final Directory directory) {
    return isLegacyBackup(descriptor) ? legacyObjectPrefix(id) : objectPrefix(id, directory);
  }

  private boolean isLegacyBackup(final BackupDescriptor descriptor) {
    final var brokerVersion =
        SemanticVersion.parse(descriptor.brokerVersion())
            .orElseThrow(
                () ->
                    new ManifestParseException(
                        "Invalid broker version format in manifest: " + descriptor.brokerVersion(),
                        null));
    return brokerVersion.major() == 8 && brokerVersion.minor() <= 8;
  }

  public static S3AsyncClient buildClient(final S3BackupConfig config) {
    final var builder = S3AsyncClient.builder();

    // Enable auto-tuning of various parameters based on the environment
    builder.defaultsMode(config.defaultsMode().toSdk());

    // Enable legacy MD5 plugin if configured, as it is required for compatibility with S3
    // compatible storage systems that expect MD5 checksums in the request.
    if (config.supportLegacyMd5()) {
      builder.addPlugin(LegacyMd5Plugin.create());
    }

    final var httpClientBuilder =
        NettyNioAsyncHttpClient.builder()
            .maxConcurrency(config.maxConcurrentConnections())
            // We'd rather wait longer for a connection than have a failed backup. This helps in
            // smoothing out spikes when taking a backup.
            .connectionAcquisitionTimeout(config.connectionAcquisitionTimeout());
    config.readTimeout().ifPresent(httpClientBuilder::readTimeout);
    config.writeTimeout().ifPresent(httpClientBuilder::writeTimeout);
    builder.httpClient(httpClientBuilder.build());

    builder.overrideConfiguration(
        cfg -> {
          cfg.retryStrategy(RetryMode.ADAPTIVE_V2);
          config.apiCallTimeout().ifPresent(cfg::apiCallTimeout);
          config
              .ssecKey()
              .ifPresent(key -> cfg.addExecutionInterceptor(new SseCKeyInterceptor(key)));
        });
    builder.forcePathStyle(config.forcePathStyleAccess());
    config.endpoint().ifPresent(endpoint -> builder.endpointOverride(URI.create(endpoint)));
    config.region().ifPresent(region -> builder.region(Region.of(region)));
    config
        .credentials()
        .ifPresent(
            credentials ->
                builder.credentialsProvider(
                    StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(
                            credentials.accessKey(), credentials.secretKey()))));
    return builder.build();
  }

  /**
   * Manifest keys matching a wildcard: complete identifiers from the current layout, and legacy
   * backups by checkpoint id only, whose member copies are resolved once they are selected.
   */
  private record ManifestKeys(
      Map<Long, Set<BackupIdentifier>> identifiersByCheckpointId, Set<Long> legacyCheckpointIds) {
    Set<Long> checkpointIds() {
      final var checkpointIds = new HashSet<>(legacyCheckpointIds);
      checkpointIds.addAll(identifiersByCheckpointId.keySet());
      return checkpointIds;
    }
  }

  /** The uploaded contents of a backup, before its manifest is marked as completed. */
  private record UploadedContents(
      BackupIdentifier id, String contentsPrefix, FileSet snapshotFiles, FileSet segmentFiles) {
    List<String> objectKeys() {
      return Stream.concat(
              FileSetManager.objectKeys(contentsPrefix + SNAPSHOT_PREFIX, snapshotFiles),
              FileSetManager.objectKeys(contentsPrefix + SEGMENTS_PREFIX, segmentFiles))
          .toList();
    }
  }

  public enum Directory {
    MANIFESTS(MANIFESTS_DIRECTORY_NAME),
    CONTENTS(CONTENTS_DIRECTORY_NAME);

    private final String name;

    Directory(final String name) {
      this.name = name;
    }
  }

  /** A manifest and the ETag of the object it was read from, if it exists. */
  record VersionedManifest(Manifest manifest, @Nullable String eTag) {}

  /** A manifest as written, with the ETag the bucket returned for the write. */
  record WrittenManifest<T extends ValidBackupManifest>(T manifest, @Nullable String eTag) {}
}

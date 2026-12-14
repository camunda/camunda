/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** A store where the backup is stored * */
public interface BackupStore {

  /**
   * Dedicated top-level subdirectory under a backup store's configured base path where {@link
   * #objectStore()} stores raw streaming-backup objects, isolated from {@code contents/}, {@code
   * manifests/}, and {@code metadata/}.
   */
  String STREAMING_DIRECTORY_NAME = "streaming";

  /** Saves the backup to the backup storage. */
  CompletableFuture<Void> save(Backup backup);

  /**
   * Persists an initial {@link BackupStatusCode#IN_PROGRESS} manifest for a backup whose contents
   * or external references are prepared asynchronously before completion. Fails with {@link
   * ManifestAlreadyExistsException} if a manifest already exists for {@code backup.id()}, and with
   * any other exception if it is unknown whether the manifest was written.
   *
   * <p>If the manifest is written but the response is lost, retrying fails with {@link
   * ManifestAlreadyExistsException}, so callers must re-read the manifest with {@link
   * #getStatus(BackupIdentifier)} to tell a lost response apart from a real conflict.
   *
   * <p>Fails with {@link UnsupportedOperationException} unless the store implements it, so a store
   * without fenced manifest writes is never mistaken for one that persisted the manifest.
   */
  default CompletableFuture<Void> saveInProgress(final Backup backup) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException(
            getClass().getName() + " does not support in-progress backup manifests"));
  }

  /**
   * Transitions an existing {@link BackupStatusCode#IN_PROGRESS} manifest to {@link
   * BackupStatusCode#COMPLETED} using {@code backup}'s finalized descriptor. Fails if the manifest
   * does not exist or is no longer {@code IN_PROGRESS}, and with {@link IllegalArgumentException}
   * if {@code backup} carries snapshot or segment files: completing only writes the manifest, so it
   * must never publish files that were not uploaded.
   *
   * <p>Fails with {@link UnsupportedOperationException} unless the store implements it, so a
   * completion is never downgraded to an unfenced {@link #save(Backup)}.
   */
  default CompletableFuture<Void> completeInProgress(final Backup backup) {
    return CompletableFuture.failedFuture(
        new UnsupportedOperationException(
            getClass().getName() + " does not support in-progress backup manifests"));
  }

  /**
   * Verifies that a completed backup manifest has been replicated when the store requires
   * replication confirmation. Stores without replication tracking complete immediately.
   */
  default CompletableFuture<Void> awaitManifestReplication(final BackupIdentifier id) {
    return CompletableFuture.completedFuture(null);
  }

  /** Returns the status of the backup */
  CompletableFuture<BackupStatus> getStatus(BackupIdentifier id);

  /** Lists all backups matching the wildcard, newest first. */
  default CompletableFuture<Collection<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard) {
    return list(wildcard, ListOptions.all()).thenApply(statuses -> statuses);
  }

  /**
   * Lists the backups matching the wildcard that fall into the page described by the options,
   * ordered by checkpoint id as the options request. Stores enumerate the keys matching the
   * wildcard, select the page with {@link ListOptions#select} and read only the selected manifests.
   */
  CompletableFuture<List<BackupStatus>> list(
      BackupIdentifierWildcard wildcard, ListOptions options);

  /**
   * Delete all state related to the backup from the storage. Backups with status{@link
   * BackupStatusCode#IN_PROGRESS} is not deleted. The caller of this method must first mark it as
   * failed.
   */
  CompletableFuture<Void> delete(BackupIdentifier id);

  /** Restores the backup */
  CompletableFuture<Backup> restore(BackupIdentifier id, Path targetFolder);

  /**
   * Marks the backup as failed. If saving a backup failed, the backups store must mark it as
   * failed. This method can be used if we want to explicitly mark a partial backup as failed.
   */
  CompletableFuture<BackupStatusCode> markFailed(BackupIdentifier id, final String failureReason);

  /**
   * Marks the backup as failed only if its stored manifest is still physically {@code IN_PROGRESS}.
   * Unlike {@link #markFailed(BackupIdentifier, String)}, this is a no-op if the backup does not
   * exist, was deleted, already failed, or already completed (including when a completed manifest
   * is still awaiting cross-region replication).
   *
   * <p>Stores whose {@link #getStatus(BackupIdentifier)} may report a completed manifest as {@code
   * IN_PROGRESS}, or that can fence the write against concurrent manifest updates, must override
   * this default, which checks the reported status before an unconditional {@link #markFailed}.
   */
  default CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return getStatus(id)
        .thenCompose(
            status ->
                status.statusCode() == BackupStatusCode.IN_PROGRESS
                    ? markFailed(id, failureReason).thenApply(ignored -> (Void) null)
                    : CompletableFuture.completedFuture(null));
  }

  CompletableFuture<BackupStatusCode> markDeleted(BackupIdentifier id);

  /**
   * Stores backup metadata content for the given partition. The content is an opaque byte array
   * (JSON).
   *
   * @param partitionId the partition this metadata belongs to
   * @param content the serialized metadata content
   */
  CompletableFuture<Void> storeBackupMetadata(int partitionId, byte[] content);

  /**
   * Loads backup metadata content for the given partition. Returns empty if the slot does not exist
   * (fresh deployment or pre-migration).
   *
   * @param partitionId the partition this metadata belongs to
   * @return the serialized metadata content, or empty if not found
   */
  CompletableFuture<Optional<byte[]>> loadBackupMetadata(int partitionId);

  CompletableFuture<Void> closeAsync();

  CompletableFuture<Void> verifyConnection();

  /**
   * Maximum simultaneous transfers shared with file backups, or zero for stores without a limit.
   */
  default int maxConcurrentObjectStoreRequests() {
    return 0;
  }

  /**
   * Returns a raw-byte {@link ObjectStore} view scoped to the dedicated {@value
   * #STREAMING_DIRECTORY_NAME}{@code /} subtree under this backup store's configured base path,
   * isolated from {@code contents/}, {@code manifests/}, and {@code metadata/}.
   *
   * @throws UnsupportedOperationException if this backup store implementation does not expose an
   *     object store
   */
  default ObjectStore objectStore() {
    throw new UnsupportedOperationException(
        getClass().getName() + " does not expose an ObjectStore");
  }

  /**
   * Returns a raw-byte {@link ObjectStore} view with {@code innerLayer} applied directly around the
   * raw backend store — <em>inside</em> any store-owned concurrency limiting (such as {@link
   * io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore}) — so metrics and tracing
   * measure raw backend latency and in-flight requests after the concurrency guard.
   *
   * @throws UnsupportedOperationException if this backup store implementation does not expose an
   *     object store
   */
  default ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    Objects.requireNonNull(innerLayer, "innerLayer");
    return innerLayer.wrap(objectStore());
  }
}

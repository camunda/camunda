/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Handle of one partition role installation on the {@link BackupStore} shared by all partitions of
 * a physical tenant.
 *
 * <p>{@link #closeAsync()} only stops admitting operations, so callbacks of a previous role cannot
 * reach the shared store; it neither closes the shared store nor waits for in-flight operations, so
 * slow uploads or queries never delay a role transition. In-flight operations keep the files they
 * read alive on their own (the backup service holds a snapshot reservation until a save completes),
 * and {@link DrainingBackupStore} keeps the shared store open until they finish. Only a destructive
 * partition leave waits for the partition's saves, through its {@link PartitionBackupCoordinator},
 * before deleting the partition's files.
 *
 * <p>Opening a handle supersedes every earlier handle of the same partition, so their backup
 * metadata writes that have not started yet are rejected; see {@link PartitionBackupCoordinator}.
 */
final class PartitionScopedBackupStore implements BackupStore {

  private final BackupStore delegate;
  private final PartitionBackupCoordinator coordinator;
  private final long generation;
  private volatile boolean closed;

  PartitionScopedBackupStore(
      final BackupStore delegate, final PartitionBackupCoordinator coordinator) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    generation = coordinator.openHandle();
  }

  BackupStore delegate() {
    return delegate;
  }

  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return admit(() -> coordinator.trackSave(() -> delegate.save(backup)));
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return admit(() -> coordinator.trackSave(() -> delegate.saveInProgress(backup)));
  }

  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return admit(() -> coordinator.trackSave(() -> delegate.completeInProgress(backup)));
  }

  @Override
  public CompletableFuture<Void> awaitManifestReplication(final BackupIdentifier id) {
    return admit(() -> delegate.awaitManifestReplication(id));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return admit(() -> delegate.getStatus(id));
  }

  @Override
  public CompletableFuture<Collection<BackupStatus>> list(final BackupIdentifierWildcard wildcard) {
    return admit(() -> delegate.list(wildcard));
  }

  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    return admit(() -> delegate.list(wildcard, options));
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return admit(() -> delegate.delete(id));
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return admit(() -> delegate.restore(id, targetFolder));
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return admit(() -> delegate.markFailed(id, failureReason));
  }

  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return admit(() -> delegate.markFailedIfInProgress(id, failureReason));
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return admit(() -> delegate.markDeleted(id));
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    return admit(
        () ->
            coordinator.storeMetadata(
                generation, () -> delegate.storeBackupMetadata(partitionId, content)));
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return admit(() -> delegate.loadBackupMetadata(partitionId));
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return admit(delegate::verifyConnection);
  }

  /** Rejects all later operations; completes right away. See {@link #closeAdmission()}. */
  @Override
  public CompletableFuture<Void> closeAsync() {
    closeAdmission();
    return CompletableFuture.completedFuture(null);
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return delegate.maxConcurrentObjectStoreRequests();
  }

  /**
   * Returns the shared store's object store. Operations on it are synchronous and are not tracked;
   * callers stop using it before this handle is closed.
   *
   * @throws IllegalStateException if this handle is closed
   */
  @Override
  public ObjectStore objectStore() {
    ensureOpen();
    return delegate.objectStore();
  }

  /**
   * Like {@link #objectStore()}, forwarding {@code innerLayer} so the shared store places it inside
   * its own concurrency limiting.
   */
  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    ensureOpen();
    return delegate.objectStore(innerLayer);
  }

  /**
   * Rejects all later operations, without waiting for in-flight ones or closing the shared store.
   */
  void closeAdmission() {
    closed = true;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("Partition backup store handle is closed.");
    }
  }

  private <T> CompletableFuture<T> admit(final Supplier<CompletableFuture<T>> operation) {
    if (closed) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("Partition backup store handle is closed."));
    }
    return operation.get();
  }
}

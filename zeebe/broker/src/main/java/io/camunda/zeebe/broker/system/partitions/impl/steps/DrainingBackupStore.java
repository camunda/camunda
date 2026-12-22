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
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps the {@link BackupStore} shared by all partitions of a physical tenant so that {@link
 * #closeAsync()} closes it only once every in-flight operation has finished.
 *
 * <p>Partitions stop using the shared store on role transitions without waiting for their
 * operations (see {@link PartitionScopedBackupStore}), so operations may still use the store's
 * client when {@link TenantBackupStore} releases or closes it.
 *
 * <p>In-flight operations are drained, never cancelled: {@link CompletableFuture#cancel(boolean)}
 * neither interrupts the backend nor cancels upstream stages. Callers receive a {@link
 * CompletableFuture#copy() copy} of the delegate future so that cancelling it cannot short-circuit
 * the drain either.
 *
 * <p>The drain timeout ({@link #DEFAULT_DRAIN_TIMEOUT}, one minute) only bounds a backend that
 * never completes, matching the one-minute executor termination timeout of the filesystem, GCS, and
 * Azure stores; after it, the delegate is closed anyway.
 */
final class DrainingBackupStore implements BackupStore {

  static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofMinutes(1);

  private static final Logger LOGGER = LoggerFactory.getLogger(DrainingBackupStore.class);

  private final BackupStore delegate;
  private final Duration drainTimeout;
  private final Object lock = new Object();

  private int inFlight;

  /** Non-null once closed; completes when {@link #inFlight} drops to zero. */
  private @Nullable CompletableFuture<Void> drained;

  /**
   * {@link #drained} bounded by {@link #drainTimeout}, then the delegate closed; shared by every
   * {@link #closeAsync()}.
   */
  private @Nullable CompletableFuture<Void> closeFuture;

  DrainingBackupStore(final BackupStore delegate) {
    this(delegate, DEFAULT_DRAIN_TIMEOUT);
  }

  DrainingBackupStore(final BackupStore delegate, final Duration drainTimeout) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.drainTimeout = Objects.requireNonNull(drainTimeout, "drainTimeout");
  }

  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return track(() -> delegate.save(backup));
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return track(() -> delegate.saveInProgress(backup));
  }

  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return track(() -> delegate.completeInProgress(backup));
  }

  @Override
  public CompletableFuture<Void> awaitManifestReplication(final BackupIdentifier id) {
    return track(() -> delegate.awaitManifestReplication(id));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return track(() -> delegate.getStatus(id));
  }

  @Override
  public CompletableFuture<Collection<BackupStatus>> list(final BackupIdentifierWildcard wildcard) {
    return track(() -> delegate.list(wildcard));
  }

  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    return track(() -> delegate.list(wildcard, options));
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return track(() -> delegate.delete(id));
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return track(() -> delegate.restore(id, targetFolder));
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return track(() -> delegate.markFailed(id, failureReason));
  }

  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return track(() -> delegate.markFailedIfInProgress(id, failureReason));
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return track(() -> delegate.markDeleted(id));
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    return track(() -> delegate.storeBackupMetadata(partitionId, content));
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return track(() -> delegate.loadBackupMetadata(partitionId));
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return track(delegate::verifyConnection);
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return delegate.maxConcurrentObjectStoreRequests();
  }

  /**
   * Returns the delegate's object store. Its operations are synchronous and not tracked by the
   * drain; their callers stop using it before the last partition releases this store.
   */
  @Override
  public ObjectStore objectStore() {
    return delegate.objectStore();
  }

  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    return delegate.objectStore(innerLayer);
  }

  /**
   * Stops accepting new operations and closes the delegate once every in-flight operation has
   * finished, or {@link #drainTimeout} elapsed.
   */
  @Override
  public CompletableFuture<Void> closeAsync() {
    synchronized (lock) {
      if (closeFuture == null) {
        final var pending = inFlight;
        final var newDrained = new CompletableFuture<Void>();
        if (pending == 0) {
          newDrained.complete(null);
        }
        drained = newDrained;
        closeFuture =
            newDrained
                .copy()
                .orTimeout(drainTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .exceptionally(
                    err -> {
                      LOGGER.warn(
                          "Timed out after {} waiting for {} in-flight backup store operation(s)"
                              + " to drain, closing the store anyway",
                          drainTimeout,
                          pending,
                          err);
                      return null;
                    })
                .thenCompose(ignored -> delegate.closeAsync());
      }
      return closeFuture.copy();
    }
  }

  private <T> CompletableFuture<T> track(final Supplier<CompletableFuture<T>> operation) {
    synchronized (lock) {
      if (drained != null) {
        return CompletableFuture.failedFuture(new IllegalStateException("Backup store is closed."));
      }
      inFlight++;
    }

    final CompletableFuture<T> delegateFuture;
    try {
      delegateFuture = Objects.requireNonNull(operation.get(), "BackupStore returned null future");
    } catch (final Exception e) {
      onOperationFinished();
      return CompletableFuture.failedFuture(e);
    }
    delegateFuture.whenComplete((ignored, err) -> onOperationFinished());
    return delegateFuture.copy();
  }

  private void onOperationFinished() {
    final @Nullable CompletableFuture<Void> toComplete;
    synchronized (lock) {
      inFlight--;
      toComplete = inFlight == 0 ? drained : null;
    }
    if (toComplete != null) {
      toComplete.complete(null);
    }
  }
}

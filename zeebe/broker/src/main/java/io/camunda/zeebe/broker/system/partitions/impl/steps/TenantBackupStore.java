/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.TracingBackupStore;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc;
import io.camunda.zeebe.broker.system.InvalidConfigurationException;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lazily creates and shares a single {@link BackupStore} across all partitions of one physical
 * tenant on a broker.
 *
 * <p>Sharing the store at the tenant level avoids instantiating a separate HTTP client, Netty event
 * loop, connection pool, and upload semaphore per partition (including followers) and avoids
 * tearing down and recreating the store on every Raft role transition. The store is created on the
 * first partition transition that needs it, released via {@link #releaseAsync()} if all local
 * partitions leave the broker (supporting lazy recreation on a later join), and closed terminally
 * via {@link #closeAsync()} when the tenant's {@code PartitionManager} stops.
 *
 * <p>Stores are built on {@link #initExecutor}, never under {@link #lock} or on the caller's
 * (actor) thread. Releasing or closing detaches the current store and any in-flight initialization
 * immediately; detached stores are closed in the background and tracked in {@link
 * #pendingCleanups}, so a slow or failing close never delays or fails a later {@link
 * #acquire(BackupCfg)}, while the terminal {@link #closeAsync()} still waits for every cleanup.
 *
 * <p>Partitions do not wait for their in-flight operations on role transitions, so the stores
 * created from the broker configuration are wrapped in a {@link DrainingBackupStore}: releasing or
 * closing such a store waits for its in-flight operations before closing its client.
 *
 * <p>Partitions use the shared store through handles from {@link #openPartitionHandle}, which share
 * one {@link PartitionBackupCoordinator} per partition across role changes, so a destructive leave
 * can wait for the partition's saves via {@link #awaitSaves(int)}.
 */
public final class TenantBackupStore {

  /**
   * Bounds {@link #awaitSaves(int)} only for a backend that never completes, like {@link
   * DrainingBackupStore#DEFAULT_DRAIN_TIMEOUT}.
   */
  static final Duration DEFAULT_SAVE_DRAIN_TIMEOUT = DrainingBackupStore.DEFAULT_DRAIN_TIMEOUT;

  private static final Logger LOGGER = LoggerFactory.getLogger(TenantBackupStore.class);
  private static final ThreadFactory INIT_THREAD_FACTORY =
      Thread.ofVirtual().name("zeebe-backup-store-init-", 0).factory();

  private static final Executor INIT_EXECUTOR =
      runnable -> INIT_THREAD_FACTORY.newThread(runnable).start();

  private final Function<BackupCfg, @Nullable BackupStore> storeFactory;
  private final Executor initExecutor;
  private final @Nullable MeterRegistry registry;
  private final String physicalTenantId;
  private @Nullable Gauge limit;
  private final Object lock = new Object();
  private final Map<Integer, PartitionBackupCoordinator> partitionCoordinators =
      new ConcurrentHashMap<>();

  private @Nullable BackupStore store;
  private @Nullable InitAttempt pendingInit;

  /** Closes of detached stores, including the store of every unfinished initialization. */
  private final Set<CompletableFuture<Void>> pendingCleanups = new HashSet<>();

  /** Non-null once {@link #closeAsync()} was called; this holder is then terminally closed. */
  private @Nullable CompletableFuture<Void> closeFuture;

  public TenantBackupStore(
      final BackupReadRateLimiter readRateLimiter,
      final MeterRegistry registry,
      final String physicalTenantId,
      final OpenTelemetry openTelemetry) {
    this(
        backupCfg -> {
          final var store =
              BackupCfg.BackupStoreFactory.createStore(
                  backupCfg, Objects.requireNonNull(readRateLimiter, "readRateLimiter"));
          return store == null
              ? null
              : new DrainingBackupStore(
                  new TracingBackupStore(store, openTelemetry, physicalTenantId));
        },
        INIT_EXECUTOR,
        registry,
        physicalTenantId);
  }

  public TenantBackupStore(final Function<BackupCfg, @Nullable BackupStore> storeFactory) {
    this(storeFactory, INIT_EXECUTOR);
  }

  public TenantBackupStore(
      final Function<BackupCfg, @Nullable BackupStore> storeFactory, final Executor initExecutor) {
    this(storeFactory, initExecutor, null, "");
  }

  private TenantBackupStore(
      final Function<BackupCfg, @Nullable BackupStore> storeFactory,
      final Executor initExecutor,
      final @Nullable MeterRegistry registry,
      final String physicalTenantId) {
    this.registry = registry;
    this.physicalTenantId = physicalTenantId;
    this.storeFactory = Objects.requireNonNull(storeFactory, "storeFactory");
    this.initExecutor = Objects.requireNonNull(initExecutor, "initExecutor");
  }

  /**
   * Returns the tenant's shared {@link BackupStore}, creating it lazily on first use.
   *
   * <p>When {@link BackupCfg#isRequired()} is {@code true}, {@link BackupStore#verifyConnection()}
   * is executed before returning. If initial verification fails, or the holder is released or
   * closed meanwhile, the returned future fails right away and the newly created store is closed in
   * the background.
   */
  public CompletableFuture<@Nullable BackupStore> acquire(final BackupCfg backupCfg) {
    Objects.requireNonNull(backupCfg, "backupCfg");

    final BackupStore existing;
    final InitAttempt attempt;
    synchronized (lock) {
      if (closeFuture != null) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("Tenant backup store is closed."));
      }
      if (pendingInit != null) {
        return pendingInit.result().copy();
      }
      existing = store;
      if (existing == null) {
        attempt = new InitAttempt(new CompletableFuture<>(), trackCleanup());
        pendingInit = attempt;
      } else {
        attempt = null;
      }
    }

    // All partitions of a physical tenant share one BackupCfg, so the store created for the first
    // acquire is valid for every later one and its configuration is not compared again.
    if (existing != null) {
      if (!backupCfg.isRequired()) {
        return CompletableFuture.completedFuture(existing);
      }
      return existing.verifyConnection().thenApply(ignored -> existing);
    }

    final InitAttempt init = Objects.requireNonNull(attempt);
    createAsync(backupCfg)
        .whenComplete(
            (created, err) -> {
              if (err != null) {
                abandon(
                    init, new IllegalStateException("Failed to create backup store.", unwrap(err)));
              } else if (created == null) {
                onNoStoreConfigured(init, backupCfg);
              } else if (!backupCfg.isRequired()) {
                install(init, created);
              } else {
                verifyAsync(created)
                    .whenComplete(
                        (ignored, verifyErr) -> {
                          if (verifyErr != null) {
                            discard(init, created, verifyErr);
                          } else {
                            install(init, created);
                          }
                        });
              }
            });
    return init.result().copy();
  }

  /**
   * Returns a new handle of {@code partitionId} on {@code store}, superseding the partition's
   * earlier handles. See {@link PartitionScopedBackupStore}.
   */
  public BackupStore openPartitionHandle(final int partitionId, final BackupStore store) {
    return new PartitionScopedBackupStore(store, coordinatorOf(partitionId));
  }

  /**
   * Completes once every save started by a handle of {@code partitionId} has finished, or after
   * {@link #DEFAULT_SAVE_DRAIN_TIMEOUT}; never fails. Call it once the partition no longer starts
   * saves and before deleting its files.
   */
  public CompletableFuture<Void> awaitSaves(final int partitionId) {
    return awaitSaves(partitionId, DEFAULT_SAVE_DRAIN_TIMEOUT);
  }

  CompletableFuture<Void> awaitSaves(final int partitionId, final Duration timeout) {
    return coordinatorOf(partitionId)
        .awaitSaves()
        .orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        .exceptionally(
            err -> {
              LOGGER.warn(
                  "Timed out after {} waiting for backups of partition {} to finish reading its"
                      + " files, continuing anyway",
                  timeout,
                  partitionId,
                  err);
              return null;
            });
  }

  private PartitionBackupCoordinator coordinatorOf(final int partitionId) {
    return partitionCoordinators.computeIfAbsent(
        partitionId, ignored -> new PartitionBackupCoordinator());
  }

  /**
   * Releases the currently open {@link BackupStore} (for example, after the last local partition of
   * a physical tenant leaves this broker) without permanently closing this holder, so a subsequent
   * {@link #acquire(BackupCfg)} will lazily create a fresh store right away.
   *
   * <p>The returned future completes once the released store (or the store of a detached in-flight
   * initialization) is closed, and fails if closing the released store fails.
   */
  public CompletableFuture<Void> releaseAsync() {
    final BackupStore toClose;
    final CompletableFuture<Void> cleanup;
    synchronized (lock) {
      if (closeFuture != null) {
        return closeFuture.copy();
      }
      toClose = store;
      final var detachedInit = pendingInit;
      detachStore();
      pendingInit = null;
      if (toClose != null) {
        cleanup = trackCleanup();
      } else if (detachedInit != null) {
        return detachedInit.cleanup().copy();
      } else {
        return CompletableFuture.completedFuture(null);
      }
    }

    propagate(invokeClose(toClose), cleanup);
    return cleanup.copy();
  }

  /**
   * Permanently closes the shared {@link BackupStore} if one was created and waits for every
   * detached store (from in-flight initializations or earlier releases) to finish closing.
   * Idempotent. Only a failure to close the currently open store fails the returned future; cleanup
   * failures of detached stores are reported to their own callers.
   */
  public CompletableFuture<Void> closeAsync() {
    final @Nullable BackupStore toClose;
    final List<CompletableFuture<Void>> cleanups;
    final CompletableFuture<Void> result;
    synchronized (lock) {
      if (closeFuture != null) {
        return closeFuture.copy();
      }
      toClose = store;
      detachStore();
      pendingInit = null;
      cleanups = List.copyOf(pendingCleanups);
      result = new CompletableFuture<>();
      closeFuture = result;
    }

    final CompletableFuture<Void> storeClosed =
        toClose != null ? invokeClose(toClose) : CompletableFuture.completedFuture(null);
    final CompletableFuture<Void> cleanupsSettled =
        CompletableFuture.allOf(
            cleanups.stream()
                .map(cleanup -> cleanup.handle((ignored, err) -> null))
                .toArray(CompletableFuture[]::new));
    propagate(
        CompletableFuture.allOf(storeClosed.handle((ignored, err) -> null), cleanupsSettled)
            .thenCompose(ignored -> storeClosed),
        result);
    return result.copy();
  }

  private void registerLimit(final BackupStore created) {
    if (registry == null) {
      return;
    }
    try {
      final var doc = ObjectStoreMetricsDoc.INFLIGHT_LIMIT;
      limit =
          Gauge.builder(doc.getName(), created, BackupStore::maxConcurrentObjectStoreRequests)
              .description(doc.getDescription())
              .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), physicalTenantId)
              .register(registry);
    } catch (final RuntimeException e) {
      // A registry failure must not strand the pending acquisition.
      LOGGER.warn("Failed to register the backup store transfer limit", e);
    }
  }

  // Detach under lock: a new store can be installed before the old client finishes closing.
  private void detachStore() {
    store = null;
    if (registry != null && limit != null) {
      registry.remove(limit);
      limit = null;
    }
  }

  private CompletableFuture<@Nullable BackupStore> createAsync(final BackupCfg backupCfg) {
    try {
      return CompletableFuture.supplyAsync(() -> storeFactory.apply(backupCfg), initExecutor);
    } catch (final RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private void onNoStoreConfigured(final InitAttempt init, final BackupCfg backupCfg) {
    if (backupCfg.isRequired()) {
      abandon(
          init,
          new InvalidConfigurationException(
              "Backup store is required but no backup store type is configured."));
      return;
    }
    clearPendingInit(init);
    init.cleanup().complete(null);
    init.result().complete(null);
  }

  /** Shares {@code created} unless the attempt was detached by a release or close meanwhile. */
  private void install(final InitAttempt init, final BackupStore created) {
    final @Nullable IllegalStateException rejection;
    synchronized (lock) {
      if (pendingInit == init) {
        registerLimit(created);
        store = created;
        pendingInit = null;
        rejection = null;
      } else if (closeFuture != null) {
        rejection = new IllegalStateException("Tenant backup store is closed.");
      } else {
        rejection =
            new IllegalStateException("Tenant backup store was released during initialization.");
      }
    }

    if (rejection != null) {
      discard(init, created, rejection);
      return;
    }
    init.cleanup().complete(null);
    init.result().complete(created);
  }

  /** Fails the attempt immediately and closes its store in the background. */
  private void discard(final InitAttempt init, final BackupStore created, final Throwable failure) {
    clearPendingInit(init);
    closeQuietly(created).whenComplete((ignored, err) -> init.cleanup().complete(null));
    init.result().completeExceptionally(failure);
  }

  /** Fails an attempt that never produced a store. */
  private void abandon(final InitAttempt init, final Throwable failure) {
    clearPendingInit(init);
    init.cleanup().complete(null);
    init.result().completeExceptionally(failure);
  }

  private void clearPendingInit(final InitAttempt init) {
    synchronized (lock) {
      if (pendingInit == init) {
        pendingInit = null;
      }
    }
  }

  /** Must be called while holding {@link #lock}. */
  private CompletableFuture<Void> trackCleanup() {
    final var cleanup = new CompletableFuture<Void>();
    pendingCleanups.add(cleanup);
    cleanup.whenComplete(
        (ignored, err) -> {
          synchronized (lock) {
            pendingCleanups.remove(cleanup);
          }
        });
    return cleanup;
  }

  private static CompletableFuture<Void> verifyAsync(final BackupStore created) {
    try {
      return created.verifyConnection();
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private static CompletableFuture<Void> invokeClose(final BackupStore storeToClose) {
    try {
      return storeToClose.closeAsync();
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private static CompletableFuture<Void> closeQuietly(final BackupStore storeToClose) {
    return invokeClose(storeToClose)
        .exceptionally(
            closeErr -> {
              LOGGER.warn("Failed to close discarded backup store", closeErr);
              return null;
            });
  }

  private static void propagate(
      final CompletableFuture<Void> source, final CompletableFuture<Void> target) {
    source.whenComplete(
        (ignored, err) -> {
          if (err != null) {
            target.completeExceptionally(unwrap(err));
          } else {
            target.complete(null);
          }
        });
  }

  private static Throwable unwrap(final Throwable err) {
    if (err instanceof CompletionException completion
        && completion.getCause() instanceof final Throwable cause) {
      return cause;
    }
    return err;
  }

  /**
   * One cold-start initialization. {@code result} is shared by all concurrent {@link
   * #acquire(BackupCfg)} callers; {@code cleanup} completes once the attempt either installed its
   * store or finished closing it.
   */
  private record InitAttempt(
      CompletableFuture<@Nullable BackupStore> result, CompletableFuture<Void> cleanup) {}
}

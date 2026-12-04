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
import io.camunda.zeebe.broker.system.InvalidConfigurationException;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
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
 * first partition transition that needs it and closed once when the tenant's {@code
 * PartitionManager} stops.
 */
public final class TenantBackupStore {

  private static final Logger LOGGER = LoggerFactory.getLogger(TenantBackupStore.class);

  private final Function<BackupCfg, @Nullable BackupStore> storeFactory;
  private final Object lock = new Object();

  private @Nullable BackupStore store;
  private @Nullable CompletableFuture<@Nullable BackupStore> pendingInit;
  private @Nullable CompletableFuture<Void> closeFuture;
  private boolean closed;

  public TenantBackupStore(final BackupReadRateLimiter readRateLimiter) {
    this(
        backupCfg ->
            BackupCfg.BackupStoreFactory.createStore(
                backupCfg, Objects.requireNonNull(readRateLimiter, "readRateLimiter")));
  }

  TenantBackupStore(final Function<BackupCfg, @Nullable BackupStore> storeFactory) {
    this.storeFactory = Objects.requireNonNull(storeFactory, "storeFactory");
  }

  /**
   * Returns the tenant's shared {@link BackupStore}, creating it lazily on first use.
   *
   * <p>When {@link BackupCfg#isRequired()} is {@code true}, {@link BackupStore#verifyConnection()}
   * is executed before returning; if initial verification fails, the newly created store is closed
   * so client resources do not leak and a subsequent transition can retry cleanly. Concurrent
   * cold-start transitions share a single creation and verification attempt.
   */
  public CompletableFuture<@Nullable BackupStore> acquire(final BackupCfg backupCfg) {
    Objects.requireNonNull(backupCfg, "backupCfg");

    final BackupStore existing;
    final BackupStore created;
    final CompletableFuture<@Nullable BackupStore> initFuture;

    synchronized (lock) {
      if (closed) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("Tenant backup store is closed."));
      }
      if (store != null) {
        existing = store;
        created = null;
        initFuture = null;
      } else if (pendingInit != null) {
        return pendingInit;
      } else {
        existing = null;
        try {
          created = storeFactory.apply(backupCfg);
        } catch (final Exception e) {
          return CompletableFuture.failedFuture(
              new IllegalStateException("Failed to create backup store.", e));
        }

        if (created == null) {
          if (backupCfg.isRequired()) {
            return CompletableFuture.failedFuture(
                new InvalidConfigurationException(
                    "Backup store is required but no backup store type is configured."));
          }
          return CompletableFuture.completedFuture(null);
        }

        if (!backupCfg.isRequired()) {
          store = created;
          return CompletableFuture.completedFuture(created);
        }

        initFuture = new CompletableFuture<>();
        pendingInit = initFuture;
      }
    }

    if (existing != null) {
      if (!backupCfg.isRequired()) {
        return CompletableFuture.completedFuture(existing);
      }
      return existing.verifyConnection().thenApply(ignored -> existing);
    }

    final BackupStore toVerify = Objects.requireNonNull(created);
    final CompletableFuture<@Nullable BackupStore> result = Objects.requireNonNull(initFuture);
    final CompletableFuture<Void> verification;
    try {
      verification = toVerify.verifyConnection();
    } catch (final Exception e) {
      synchronized (lock) {
        if (pendingInit == result) {
          pendingInit = null;
        }
      }
      closeQuietly(toVerify).whenComplete((ok, closeErr) -> result.completeExceptionally(e));
      return result;
    }

    verification.whenComplete(
        (ignored, err) -> {
          final boolean shouldClose;
          final Throwable failure;
          synchronized (lock) {
            if (pendingInit == result) {
              pendingInit = null;
            }
            if (err != null) {
              shouldClose = true;
              failure = err;
            } else if (closed) {
              shouldClose = true;
              failure = new IllegalStateException("Tenant backup store is closed.");
            } else {
              store = toVerify;
              shouldClose = false;
              failure = null;
            }
          }

          if (shouldClose) {
            closeQuietly(toVerify)
                .whenComplete((closeOk, closeErr) -> result.completeExceptionally(failure));
          } else {
            result.complete(toVerify);
          }
        });

    return result;
  }

  /**
   * Closes the shared {@link BackupStore} if one was created (or waits for any in-flight cold-start
   * initialization to close its store). Idempotent.
   */
  public CompletableFuture<Void> closeAsync() {
    final BackupStore toClose;
    final CompletableFuture<@Nullable BackupStore> inflight;
    final CompletableFuture<Void> result;

    synchronized (lock) {
      if (closeFuture != null) {
        return closeFuture;
      }
      closed = true;
      toClose = store;
      store = null;
      inflight = pendingInit;
      result = new CompletableFuture<>();
      closeFuture = result;
    }

    if (toClose != null) {
      try {
        toClose
            .closeAsync()
            .whenComplete(
                (ignored, err) -> {
                  if (err != null) {
                    result.completeExceptionally(err);
                  } else {
                    result.complete(null);
                  }
                });
      } catch (final Exception e) {
        result.completeExceptionally(e);
      }
    } else if (inflight != null) {
      // Wait for the in-flight cold-start verification to observe closed=true and close its store.
      inflight.whenComplete((ignored, err) -> result.complete(null));
    } else {
      result.complete(null);
    }
    return result;
  }

  private static CompletableFuture<Void> closeQuietly(final BackupStore store) {
    try {
      return store
          .closeAsync()
          .exceptionally(
              closeErr -> {
                LOGGER.warn("Failed to close unverified backup store", closeErr);
                return null;
              });
    } catch (final Exception e) {
      LOGGER.warn("Failed to initiate close on unverified backup store", e);
      return CompletableFuture.completedFuture(null);
    }
  }
}

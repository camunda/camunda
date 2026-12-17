/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.util.CloseableSilently;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The actor schedulers on which the partition actors of the physical tenants run.
 *
 * <p>Depending on the configuration, either all tenants share the broker-wide scheduler, or each
 * tenant has a scheduler of its own, so that its partition actors cannot take the actor threads of
 * other tenants. A dedicated scheduler is created when the first actor of its tenant is submitted,
 * so tenants without partitions on this broker do not own threads. It lives until {@link
 * #release(String)} is called for the tenant, or until this instance is closed.
 */
@NullMarked
public final class PhysicalTenantActorSchedulers implements CloseableSilently {

  private static final Logger LOGGER = LoggerFactory.getLogger(PhysicalTenantActorSchedulers.class);
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

  private final @Nullable ActorScheduler sharedScheduler;
  private final @Nullable Function<String, TenantScheduler> schedulerFactory;

  // Mutations and listener snapshots use the lifecycle monitor; existing pool lookups do not.
  private final Map<String, TenantScheduler> dedicatedSchedulers = new ConcurrentHashMap<>();
  private volatile boolean closed;

  @GuardedBy("this")
  private @Nullable PoolListener poolListener;

  @GuardedBy("this")
  private final List<PoolListener> additionalPoolListeners = new ArrayList<>();

  private PhysicalTenantActorSchedulers(
      final @Nullable ActorScheduler sharedScheduler,
      final @Nullable Function<String, TenantScheduler> schedulerFactory) {
    this.sharedScheduler = sharedScheduler;
    this.schedulerFactory = schedulerFactory;
  }

  /** All tenants use the given scheduler. Closing this instance does not close it. */
  public static PhysicalTenantActorSchedulers shared(final ActorScheduler scheduler) {
    return new PhysicalTenantActorSchedulers(scheduler, null);
  }

  /**
   * Each tenant uses its own scheduler, which this instance starts and closes.
   *
   * @param schedulerFactory builds, but does not start, the scheduler of the given tenant id
   */
  public static PhysicalTenantActorSchedulers dedicated(
      final Function<String, TenantScheduler> schedulerFactory) {
    return new PhysicalTenantActorSchedulers(null, schedulerFactory);
  }

  /** Returns the active dedicated pool, if any. */
  Optional<TenantScheduler> activePool(final String physicalTenantId) {
    return Optional.ofNullable(dedicatedSchedulers.get(physicalTenantId));
  }

  /** Returns the group of an active dedicated pool, if any. */
  public Optional<ThreadGroup> threadGroupOf(final String physicalTenantId) {
    return activePool(physicalTenantId).map(TenantScheduler::threadGroup);
  }

  /**
   * Sets the single pool listener and notifies it of existing pools. Shared schedulers have no pool
   * events. Notifications run outside the lifecycle lock and may arrive out of order; listeners
   * should read the current pool with {@link #activePool(String)}.
   */
  public void setPoolListener(final PoolListener listener) {
    final List<String> existingTenants;
    synchronized (this) {
      if (sharedScheduler != null) {
        return;
      }
      if (poolListener != null) {
        throw new IllegalStateException("A tenant pool listener is already registered");
      }
      poolListener = listener;
      existingTenants = List.copyOf(dedicatedSchedulers.keySet());
    }
    existingTenants.forEach(id -> notifyPoolChanged(listener, id));
  }

  /** Clears the given listener. Notifications already in progress may still arrive. */
  public synchronized void clearPoolListener(final PoolListener listener) {
    if (poolListener == listener) {
      poolListener = null;
    }
  }

  /**
   * Registers an additional pool listener and notifies it of existing pools. Shared schedulers have
   * no pool events. Notifications run outside the lifecycle lock and may arrive out of order;
   * listeners should read the current pool with {@link #threadGroupOf(String)}.
   */
  public void addPoolListener(final PoolListener listener) {
    Objects.requireNonNull(listener, "listener");
    final List<String> existingTenants;
    synchronized (this) {
      if (sharedScheduler != null) {
        return;
      }
      additionalPoolListeners.add(listener);
      existingTenants = List.copyOf(dedicatedSchedulers.keySet());
    }
    existingTenants.forEach(id -> notifyPoolChanged(listener, id));
  }

  /** Removes a listener added via {@link #addPoolListener(PoolListener)}. */
  public synchronized void removePoolListener(final PoolListener listener) {
    additionalPoolListeners.remove(listener);
  }

  /** Returns the service to submit the partition actors of the given tenant to. */
  public ActorSchedulingService schedulingService(final String physicalTenantId) {
    if (sharedScheduler != null) {
      return sharedScheduler;
    }

    return new ActorSchedulingService() {
      @Override
      public ActorFuture<Void> submitActor(final Actor actor) {
        return schedulerOf(physicalTenantId).submitActor(actor);
      }

      @Override
      public ActorFuture<Void> submitActor(
          final Actor actor, final SchedulingHints schedulingHints) {
        return schedulerOf(physicalTenantId).submitActor(actor, schedulingHints);
      }
    };
  }

  /**
   * Stops the dedicated scheduler of the given tenant, if it has one. Must be called after all
   * actors submitted through {@link #schedulingService(String)} are closed.
   *
   * @return a future that completes when the threads of the scheduler have stopped, or when
   *     stopping failed or took longer than ten seconds; it never completes exceptionally
   */
  public CompletableFuture<Void> release(final String physicalTenantId) {
    final TenantScheduler pool;
    final List<PoolListener> listeners;
    synchronized (this) {
      pool = dedicatedSchedulers.remove(physicalTenantId);
      listeners = snapshotListeners();
    }
    if (pool == null) {
      return CompletableFuture.completedFuture(null);
    }

    notifyPoolChanged(listeners, physicalTenantId);

    // stop() fails synchronously when the scheduler is not running, which thenCompose captures
    return CompletableFuture.<Void>completedFuture(null)
        .thenCompose(ignored -> pool.scheduler().stop())
        .orTimeout(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
        .exceptionally(
            e -> {
              LOGGER.warn("Failed to stop the actor scheduler of a physical tenant", e);
              return null;
            });
  }

  /** Stops the dedicated pools and rejects new dedicated submissions once shutdown starts. */
  @Override
  public void close() {
    final List<String> tenantIds;
    synchronized (this) {
      closed = true;
      tenantIds = List.copyOf(dedicatedSchedulers.keySet());
    }
    tenantIds.forEach(id -> release(id).join());
  }

  private ActorScheduler schedulerOf(final String physicalTenantId) {
    ensureOpen();
    final var existing = dedicatedSchedulers.get(physicalTenantId);
    if (existing != null) {
      return existing.scheduler();
    }

    final TenantScheduler pool;
    final List<PoolListener> listeners;
    synchronized (this) {
      ensureOpen();
      final var started = dedicatedSchedulers.get(physicalTenantId);
      if (started != null) {
        return started.scheduler();
      }
      pool = Objects.requireNonNull(schedulerFactory).apply(physicalTenantId);
      pool.scheduler().start();
      dedicatedSchedulers.put(physicalTenantId, pool);
      listeners = snapshotListeners();
    }
    notifyPoolChanged(listeners, physicalTenantId);
    return pool.scheduler();
  }

  @GuardedBy("this")
  private List<PoolListener> snapshotListeners() {
    if (poolListener == null && additionalPoolListeners.isEmpty()) {
      return List.of();
    }
    final var snapshot = new ArrayList<PoolListener>(additionalPoolListeners.size() + 1);
    if (poolListener != null) {
      snapshot.add(poolListener);
    }
    snapshot.addAll(additionalPoolListeners);
    return snapshot;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("The dedicated tenant schedulers are closing or closed");
    }
  }

  private static void notifyPoolChanged(
      final List<PoolListener> listeners, final String physicalTenantId) {
    for (final var listener : listeners) {
      notifyPoolChanged(listener, physicalTenantId);
    }
  }

  private static void notifyPoolChanged(
      final @Nullable PoolListener listener, final String physicalTenantId) {
    if (listener != null) {
      try {
        listener.onPoolChanged(physicalTenantId);
      } catch (final RuntimeException e) {
        LOGGER.warn("Failed to notify pool listener for physical tenant '{}'", physicalTenantId, e);
      }
    }
  }

  public record TenantScheduler(ActorScheduler scheduler, ThreadGroup threadGroup) {}

  @FunctionalInterface
  public interface PoolListener {
    void onPoolChanged(String physicalTenantId);
  }
}

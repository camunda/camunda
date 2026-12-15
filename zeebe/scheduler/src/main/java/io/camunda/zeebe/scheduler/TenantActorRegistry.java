/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import io.camunda.zeebe.util.CloseableSilently;
import io.camunda.zeebe.util.VisibleForTesting;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lazily maintains one actor (or actor-backed handler) per physical tenant on the scheduler
 * returned by {@code tenantSchedulingServiceProvider}.
 *
 * <p>Replaces stale entries automatically when a tenant's scheduler changes or its actor closes,
 * falls back to returning {@code null} when no tenant scheduler is available or submission fails,
 * and closes all active tenant actors on {@link #close()}.
 */
@NullMarked
public final class TenantActorRegistry<T> implements CloseableSilently {

  private static final Logger LOG = LoggerFactory.getLogger(TenantActorRegistry.class);
  private static final Duration DEFAULT_STARTUP_TIMEOUT = Duration.ofSeconds(5);

  private final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider;
  private final BiFunction<String, ActorSchedulingService, @Nullable Entry<T>> entryCreator;
  private final Map<String, Entry<T>> entries = new ConcurrentHashMap<>();
  private final Map<CreationKey, CompletableFuture<@Nullable T>> inFlightCreations =
      new HashMap<>();
  private volatile boolean closed;

  private TenantActorRegistry(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final BiFunction<String, ActorSchedulingService, @Nullable Entry<T>> entryCreator) {
    this.tenantSchedulingServiceProvider =
        Objects.requireNonNull(tenantSchedulingServiceProvider, "tenantSchedulingServiceProvider");
    this.entryCreator = Objects.requireNonNull(entryCreator, "entryCreator");
  }

  /** Creates a registry where each tenant entry is itself an {@link Actor}. */
  public static <T extends Actor> TenantActorRegistry<T> forActors(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final Function<String, T> actorFactory) {
    Objects.requireNonNull(actorFactory, "actorFactory");
    return new TenantActorRegistry<>(
        tenantSchedulingServiceProvider,
        (physicalTenantId, tenantScheduler) -> {
          final var actor = actorFactory.apply(physicalTenantId);
          try {
            tenantScheduler.submitActor(actor);
          } catch (final IllegalStateException e) {
            LOG.debug(
                "Tenant scheduler for '{}' is not running; falling back to shared actor",
                physicalTenantId,
                e);
            return null;
          }
          return new Entry<>(tenantScheduler, actor, actor);
        });
  }

  /**
   * Creates a registry where each tenant entry is an {@link ActorControl}-backed handler. Waits
   * until the actor's {@link Actor#onActorStarting()} binds {@code ActorControl} to the handler
   * before returning it, and invokes {@code onClosing} during {@link Actor#onActorClosing()} when
   * the tenant actor retires.
   */
  public static <T extends Consumer<ActorControl>> TenantActorRegistry<T> forHandlers(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final String actorNamePrefix,
      final Function<String, T> handlerFactory,
      final Consumer<T> onClosing) {
    return forHandlers(
        tenantSchedulingServiceProvider,
        actorNamePrefix,
        handlerFactory,
        onClosing,
        DEFAULT_STARTUP_TIMEOUT);
  }

  @VisibleForTesting
  static <T extends Consumer<ActorControl>> TenantActorRegistry<T> forHandlers(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final String actorNamePrefix,
      final Function<String, T> handlerFactory,
      final Consumer<T> onClosing,
      final Duration startupTimeout) {
    Objects.requireNonNull(actorNamePrefix, "actorNamePrefix");
    Objects.requireNonNull(handlerFactory, "handlerFactory");
    Objects.requireNonNull(onClosing, "onClosing");
    Objects.requireNonNull(startupTimeout, "startupTimeout");
    return new TenantActorRegistry<>(
        tenantSchedulingServiceProvider,
        (physicalTenantId, tenantScheduler) -> {
          final var handler = handlerFactory.apply(physicalTenantId);
          final var actor =
              new Actor(
                  actorNamePrefix + "-" + physicalTenantId,
                  null,
                  Map.of(Actor.ACTOR_PROP_PHYSICAL_TENANT, physicalTenantId)) {
                @Override
                protected void onActorStarting() {
                  handler.accept(this.actor);
                }

                @Override
                protected void onActorClosing() {
                  onClosing.accept(handler);
                }
              };
          try {
            tenantScheduler.submitActor(actor).get(startupTimeout.toNanos(), TimeUnit.NANOSECONDS);
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            closeSilently(actor);
            LOG.debug(
                "Interrupted while starting tenant actor '{}' for '{}'; falling back to shared handler",
                actor.getName(),
                physicalTenantId,
                e);
            return null;
          } catch (final TimeoutException | ExecutionException | RuntimeException e) {
            closeSilently(actor);
            LOG.debug(
                "Tenant scheduler for '{}' could not start actor '{}'; falling back to shared handler",
                physicalTenantId,
                actor.getName(),
                e);
            return null;
          }
          return new Entry<>(tenantScheduler, actor, handler);
        });
  }

  /**
   * Returns the active per-tenant value for {@code physicalTenantId}, or {@code null} if this
   * registry is closed, no tenant scheduler is available, or actor submission fails.
   */
  public @Nullable T getOrCreate(final @Nullable String physicalTenantId) {
    if (closed || physicalTenantId == null) {
      return null;
    }
    final var tenantScheduler =
        tenantSchedulingServiceProvider.apply(physicalTenantId).orElse(null);
    if (tenantScheduler == null) {
      return null;
    }
    final var existing = entries.get(physicalTenantId);
    if (existing != null && existing.isUsableOn(tenantScheduler)) {
      return existing.value();
    }
    return createOrReplace(physicalTenantId, tenantScheduler);
  }

  /**
   * Returns the currently registered tenant value if it is still usable on the tenant's current
   * scheduler, or {@code null} without creating a new actor.
   */
  public @Nullable T getActive(final @Nullable String physicalTenantId) {
    if (closed || physicalTenantId == null) {
      return null;
    }
    final var existing = entries.get(physicalTenantId);
    if (existing == null || existing.actor().isActorClosed()) {
      return null;
    }
    final var tenantScheduler =
        tenantSchedulingServiceProvider.apply(physicalTenantId).orElse(null);
    return tenantScheduler != null && existing.isUsableOn(tenantScheduler)
        ? existing.value()
        : null;
  }

  /** Invokes {@code action} for each currently registered tenant value. */
  public void forEachActive(final Consumer<T> action) {
    for (final var entry : entries.values()) {
      action.accept(entry.value());
    }
  }

  @VisibleForTesting
  int entryCount() {
    return entries.size();
  }

  @Override
  public void close() {
    final List<Entry<T>> toClose;
    final List<CompletableFuture<@Nullable T>> pendingCreations;
    synchronized (entries) {
      closed = true;
      toClose = List.copyOf(entries.values());
      entries.clear();
      pendingCreations = List.copyOf(inFlightCreations.values());
      inFlightCreations.clear();
    }
    for (final var future : pendingCreations) {
      future.complete(null);
    }
    for (final var entry : toClose) {
      closeSilently(entry.actor());
    }
  }

  private @Nullable T createOrReplace(
      final String physicalTenantId, final ActorSchedulingService tenantScheduler) {
    final var key = new CreationKey(physicalTenantId, tenantScheduler);
    final CompletableFuture<@Nullable T> inFlight;
    final boolean isLeader;
    synchronized (entries) {
      if (closed) {
        return null;
      }
      final var existing = entries.get(physicalTenantId);
      if (existing != null && existing.isUsableOn(tenantScheduler)) {
        return existing.value();
      }
      final var existingInFlight = inFlightCreations.get(key);
      if (existingInFlight != null) {
        inFlight = existingInFlight;
        isLeader = false;
      } else {
        inFlight = new CompletableFuture<>();
        inFlightCreations.put(key, inFlight);
        isLeader = true;
      }
    }
    if (!isLeader) {
      return awaitInFlight(inFlight, physicalTenantId);
    }

    // Create and start the actor outside the registry lock so a stalled tenant startup cannot
    // block unrelated tenants, newer scheduler generations, or registry shutdown.
    try {
      final var created = entryCreator.apply(physicalTenantId, tenantScheduler);
      final @Nullable Entry<T> toClose;
      final @Nullable T result;
      final boolean installed;
      synchronized (entries) {
        inFlightCreations.remove(key, inFlight);
        if (created == null) {
          toClose = null;
          result = null;
          installed = false;
        } else {
          final var currentScheduler =
              closed ? null : tenantSchedulingServiceProvider.apply(physicalTenantId).orElse(null);
          final var existing = entries.get(physicalTenantId);
          if (currentScheduler != tenantScheduler) {
            // The tenant's scheduler generation changed (or was released / registry closed) while
            // creating this actor; discard the stale creation rather than replacing a newer entry.
            toClose = created;
            result =
                currentScheduler != null
                        && existing != null
                        && existing.isUsableOn(currentScheduler)
                    ? existing.value()
                    : null;
            installed = false;
          } else if (existing != null && existing.isUsableOn(tenantScheduler)) {
            toClose = created;
            result = existing.value();
            installed = false;
          } else {
            toClose = entries.put(physicalTenantId, created);
            result = created.value();
            installed = true;
          }
        }
      }
      if (installed && created != null) {
        created
            .actor()
            .actor
            .task
            .closeFuture
            .onComplete((ignored, error) -> evict(physicalTenantId, created), Runnable::run);
      }
      if (toClose != null) {
        closeSilently(toClose.actor());
      }
      inFlight.complete(result);
      return result;
    } finally {
      if (!inFlight.isDone()) {
        synchronized (entries) {
          inFlightCreations.remove(key, inFlight);
        }
        inFlight.complete(null);
      }
    }
  }

  private @Nullable T awaitInFlight(
      final CompletableFuture<@Nullable T> inFlight, final String physicalTenantId) {
    try {
      return inFlight.get();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      LOG.debug(
          "Interrupted while awaiting tenant actor creation for '{}'; falling back to shared actor",
          physicalTenantId,
          e);
      return null;
    } catch (final ExecutionException e) {
      LOG.debug(
          "Concurrent tenant actor creation for '{}' failed; falling back to shared actor",
          physicalTenantId,
          e);
      return null;
    }
  }

  private void evict(final String physicalTenantId, final Entry<T> entry) {
    if (!entry.actor().isActorClosed()) {
      return;
    }
    synchronized (entries) {
      if (entries.get(physicalTenantId) == entry) {
        entries.remove(physicalTenantId);
      }
    }
  }

  private static void closeSilently(final Actor actor) {
    try {
      actor.closeAsync();
    } catch (final Exception e) {
      LOG.debug("Failed to close tenant actor '{}'", actor.getName(), e);
    }
  }

  private static final class CreationKey {
    private final String physicalTenantId;
    private final ActorSchedulingService scheduler;

    private CreationKey(final String physicalTenantId, final ActorSchedulingService scheduler) {
      this.physicalTenantId = physicalTenantId;
      this.scheduler = scheduler;
    }

    @Override
    public boolean equals(final Object o) {
      return o instanceof final CreationKey other
          && physicalTenantId.equals(other.physicalTenantId)
          && scheduler == other.scheduler;
    }

    @Override
    public int hashCode() {
      return 31 * physicalTenantId.hashCode() + System.identityHashCode(scheduler);
    }
  }

  private record Entry<T>(ActorSchedulingService scheduler, Actor actor, T value) {
    boolean isUsableOn(final ActorSchedulingService tenantScheduler) {
      return scheduler == tenantScheduler && !actor.isActorClosed();
    }
  }
}

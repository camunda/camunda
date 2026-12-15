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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
   * before returning it.
   */
  public static <T extends Consumer<ActorControl>> TenantActorRegistry<T> forHandlers(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final String actorNamePrefix,
      final Function<String, T> handlerFactory) {
    return forHandlers(
        tenantSchedulingServiceProvider, actorNamePrefix, handlerFactory, DEFAULT_STARTUP_TIMEOUT);
  }

  @VisibleForTesting
  static <T extends Consumer<ActorControl>> TenantActorRegistry<T> forHandlers(
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final String actorNamePrefix,
      final Function<String, T> handlerFactory,
      final Duration startupTimeout) {
    Objects.requireNonNull(actorNamePrefix, "actorNamePrefix");
    Objects.requireNonNull(handlerFactory, "handlerFactory");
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

  @Override
  public void close() {
    final List<Entry<T>> toClose;
    synchronized (entries) {
      closed = true;
      toClose = List.copyOf(entries.values());
      entries.clear();
    }
    for (final var entry : toClose) {
      closeSilently(entry.actor());
    }
  }

  private @Nullable T createOrReplace(
      final String physicalTenantId, final ActorSchedulingService tenantScheduler) {
    if (closed) {
      return null;
    }
    // Create and start the actor outside the registry lock so a stalled tenant startup cannot
    // block unrelated tenants or registry shutdown.
    final var created = entryCreator.apply(physicalTenantId, tenantScheduler);
    if (created == null) {
      return null;
    }
    final Entry<T> toClose;
    final @Nullable T result;
    synchronized (entries) {
      if (closed) {
        toClose = created;
        result = null;
      } else {
        final var existing = entries.get(physicalTenantId);
        if (existing != null && existing.isUsableOn(tenantScheduler)) {
          toClose = created;
          result = existing.value();
        } else {
          toClose = entries.put(physicalTenantId, created);
          result = created.value();
        }
      }
    }
    if (toClose != null) {
      closeSilently(toClose.actor());
    }
    return result;
  }

  private static void closeSilently(final Actor actor) {
    try {
      actor.closeAsync();
    } catch (final Exception e) {
      LOG.debug("Failed to close tenant actor '{}'", actor.getName(), e);
    }
  }

  private record Entry<T>(ActorSchedulingService scheduler, Actor actor, T value) {
    boolean isUsableOn(final ActorSchedulingService tenantScheduler) {
      return scheduler == tenantScheduler && !actor.isActorClosed();
    }
  }
}

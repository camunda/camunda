/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import io.camunda.zeebe.gateway.Loggers;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.util.CloseableSilently;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Routes job activation requests to a per-physical-tenant {@link ActivateJobsHandler} actor when
 * the gateway provides a dedicated scheduler for that tenant (i.e. when {@code
 * camunda.system.cpu-allocation.mode} is {@code fixed} and the tenant has an active local thread
 * group on this broker). Otherwise, requests run on the shared handler.
 */
@NullMarked
public final class TenantAwareActivateJobsHandler<T>
    implements ActivateJobsHandler<T>, CloseableSilently {

  private static final Logger LOG = Loggers.LONG_POLLING;

  private final ActivateJobsHandler<T> sharedHandler;
  private final Function<String, ActivateJobsHandler<T>> tenantHandlerFactory;
  private final String actorNamePrefix;
  private final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider;
  private final Map<String, TenantHandler<T>> tenantHandlers = new ConcurrentHashMap<>();
  private volatile boolean closed;

  public TenantAwareActivateJobsHandler(
      final ActivateJobsHandler<T> sharedHandler,
      final Function<String, ActivateJobsHandler<T>> tenantHandlerFactory,
      final String actorNamePrefix,
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider) {
    this.sharedHandler = Objects.requireNonNull(sharedHandler, "sharedHandler");
    this.tenantHandlerFactory =
        Objects.requireNonNull(tenantHandlerFactory, "tenantHandlerFactory");
    this.actorNamePrefix = Objects.requireNonNull(actorNamePrefix, "actorNamePrefix");
    this.tenantSchedulingServiceProvider =
        Objects.requireNonNull(tenantSchedulingServiceProvider, "tenantSchedulingServiceProvider");
  }

  @Override
  public void accept(final ActorControl actor) {
    sharedHandler.accept(actor);
  }

  @Override
  public void activateJobs(
      final BrokerActivateJobsRequest request,
      final ResponseObserver<T> responseObserver,
      final Consumer<Runnable> setCancelHandler,
      final long requestTimeout) {
    handlerFor(request.getPartitionGroup())
        .activateJobs(request, responseObserver, setCancelHandler, requestTimeout);
  }

  /** Forwards cluster purge notifications to the shared handler and all active tenant handlers. */
  public void onClusterIncarnationChanged() {
    notifyIncarnationChanged(sharedHandler);
    for (final var tenantHandler : tenantHandlers.values()) {
      notifyIncarnationChanged(tenantHandler.handler());
    }
  }

  @Override
  public void close() {
    final List<TenantHandler<T>> toClose;
    synchronized (tenantHandlers) {
      closed = true;
      toClose = List.copyOf(tenantHandlers.values());
      tenantHandlers.clear();
    }
    for (final var tenantHandler : toClose) {
      closeSilently(tenantHandler.actor());
    }
  }

  private ActivateJobsHandler<T> handlerFor(final @Nullable String physicalTenantId) {
    if (closed || physicalTenantId == null) {
      return sharedHandler;
    }
    final var tenantScheduler =
        tenantSchedulingServiceProvider.apply(physicalTenantId).orElse(null);
    if (tenantScheduler == null) {
      return sharedHandler;
    }
    final var existing = tenantHandlers.get(physicalTenantId);
    if (existing != null
        && existing.scheduler() == tenantScheduler
        && !existing.actor().isActorClosed()) {
      return existing.handler();
    }
    return getOrCreateTenantHandler(physicalTenantId, tenantScheduler);
  }

  private ActivateJobsHandler<T> getOrCreateTenantHandler(
      final String physicalTenantId, final ActorSchedulingService tenantScheduler) {
    final TenantHandler<T> replaced;
    final ActivateJobsHandler<T> selected;
    synchronized (tenantHandlers) {
      if (closed) {
        return sharedHandler;
      }
      final var existing = tenantHandlers.get(physicalTenantId);
      if (existing != null
          && existing.scheduler() == tenantScheduler
          && !existing.actor().isActorClosed()) {
        return existing.handler();
      }
      final var handler = tenantHandlerFactory.apply(physicalTenantId);
      final var started = new CompletableFuture<Void>();
      final var actor =
          new Actor(
              actorNamePrefix + "-" + physicalTenantId,
              null,
              Map.of(Actor.ACTOR_PROP_PHYSICAL_TENANT, physicalTenantId)) {
            @Override
            protected void onActorStarted() {
              handler.accept(this.actor);
              started.complete(null);
            }
          };
      try {
        tenantScheduler.submitActor(actor);
      } catch (final IllegalStateException e) {
        LOG.debug(
            "Tenant gateway scheduler for '{}' is not running; falling back to shared job handler",
            physicalTenantId,
            e);
        return sharedHandler;
      }
      started.join();
      replaced =
          tenantHandlers.put(
              physicalTenantId, new TenantHandler<>(tenantScheduler, actor, handler));
      selected = handler;
    }
    if (replaced != null) {
      closeSilently(replaced.actor());
    }
    return selected;
  }

  private static <T> void notifyIncarnationChanged(final ActivateJobsHandler<T> handler) {
    if (handler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.onClusterIncarnationChanged();
    }
  }

  private static void closeSilently(final Actor actor) {
    try {
      actor.closeAsync();
    } catch (final Exception e) {
      LOG.debug("Failed to close tenant activate-jobs actor '{}'", actor.getName(), e);
    }
  }

  private record TenantHandler<T>(
      ActorSchedulingService scheduler, Actor actor, ActivateJobsHandler<T> handler) {}
}

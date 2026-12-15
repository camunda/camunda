/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.TenantActorRegistry;
import io.camunda.zeebe.util.CloseableSilently;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;

/**
 * Routes job activation requests to a per-physical-tenant {@link ActivateJobsHandler} actor when
 * the gateway provides a dedicated scheduler for that tenant (i.e. when {@code
 * camunda.system.cpu-allocation.mode} is {@code fixed} and the tenant has an active local thread
 * group on this broker). Otherwise, requests run on the shared handler.
 */
@NullMarked
public final class TenantAwareActivateJobsHandler<T>
    implements ActivateJobsHandler<T>, CloseableSilently {

  private final ActivateJobsHandler<T> sharedHandler;
  private final TenantActorRegistry<ActivateJobsHandler<T>> tenantHandlers;

  public TenantAwareActivateJobsHandler(
      final ActivateJobsHandler<T> sharedHandler,
      final Function<String, ActivateJobsHandler<T>> tenantHandlerFactory,
      final String actorNamePrefix,
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider) {
    this.sharedHandler = Objects.requireNonNull(sharedHandler, "sharedHandler");
    Objects.requireNonNull(tenantHandlerFactory, "tenantHandlerFactory");
    wireNotificationRegistrar(sharedHandler);
    tenantHandlers =
        TenantActorRegistry.forHandlers(
            tenantSchedulingServiceProvider,
            actorNamePrefix,
            physicalTenantId -> {
              final var handler = tenantHandlerFactory.apply(physicalTenantId);
              wireNotificationRegistrar(handler);
              return handler;
            },
            TenantAwareActivateJobsHandler::onHandlerClosing);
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
    final var tenantHandler = tenantHandlers.getOrCreate(request.getPartitionGroup());
    final var handler = tenantHandler != null ? tenantHandler : sharedHandler;
    handler.activateJobs(request, responseObserver, setCancelHandler, requestTimeout);
  }

  /** Forwards cluster purge notifications to the shared handler and all active tenant handlers. */
  public void onClusterIncarnationChanged() {
    notifyIncarnationChanged(sharedHandler);
    tenantHandlers.forEachActive(TenantAwareActivateJobsHandler::notifyIncarnationChanged);
  }

  @Override
  public void close() {
    tenantHandlers.close();
  }

  private void wireNotificationRegistrar(final ActivateJobsHandler<T> handler) {
    if (handler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.setNotificationRegistrar(this::subscribeIfNeeded);
    }
  }

  private void subscribeIfNeeded(final String physicalTenantId) {
    if (!(sharedHandler instanceof LongPollingActivateJobsHandler<T> longPolling)) {
      return;
    }
    final var brokerClient = longPolling.brokerClient();
    brokerClient.subscribeJobAvailableNotification(
        LongPollingActivateJobsHandler.topic(physicalTenantId),
        this,
        jobType -> dispatchJobAvailableNotification(physicalTenantId, jobType));
    if (DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)) {
      brokerClient.subscribeJobAvailableNotification(
          LongPollingActivateJobsHandler.JOBS_AVAILABLE_TOPIC,
          this,
          jobType -> dispatchJobAvailableNotification(physicalTenantId, jobType));
    }
  }

  private void dispatchJobAvailableNotification(
      final String physicalTenantId, final String jobType) {
    final var tenantHandler = tenantHandlers.getActive(physicalTenantId);
    if (tenantHandler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.onJobAvailableNotification(physicalTenantId, jobType);
    }
    if (sharedHandler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.onJobAvailableNotification(physicalTenantId, jobType);
    }
  }

  private static <T> void notifyIncarnationChanged(final ActivateJobsHandler<T> handler) {
    if (handler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.onClusterIncarnationChanged();
    }
  }

  private static <T> void onHandlerClosing(final ActivateJobsHandler<T> handler) {
    if (handler instanceof LongPollingActivateJobsHandler<T> longPolling) {
      longPolling.onActorClosing();
    } else if (handler instanceof RoundRobinActivateJobsHandler<T> roundRobin) {
      roundRobin.onActorClosing();
    }
  }
}

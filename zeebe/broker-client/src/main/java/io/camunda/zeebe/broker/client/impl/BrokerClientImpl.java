/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.impl;

import static io.camunda.zeebe.util.Unit.unit;

import io.atomix.cluster.messaging.ClusterEventService;
import io.atomix.cluster.messaging.MessagingService;
import io.atomix.cluster.messaging.Subscription;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerClientRequestMetrics;
import io.camunda.zeebe.broker.client.api.BrokerResponseConsumer;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.transport.impl.AtomixClientTransportAdapter;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BrokerClientImpl implements BrokerClient {
  public static final Logger LOG = LoggerFactory.getLogger(BrokerClientImpl.class);

  private final BrokerTopologyManager topologyManager;
  private final BrokerRequestManager requestManager;
  private final Duration requestTimeout;
  private final BrokerClientRequestMetrics metrics;
  private final OpenTelemetry openTelemetry;
  private final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider;
  private final Map<String, TenantRequestManager> tenantRequestManagers = new ConcurrentHashMap<>();

  private volatile boolean isClosed;
  // Keyed by (topic, subscriber), not topic alone: topic-only would collapse distinct callers
  // (e.g. gRPC and REST gateways) onto one subscription, dropping every subscriber but the first.
  private final Map<TopicSubscriber, Subscription> jobAvailableSubscriptions =
      new ConcurrentHashMap<>();
  private final ClusterEventService eventService;
  private final ActorSchedulingService schedulingService;
  private final AtomixClientTransportAdapter atomixTransportAdapter;

  public BrokerClientImpl(
      final Duration requestTimeout,
      final MessagingService messagingService,
      final ClusterEventService eventService,
      final ActorSchedulingService schedulingService,
      final BrokerTopologyManager topologyManager,
      final BrokerClientRequestMetrics metrics) {
    this(
        requestTimeout,
        messagingService,
        eventService,
        schedulingService,
        topologyManager,
        metrics,
        OpenTelemetry.noop());
  }

  public BrokerClientImpl(
      final Duration requestTimeout,
      final MessagingService messagingService,
      final ClusterEventService eventService,
      final ActorSchedulingService schedulingService,
      final BrokerTopologyManager topologyManager,
      final BrokerClientRequestMetrics metrics,
      final OpenTelemetry openTelemetry) {
    this(
        requestTimeout,
        messagingService,
        eventService,
        schedulingService,
        ignored -> Optional.empty(),
        topologyManager,
        metrics,
        openTelemetry);
  }

  public BrokerClientImpl(
      final Duration requestTimeout,
      final MessagingService messagingService,
      final ClusterEventService eventService,
      final ActorSchedulingService schedulingService,
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final BrokerTopologyManager topologyManager,
      final BrokerClientRequestMetrics metrics,
      final OpenTelemetry openTelemetry) {
    this.eventService = eventService;
    this.schedulingService = schedulingService;
    this.requestTimeout = requestTimeout;
    this.metrics = metrics;
    this.openTelemetry = openTelemetry;
    this.tenantSchedulingServiceProvider = Objects.requireNonNull(tenantSchedulingServiceProvider);

    this.topologyManager = topologyManager;
    atomixTransportAdapter = new AtomixClientTransportAdapter(messagingService);
    requestManager =
        new BrokerRequestManager(
            atomixTransportAdapter,
            topologyManager,
            new RoundRobinDispatchStrategy(),
            requestTimeout,
            metrics,
            openTelemetry);
  }

  @Override
  public Collection<ActorFuture<Void>> start() {
    final var transportStarted = schedulingService.submitActor(atomixTransportAdapter);
    final var requestManagerStarted = schedulingService.submitActor(requestManager);
    return List.of(transportStarted, requestManagerStarted);
  }

  @Override
  public void close() {
    if (isClosed) {
      return;
    }

    isClosed = true;
    LOG.debug("Closing gateway broker client ...");

    final List<TenantRequestManager> tenantManagers;
    synchronized (tenantRequestManagers) {
      tenantManagers = List.copyOf(tenantRequestManagers.values());
      tenantRequestManagers.clear();
    }
    for (final var tenantManager : tenantManagers) {
      doAndLogException(tenantManager.manager()::closeAsync);
    }

    doAndLogException(requestManager::close);
    LOG.debug("request manager closed");

    doAndLogException(atomixTransportAdapter::close);
    LOG.debug("transport client closed");

    jobAvailableSubscriptions.values().forEach(Subscription::close);

    LOG.debug("Gateway broker client closed.");
  }

  @Override
  public <T> CompletableFuture<BrokerResponse<T>> sendRequest(final BrokerRequest<T> request) {
    return requestManagerFor(request).sendRequest(request);
  }

  @Override
  public <T> CompletableFuture<BrokerResponse<T>> sendRequest(
      final BrokerRequest<T> request, final Duration requestTimeout) {
    return requestManagerFor(request).sendRequest(request, requestTimeout);
  }

  @Override
  public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
      final BrokerRequest<T> request) {
    return requestManagerFor(request).sendRequestWithRetry(request);
  }

  @Override
  public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
      final BrokerRequest<T> request, final Duration requestTimeout) {
    return requestManagerFor(request).sendRequestWithRetry(request, requestTimeout);
  }

  @Override
  public <T> void sendRequestWithRetry(
      final BrokerRequest<T> request,
      final BrokerResponseConsumer<T> responseConsumer,
      final Consumer<Throwable> throwableConsumer) {
    requestManagerFor(request)
        .sendRequestWithRetry(request)
        .whenComplete(
            (response, error) -> {
              if (error != null) {
                throwableConsumer.accept(error);
              } else if (response.isResponse()) {
                responseConsumer.accept(response.getKey(), response.getResponseOrThrow());
              } else {
                throwableConsumer.accept(response.toException());
              }
            });
  }

  @Override
  public BrokerTopologyManager getTopologyManager() {
    return topologyManager;
  }

  @Override
  public void subscribeJobAvailableNotification(
      final String topic, final Object subscriber, final Consumer<String> handler) {
    jobAvailableSubscriptions.computeIfAbsent(
        new TopicSubscriber(topic, subscriber),
        k ->
            eventService
                .subscribe(
                    topic,
                    msg -> {
                      handler.accept((String) msg);
                      return CompletableFuture.completedFuture(unit());
                    })
                .join());
  }

  private BrokerRequestManager requestManagerFor(final BrokerRequest<?> request) {
    if (isClosed || !request.hasPartitionGroup()) {
      return requestManager;
    }
    final var physicalTenantId = request.getPartitionGroup();
    if (physicalTenantId == null) {
      return requestManager;
    }
    final var tenantScheduler =
        tenantSchedulingServiceProvider.apply(physicalTenantId).orElse(null);
    if (tenantScheduler == null) {
      return requestManager;
    }
    final var existing = tenantRequestManagers.get(physicalTenantId);
    if (existing != null
        && existing.scheduler() == tenantScheduler
        && !existing.manager().isActorClosed()) {
      return existing.manager();
    }
    return getOrCreateTenantRequestManager(physicalTenantId, tenantScheduler);
  }

  private BrokerRequestManager getOrCreateTenantRequestManager(
      final String physicalTenantId, final ActorSchedulingService tenantScheduler) {
    final TenantRequestManager replaced;
    final BrokerRequestManager selected;
    synchronized (tenantRequestManagers) {
      if (isClosed) {
        return requestManager;
      }
      final var existing = tenantRequestManagers.get(physicalTenantId);
      if (existing != null
          && existing.scheduler() == tenantScheduler
          && !existing.manager().isActorClosed()) {
        return existing.manager();
      }
      final var created =
          new BrokerRequestManager(
              atomixTransportAdapter,
              topologyManager,
              new RoundRobinDispatchStrategy(),
              requestTimeout,
              metrics,
              openTelemetry,
              physicalTenantId);
      try {
        tenantScheduler.submitActor(created);
      } catch (final IllegalStateException e) {
        LOG.debug(
            "Tenant gateway scheduler for '{}' is not running; falling back to shared request manager",
            physicalTenantId,
            e);
        return requestManager;
      }
      replaced =
          tenantRequestManagers.put(
              physicalTenantId, new TenantRequestManager(tenantScheduler, created));
      selected = created;
    }
    if (replaced != null) {
      doAndLogException(replaced.manager()::closeAsync);
    }
    return selected;
  }

  private void doAndLogException(final Runnable r) {
    try {
      r.run();
    } catch (final Exception e) {
      LOG.error("Exception when closing client. Ignoring", e);
    }
  }

  // Relies on subscriber's default (identity-based) equals/hashCode; a caller-side override to
  // content-based equality would silently collapse distinct subscribers again.
  private record TopicSubscriber(String topic, Object subscriber) {}

  private record TenantRequestManager(
      ActorSchedulingService scheduler, BrokerRequestManager manager) {}
}

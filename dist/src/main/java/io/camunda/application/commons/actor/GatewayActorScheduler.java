/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.actor;

import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.PoolListener;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The actor scheduler of the gateway side: the broker client and its topology manager, the job
 * stream client, and the gateway actors (gRPC and REST).
 *
 * <p>Which scheduler this is depends on the deployment:
 *
 * <ul>
 *   <li>Gateway next to the broker ({@code api.enabled} on a broker): a dedicated scheduler, so
 *       that the gateway request path does not compete with the partitions for the actor threads of
 *       the broker. Its CPU thread count is {@code camunda.api.grpc.management-threads}. The broker
 *       uses the same broker client for its own requests (checkpoints, rebalancing, scaling), so
 *       these requests also run on this scheduler.
 *   <li>All other cases (standalone gateway, broker without gateway): the only {@link
 *       ActorScheduler} of the process, shared with everything else.
 * </ul>
 *
 * <h2>Physical tenant CPU attribution ({@code cpu-allocation.mode: fixed})</h2>
 *
 * When a broker runs with the embedded gateway enabled and {@code
 * camunda.system.cpu-allocation.mode=fixed}, {@link #tenantScheduler(String)} lazily creates one
 * dedicated gateway {@link ActorScheduler} per physical tenant that has an active local {@link
 * ThreadGroup} in {@link PhysicalTenantActorSchedulers}. Its threads run in a child {@link
 * ThreadGroup} of {@code physical-tenant-<id>}, so {@link
 * io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler} charges their CPU time to the tenant's
 * existing CPU budget without a second or nested registration, while keeping the gateway request
 * path isolated from the tenant's partition threads.
 *
 * <p>Tenant-facing gateway actors ({@code BrokerRequestManager}, gRPC and REST {@code
 * ActivateJobsHandler}, REST {@code LongPollingActivateProbesHandler}, and gRPC {@code
 * StreamJobsHandler}) run on the tenant's gateway scheduler when present. Shared cluster-wide
 * actors ({@code BrokerTopologyManagerImpl}, {@code AtomixClientTransportAdapter}, {@code
 * ClientStreamServiceImpl}, broker control-plane requests, and gateway requests for tenants without
 * local replicas on this broker) stay on {@link #scheduler()} as uncharged shared headroom.
 *
 * <p>When {@code camunda.system.cpu-allocation.mode=none} (or in a standalone gateway), {@link
 * #tenantScheduler(String)} always returns {@link Optional#empty()} and all gateway actors stay on
 * the single shared {@link #scheduler()}.
 *
 * <h2>Why a holder and not a second {@link ActorScheduler} bean</h2>
 *
 * The broker and the gateway live in one Spring context, so a second {@link ActorScheduler} bean
 * would make every injection by type ambiguous.
 *
 * <p>Gateway-side components inject this type and use {@link #scheduler()} and {@link
 * #tenantScheduler(String)}. Broker-side components inject {@link ActorScheduler} directly.
 */
@NullMarked
public final class GatewayActorScheduler implements CloseableSilently {

  private static final Logger LOGGER = LoggerFactory.getLogger(GatewayActorScheduler.class);
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

  private final ActorScheduler scheduler;
  private final boolean dedicated;
  private final @Nullable PhysicalTenantActorSchedulers tenantSchedulers;
  private final @Nullable BiFunction<String, ThreadGroup, ActorScheduler> tenantSchedulerFactory;
  private final @Nullable PoolListener poolListener;
  private final Map<String, TenantGatewayScheduler> perTenantSchedulers = new ConcurrentHashMap<>();
  private volatile boolean closed;

  private GatewayActorScheduler(
      final ActorScheduler scheduler,
      final boolean dedicated,
      final @Nullable PhysicalTenantActorSchedulers tenantSchedulers,
      final @Nullable BiFunction<String, ThreadGroup, ActorScheduler> tenantSchedulerFactory) {
    this.scheduler = scheduler;
    this.dedicated = dedicated;
    this.tenantSchedulers = tenantSchedulers;
    this.tenantSchedulerFactory = tenantSchedulerFactory;
    if (tenantSchedulers != null && tenantSchedulerFactory != null) {
      poolListener = this::onTenantPoolChanged;
      tenantSchedulers.addPoolListener(poolListener);
    } else {
      poolListener = null;
    }
  }

  /** Uses the scheduler of the process. Closing this instance does not close the scheduler. */
  public static GatewayActorScheduler shared(final ActorScheduler scheduler) {
    return new GatewayActorScheduler(scheduler, false, null, null);
  }

  /** Uses a scheduler only for the gateway side. Closing this instance closes the scheduler. */
  static GatewayActorScheduler dedicated(final ActorScheduler scheduler) {
    return new GatewayActorScheduler(scheduler, true, null, null);
  }

  /**
   * Uses a dedicated shared gateway scheduler plus lazy per-tenant gateway schedulers attached to
   * each active tenant's {@link ThreadGroup}. Closing this instance closes all owned schedulers.
   */
  static GatewayActorScheduler dedicatedWithTenantPools(
      final ActorScheduler scheduler,
      final PhysicalTenantActorSchedulers tenantSchedulers,
      final BiFunction<String, ThreadGroup, ActorScheduler> tenantSchedulerFactory) {
    Objects.requireNonNull(scheduler, "scheduler");
    Objects.requireNonNull(tenantSchedulers, "tenantSchedulers");
    Objects.requireNonNull(tenantSchedulerFactory, "tenantSchedulerFactory");
    return new GatewayActorScheduler(scheduler, true, tenantSchedulers, tenantSchedulerFactory);
  }

  public ActorScheduler scheduler() {
    return scheduler;
  }

  /**
   * Returns the dedicated gateway scheduler for {@code physicalTenantId} if per-tenant gateway
   * pools are enabled and the tenant has an active local {@link ThreadGroup} on this broker.
   * Returns {@link Optional#empty()} otherwise, so callers fall back to {@link #scheduler()}.
   */
  public Optional<ActorSchedulingService> tenantScheduler(final String physicalTenantId) {
    if (closed || tenantSchedulers == null || tenantSchedulerFactory == null) {
      return Optional.empty();
    }
    final var tenantGroup = tenantSchedulers.threadGroupOf(physicalTenantId).orElse(null);
    if (tenantGroup == null) {
      return Optional.empty();
    }
    final var existing = perTenantSchedulers.get(physicalTenantId);
    if (existing != null && existing.parentGroup() == tenantGroup) {
      return Optional.of(existing.schedulingService());
    }
    return createOrReplaceTenantScheduler(physicalTenantId, tenantGroup);
  }

  @Override
  public void close() {
    final List<TenantGatewayScheduler> tenantPools;
    synchronized (this) {
      closed = true;
      tenantPools = List.copyOf(perTenantSchedulers.values());
      perTenantSchedulers.clear();
    }
    if (tenantSchedulers != null && poolListener != null) {
      tenantSchedulers.removePoolListener(poolListener);
    }
    for (final var tenantPool : tenantPools) {
      tenantPool.schedulingService().retireAndStop();
    }
    if (!dedicated) {
      return;
    }

    try {
      scheduler.close();
    } catch (final Exception e) {
      LOGGER.warn("Failed to close the actor scheduler of the gateway", e);
    }
  }

  private Optional<ActorSchedulingService> createOrReplaceTenantScheduler(
      final String physicalTenantId, final ThreadGroup expectedGroup) {
    final TenantGatewayScheduler replaced;
    final ActorSchedulingService selected;
    synchronized (this) {
      if (closed || tenantSchedulers == null || tenantSchedulerFactory == null) {
        return Optional.empty();
      }
      final var currentGroup = tenantSchedulers.threadGroupOf(physicalTenantId).orElse(null);
      if (currentGroup != expectedGroup) {
        return Optional.empty();
      }
      final var existing = perTenantSchedulers.get(physicalTenantId);
      if (existing != null && existing.parentGroup() == currentGroup) {
        return Optional.of(existing.schedulingService());
      }
      final var created = tenantSchedulerFactory.apply(physicalTenantId, currentGroup);
      created.start();
      final var schedulingService = new TenantSchedulingService(created);
      replaced =
          perTenantSchedulers.put(
              physicalTenantId, new TenantGatewayScheduler(currentGroup, schedulingService));
      selected = schedulingService;
    }
    if (replaced != null) {
      replaced.schedulingService().retireAndStop();
    }
    return Optional.of(selected);
  }

  private void onTenantPoolChanged(final String physicalTenantId) {
    if (tenantSchedulers == null) {
      return;
    }
    final TenantGatewayScheduler removed;
    synchronized (this) {
      final var currentGroup = tenantSchedulers.threadGroupOf(physicalTenantId).orElse(null);
      final var existing = perTenantSchedulers.get(physicalTenantId);
      if (existing != null && existing.parentGroup() != currentGroup) {
        removed = perTenantSchedulers.remove(physicalTenantId);
      } else {
        removed = null;
      }
    }
    if (removed != null) {
      removed.schedulingService().retireAndStop();
    }
  }

  private static void stopQuietly(final ActorScheduler tenantScheduler) {
    try {
      tenantScheduler.stop().orTimeout(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS).join();
    } catch (final Exception e) {
      LOGGER.warn("Failed to stop a per-tenant gateway actor scheduler", e);
    }
  }

  private record TenantGatewayScheduler(
      ThreadGroup parentGroup, TenantSchedulingService schedulingService) {}

  /**
   * Tracks actors submitted to a per-tenant gateway {@link ActorScheduler} so they are explicitly
   * closed (running {@code onActorClosing()}) before the scheduler stops.
   */
  private static final class TenantSchedulingService implements ActorSchedulingService {

    private final ActorScheduler delegate;
    private final Set<Actor> submittedActors = ConcurrentHashMap.newKeySet();
    private volatile boolean retiring;

    private TenantSchedulingService(final ActorScheduler delegate) {
      this.delegate = delegate;
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor) {
      return submit(actor, () -> delegate.submitActor(actor));
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor, final SchedulingHints schedulingHints) {
      return submit(actor, () -> delegate.submitActor(actor, schedulingHints));
    }

    private ActorFuture<Void> submit(
        final Actor actor, final java.util.function.Supplier<ActorFuture<Void>> submitter) {
      if (retiring) {
        throw new IllegalStateException("Tenant gateway scheduler is retiring");
      }
      submittedActors.removeIf(Actor::isActorClosed);
      submittedActors.add(actor);
      if (retiring) {
        submittedActors.remove(actor);
        throw new IllegalStateException("Tenant gateway scheduler is retiring");
      }
      try {
        return submitter.get();
      } catch (final RuntimeException e) {
        submittedActors.remove(actor);
        throw e;
      }
    }

    private void retireAndStop() {
      retiring = true;
      final var closeFutures = new ArrayList<CompletableFuture<Void>>();
      for (final var actor : List.copyOf(submittedActors)) {
        submittedActors.remove(actor);
        if (!actor.isActorClosed()) {
          try {
            closeFutures.add(actor.closeAsync().toCompletableFuture());
          } catch (final Exception e) {
            LOGGER.debug("Failed to close tenant gateway actor '{}'", actor.getName(), e);
          }
        }
      }
      if (!closeFutures.isEmpty()) {
        try {
          CompletableFuture.allOf(closeFutures.toArray(CompletableFuture[]::new))
              .orTimeout(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
              .join();
        } catch (final Exception e) {
          LOGGER.warn("Timed out waiting for tenant gateway actors to close", e);
        }
      }
      stopQuietly(delegate);
    }
  }
}

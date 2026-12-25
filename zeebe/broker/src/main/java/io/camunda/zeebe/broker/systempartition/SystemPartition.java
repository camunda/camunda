/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionManagementService;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory.PartitionSettings;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.HealthMetrics;
import io.camunda.zeebe.broker.system.monitoring.HealthTreeMetrics;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.db.impl.rocksdb.RocksDBSnapshotFileInfoProvider;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.health.CriticalComponentsHealthMonitor;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitor;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The system partition is a Raft partition of its own, replicated on every broker and separate from
 * the data partitions. It runs no stream processor, no exporters and no state database.
 *
 * <p>It is the only partition of its own partition group, so its data directory ({@code
 * <data>/_system/partitions/0}) and its Raft message subjects ({@code _system-partition-0-*}) are
 * apart from the ones of the data partitions.
 *
 * <p>Its health is the health of its components, of which there is only the Raft replica so far,
 * and it is reported as a partition of the broker.
 */
@NullMarked
public final class SystemPartition extends Actor implements HealthMonitorable, FailureListener {
  public static final PartitionId PARTITION_ID =
      new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0);

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private final RaftPartition raftPartition;
  private final Map<MemberId, Type> memberTypes;
  private final FileBasedSnapshotStore snapshotStore;
  private final MeterRegistry meterRegistry;
  private final BrokerHealthCheckService brokerHealthCheckService;
  private final SystemPartitionRolePublisher rolePublisher;
  private final HealthMonitor healthMonitor;
  private final HealthMetrics healthMetrics;
  // only accessed by start and stop, which run on the concurrency control of the caller
  private boolean actorSubmitted;
  // the replica had a role, and the broker health knows the partition: written on the Raft thread
  // and the caller of attachHealth, each before it reads the other, so that one of them reports
  private volatile boolean installed;
  private volatile boolean healthAttached;

  private SystemPartition(
      final RaftPartition raftPartition,
      final Map<MemberId, Type> memberTypes,
      final FileBasedSnapshotStore snapshotStore,
      final MeterRegistry meterRegistry,
      final BrokerHealthCheckService brokerHealthCheckService,
      final SystemPartitionRolePublisher rolePublisher) {
    super("SystemPartition", PARTITION_ID);
    this.raftPartition = raftPartition;
    this.memberTypes = memberTypes;
    this.snapshotStore = snapshotStore;
    this.meterRegistry = meterRegistry;
    this.brokerHealthCheckService = brokerHealthCheckService;
    this.rolePublisher = rolePublisher;
    healthMonitor =
        new CriticalComponentsHealthMonitor(
            componentName(),
            actor,
            new HealthTreeMetrics(meterRegistry),
            Optional.of(brokerHealthCheckService.componentName()),
            LOG);
    healthMetrics = new HealthMetrics(meterRegistry);
    healthMetrics.setUnhealthy();
  }

  /**
   * Creates the system partition of this broker without starting it.
   *
   * @param topologyManager the topology of the system partition group, in which the role of this
   *     broker's replica is published; the caller runs it
   */
  public static SystemPartition create(
      final BrokerCfg brokerCfg,
      final MeterRegistry brokerMeterRegistry,
      final BrokerHealthCheckService brokerHealthCheckService,
      final TopologyManagerImpl topologyManager) {
    final var memberTypes = SystemPartitionMembers.memberTypes(brokerCfg);
    final var metadata = SystemPartitionMembers.metadata(memberTypes);
    final var localMember = brokerCfg.getCluster().getMemberId();
    LOG.info(
        "Bootstrapping the system partition with members {} ({} voters)",
        new TreeMap<>(memberTypes),
        Collections.frequency(memberTypes.values(), Type.ACTIVE));
    if (!metadata.members().contains(localMember)) {
      throw new IllegalArgumentException(
          ("Expected broker %s to be a member of the system partition, but its members are %s;"
                  + " check the node id against the cluster size")
              .formatted(localMember, metadata.members()));
    }

    final var directory =
        RaftPartitionFactory.getPartitionDirectory(
            PARTITION_ID, brokerCfg.getData().getDirectory());
    try {
      FileUtil.ensureDirectoryExists(directory);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }

    final var meterRegistry =
        MicrometerUtil.wrap(brokerMeterRegistry, PartitionKeyNames.tags(PARTITION_ID));
    try {
      final var systemPartitionCfg = brokerCfg.getCluster().getSystemPartition();
      final var raftPartition =
          new RaftPartitionFactory(brokerCfg)
              .createRaftPartition(
                  metadata,
                  directory,
                  meterRegistry,
                  new PartitionSettings(
                      systemPartitionCfg.getLogSegmentSize().toBytes(),
                      systemPartitionCfg.getElectionTimeout(),
                      systemPartitionCfg.getHeartbeatInterval(),
                      systemPartitionCfg.isPriorityElectionEnabled(),
                      true));
      // Raft needs a snapshot store to start. Nothing takes a snapshot of the system partition yet.
      final var snapshotStore =
          new FileBasedSnapshotStore(
              brokerCfg.getCluster().getNodeId(),
              PARTITION_ID,
              directory,
              new RocksDBSnapshotFileInfoProvider(),
              meterRegistry);

      return new SystemPartition(
          raftPartition,
          memberTypes,
          snapshotStore,
          meterRegistry,
          brokerHealthCheckService,
          new SystemPartitionRolePublisher(topologyManager));
    } catch (final RuntimeException e) {
      MicrometerUtil.close(meterRegistry);
      throw e;
    }
  }

  /**
   * Starts the Raft replica of this broker. The returned future completes once the replica is
   * bootstrapped locally, without waiting for it to catch up with a leader: that needs a quorum of
   * brokers, which may still be starting.
   *
   * <p>The start does not touch the health of the broker, so that it can run before the health
   * check service: {@link #attachHealth()} adds the partition to it later.
   */
  public ActorFuture<@Nullable Void> start(
      final ActorSchedulingService schedulingService,
      final PartitionManagementService managementService,
      final ConcurrencyControl concurrencyControl) {
    final ActorFuture<@Nullable Void> started = concurrencyControl.createFuture();
    // before the bootstrap, so that the first role of the replica is not missed
    raftPartition.addRoleChangeListener(this::onNewRaftRole);

    concurrencyControl.runOnCompletion(
        schedulingService.submitActor(snapshotStore, SchedulingHints.ioBound()),
        (ok, storeError) -> {
          if (storeError != null) {
            failStart(started, storeError, concurrencyControl);
            return;
          }

          final CompletableFuture<RaftPartition> joined;
          try {
            joined = raftPartition.bootstrap(managementService, snapshotStore, memberTypes);
          } catch (final RuntimeException e) {
            failStart(started, e, concurrencyControl);
            return;
          }

          // Not part of the start: this future completes once the replica is ready, which needs a
          // quorum of brokers that may still be starting, so failing the start from here would stop
          // a partition that already started. It only fails when the replica leaves the group
          // before it is ready.
          joined.whenCompleteAsync(
              (partition, error) -> {
                if (error != null) {
                  LOG.error("Failed to join the replication group of the system partition", error);
                }
              },
              concurrencyControl);

          concurrencyControl.runOnCompletion(
              schedulingService.submitActor(this),
              (submitted, actorError) -> {
                if (actorError != null) {
                  failStart(started, actorError, concurrencyControl);
                  return;
                }
                actorSubmitted = true;
                started.complete(null);
              });
        });
    return started;
  }

  /** Stops the Raft replica of this broker and releases its resources. */
  public ActorFuture<@Nullable Void> stop(final ConcurrencyControl concurrencyControl) {
    final ActorFuture<@Nullable Void> stopped = concurrencyControl.createFuture();

    final ActorFuture<Void> actorClosed =
        actorSubmitted ? closeAsync() : CompletableActorFuture.completed();
    concurrencyControl.runOnCompletion(
        actorClosed,
        (ok, actorError) ->
            raftPartition
                .close()
                .whenCompleteAsync(
                    (closed, raftError) ->
                        concurrencyControl.runOnCompletion(
                            snapshotStore.closeAsync(),
                            (storeClosed, storeError) -> {
                              MicrometerUtil.close(meterRegistry);
                              complete(stopped, firstNonNull(actorError, raftError, storeError));
                            }),
                    concurrencyControl));
    return stopped;
  }

  public RaftPartition raftPartition() {
    return raftPartition;
  }

  /**
   * Adds the partition to the health and the readiness of the broker. Call it once the health check
   * service runs, which drops calls made before: from then on the broker is only ready once the
   * replica has a Raft role, also when the replica had it before this call.
   */
  public void attachHealth() {
    brokerHealthCheckService.registerSystemPartition(PARTITION_ID);
    brokerHealthCheckService.registerMonitoredPartition(PARTITION_ID.number(), this);
    healthAttached = true;
    if (installed) {
      brokerHealthCheckService.onSystemPartitionInstalled(PARTITION_ID);
    }
  }

  /** Removes the partition from the health and the readiness of the broker. */
  public void detachHealth() {
    healthAttached = false;
    brokerHealthCheckService.removeMonitoredPartition(this);
    brokerHealthCheckService.unregisterSystemPartition(PARTITION_ID);
  }

  /** Adds a component that runs on the replica, such as the meta store, to its health. */
  public void registerHealthComponent(final HealthMonitorable component) {
    actor.run(() -> healthMonitor.registerComponent(component));
  }

  /** Removes a component that was added with {@link #registerHealthComponent}. */
  public void removeHealthComponent(final HealthMonitorable component) {
    actor.run(() -> healthMonitor.removeComponent(component));
  }

  @Override
  protected void onActorStarted() {
    healthMonitor.startMonitoring();
    // jobs that an actor submits to itself run last-in first-out: the listener is added before the
    // component is registered, so that the health metric gets the first report of the replica
    healthMonitor.registerComponent(raftPartition);
    healthMonitor.addFailureListener(this);
  }

  @Override
  protected void onActorClosing() {
    healthMonitor.removeComponent(raftPartition);
  }

  @Override
  public String componentName() {
    // the name under which the broker waits for the partitions it has to install
    return ZeebePartition.componentName(PARTITION_ID);
  }

  @Override
  public HealthReport getHealthReport() {
    return healthMonitor.getHealthReport();
  }

  @Override
  public void addFailureListener(final FailureListener failureListener) {
    // like a data partition: the listener gets the current report on registration, so a change
    // between the broker reading the health and registering is not missed
    actor.run(
        () -> {
          healthMonitor.addFailureListener(failureListener);
          // the same dispatch as for a change, so DEAD is unrecoverable and UNKNOWN is ignored
          failureListener.onHealthReport(healthMonitor.getHealthReport());
        });
  }

  @Override
  public void removeFailureListener(final FailureListener failureListener) {
    healthMonitor.removeFailureListener(failureListener);
  }

  @Override
  public void onFailure(final HealthReport report) {
    healthMetrics.setUnhealthy();
  }

  @Override
  public void onRecovered(final HealthReport report) {
    healthMetrics.setHealthy();
  }

  @Override
  public void onUnrecoverableFailure(final HealthReport report) {
    healthMetrics.setDead();
  }

  private void onNewRaftRole(final Role role, final long term) {
    rolePublisher.onNewRole(role, term);
    // a passive member never becomes a follower: its replica is installed once it is passive
    if (role == Role.LEADER || role == Role.FOLLOWER || role == Role.PASSIVE) {
      installed = true;
      if (healthAttached) {
        brokerHealthCheckService.onSystemPartitionInstalled(PARTITION_ID);
      }
    }
  }

  private void failStart(
      final ActorFuture<@Nullable Void> started,
      final Throwable error,
      final ConcurrencyControl concurrencyControl) {
    concurrencyControl.runOnCompletion(
        stop(concurrencyControl), (stopped, stopError) -> started.completeExceptionally(error));
  }

  private static @Nullable Throwable firstNonNull(final @Nullable Throwable... errors) {
    for (final var error : errors) {
      if (error != null) {
        return error;
      }
    }
    return null;
  }

  private static void complete(
      final ActorFuture<@Nullable Void> future, final @Nullable Throwable error) {
    if (error != null) {
      future.completeExceptionally(error);
    } else {
      future.complete(null);
    }
  }
}

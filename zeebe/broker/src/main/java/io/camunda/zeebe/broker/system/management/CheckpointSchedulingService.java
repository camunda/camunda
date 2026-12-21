/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.management;

import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEvent.Type;
import io.atomix.cluster.ClusterMembershipEventListener;
import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.backup.client.api.BackupRequestHandler;
import io.camunda.zeebe.backup.common.CheckpointIdGenerator;
import io.camunda.zeebe.backup.retention.BackupRetention;
import io.camunda.zeebe.backup.schedule.CheckpointScheduler;
import io.camunda.zeebe.backup.schedule.Schedule;
import io.camunda.zeebe.backup.schedule.Schedule.IntervalSchedule;
import io.camunda.zeebe.backup.schedule.Schedule.NoneSchedule;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreFactory;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreType;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.AllCompletedFutureConsumer;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the scheduled checkpoint/backup and backup retention jobs of every physical tenant this
 * broker runs. Each tenant brings its own backup configuration, so it gets its own {@link
 * CheckpointScheduler} and {@link BackupRetention} actors, targeting only that tenant's partitions
 * and writing to only that tenant's backup store.
 *
 * <p>The jobs are cluster-wide singletons: they run on the member with the lowest id, and all
 * tenants' jobs are started and stopped together as membership changes.
 */
public class CheckpointSchedulingService extends Actor implements ClusterMembershipEventListener {

  private static final Logger LOG = LoggerFactory.getLogger(CheckpointSchedulingService.class);

  private final ClusterMembershipService membershipService;
  private final Map<String, BackupCfg> backupCfgByPhysicalTenant;
  private final ActorSchedulingService actorScheduler;
  private final MeterRegistry meterRegistry;
  private final BrokerClient brokerClient;
  private final List<PhysicalTenantSchedulers> tenantSchedulers = new ArrayList<>();
  private boolean stoppingSchedulers;

  public CheckpointSchedulingService(
      final ClusterMembershipService membershipService,
      final ActorSchedulingService actorScheduler,
      final Map<String, BackupCfg> backupCfgByPhysicalTenant,
      final BrokerClient brokerClient,
      final MeterRegistry meterRegistry) {
    this.membershipService = membershipService;
    this.actorScheduler = actorScheduler;
    this.backupCfgByPhysicalTenant = new LinkedHashMap<>(backupCfgByPhysicalTenant);
    this.meterRegistry = meterRegistry;
    this.brokerClient = brokerClient;
  }

  @Override
  protected void onActorStarting() {
    backupCfgByPhysicalTenant.forEach(
        (physicalTenantId, backupCfg) -> {
          if (shouldRegisterRetentionJob(backupCfg)
              && backupCfg.getStore() == BackupStoreType.NONE) {
            throw new IllegalStateException(
                "No backup store configured for physical tenant " + physicalTenantId);
          }
        });
  }

  @Override
  protected void onActorStarted() {
    membershipService.addListener(this);
    reconcileSchedulers();
  }

  @Override
  protected void onActorCloseRequested() {
    membershipService.removeListener(this);
    stopSchedulers();
  }

  @Override
  public boolean isRelevant(final ClusterMembershipEvent event) {
    return event.type() == Type.MEMBER_ADDED || event.type() == Type.MEMBER_REMOVED;
  }

  @Override
  public void event(final ClusterMembershipEvent event) {
    actor.run(this::reconcileSchedulers);
  }

  private void reconcileSchedulers() {
    if (stoppingSchedulers) {
      // Once the old actors have closed we check the latest membership again.
      return;
    }
    final var localMemberId = membershipService.getLocalMember().id();
    membershipService.getMembers().stream()
        .min(Comparator.comparing(Member::id, MemberId::compareTo))
        .ifPresent(
            lowestMember -> {
              if (lowestMember.id().equals(localMemberId)) {
                startSchedulers();
              } else {
                stopSchedulers();
              }
            });
  }

  private @Nullable PhysicalTenantSchedulers createSchedulers(
      final String physicalTenantId, final BackupCfg backupCfg) {
    Schedule checkpointSchedule = null;
    Schedule backupSchedule = null;
    if (backupCfg.getCheckpointInterval() != null && !backupCfg.getCheckpointInterval().isZero()) {
      checkpointSchedule = new IntervalSchedule(backupCfg.getCheckpointInterval());
    }
    if (!(backupCfg.getSchedule() instanceof NoneSchedule)) {
      backupSchedule = backupCfg.getSchedule();
    }
    final var withRetention = shouldRegisterRetentionJob(backupCfg);

    if (checkpointSchedule == null && backupSchedule == null && !withRetention) {
      return null;
    }

    // Every tenant reports its metrics under the same names, so they are told apart by the tenant
    // tag that this wrapped registry stamps on all of them.
    final var tenantMeterRegistry =
        MicrometerUtil.wrap(
            meterRegistry, Tags.of(PartitionKeyNames.PHYSICAL_TENANT.asString(), physicalTenantId));

    CheckpointScheduler checkpointScheduler = null;
    if (checkpointSchedule != null || backupSchedule != null) {
      final var backupRequestHandler =
          new BackupRequestHandler(brokerClient, new CheckpointIdGenerator(backupCfg.getOffset()));
      checkpointScheduler =
          new CheckpointScheduler(
              physicalTenantId,
              checkpointSchedule,
              backupSchedule,
              backupRequestHandler,
              brokerClient.getTopologyManager(),
              tenantMeterRegistry);
    }

    BackupRetention backupRetentionJob = null;
    if (withRetention) {
      final var retentionCfg = backupCfg.getRetention();
      backupRetentionJob =
          new BackupRetention(
              physicalTenantId,
              () -> Objects.requireNonNull(BackupStoreFactory.createStore(backupCfg)),
              brokerClient,
              retentionCfg.getCleanupSchedule(),
              retentionCfg.getWindow(),
              brokerClient.getTopologyManager(),
              tenantMeterRegistry);
    }

    return new PhysicalTenantSchedulers(
        physicalTenantId, tenantMeterRegistry, checkpointScheduler, backupRetentionJob);
  }

  private void startSchedulers() {
    if (!tenantSchedulers.isEmpty()) {
      return;
    }
    backupCfgByPhysicalTenant.forEach(
        (physicalTenantId, backupCfg) -> {
          final var schedulers = createSchedulers(physicalTenantId, backupCfg);
          if (schedulers != null) {
            tenantSchedulers.add(schedulers);
          }
        });
    schedulerActors()
        .forEach(actor -> actorScheduler.submitActor(actor, SchedulingHints.ioBound()));
  }

  private void stopSchedulers() {
    if (stoppingSchedulers || tenantSchedulers.isEmpty()) {
      return;
    }
    stoppingSchedulers = true;
    final var actors = schedulerActors();
    final var allClosed =
        new AllCompletedFutureConsumer<Void>(actors.size(), this::onSchedulersStopped);
    for (final var scheduler : actors) {
      actor.runOnCompletionBlockingCurrentPhase(scheduler.closeAsync(), allClosed);
    }
  }

  private void onSchedulersStopped(final @Nullable Throwable error) {
    if (error != null) {
      LOG.error("Failed to close checkpoint scheduling actors", error);
    }
    closeMeterRegistries();
    tenantSchedulers.clear();
    stoppingSchedulers = false;
    if (!isActorClosed()) {
      reconcileSchedulers();
    }
  }

  /** All physical tenants' scheduling actors, in configuration order. */
  @VisibleForTesting
  List<Actor> schedulerActors() {
    return tenantSchedulers.stream().flatMap(schedulers -> schedulers.actors().stream()).toList();
  }

  private void closeMeterRegistries() {
    tenantSchedulers.forEach(schedulers -> MicrometerUtil.close(schedulers.meterRegistry()));
  }

  private boolean shouldRegisterRetentionJob(final BackupCfg backupCfg) {
    final var retentionCfg = backupCfg.getRetention();
    return retentionCfg.getWindow() != null
        && !retentionCfg.getWindow().isZero()
        && retentionCfg.getCleanupSchedule() != null
        && !(retentionCfg.getCleanupSchedule() instanceof NoneSchedule);
  }

  /**
   * The scheduling actors of a single physical tenant, along with the registry they report to. A
   * tenant may have only one of the two, depending on what its backup configuration asks for.
   */
  private record PhysicalTenantSchedulers(
      String physicalTenantId,
      MeterRegistry meterRegistry,
      @Nullable CheckpointScheduler checkpointScheduler,
      @Nullable BackupRetention backupRetentionJob) {

    List<Actor> actors() {
      final List<Actor> actors = new ArrayList<>(2);
      if (checkpointScheduler != null) {
        actors.add(checkpointScheduler);
      }
      if (backupRetentionJob != null) {
        actors.add(backupRetentionJob);
      }
      return actors;
    }
  }
}

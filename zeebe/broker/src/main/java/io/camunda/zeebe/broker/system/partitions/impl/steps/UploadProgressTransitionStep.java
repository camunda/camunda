/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.backup.upload.UploadProgressBroadcaster;
import io.camunda.zeebe.broker.backup.upload.UploadProgressDistributionService;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;

/**
 * Installs a fresh one-shot {@link UploadProgressDistributionService} actor per role/term
 * transition when {@code log-upload-interval} is configured, keeping the partition's local {@link
 * io.camunda.zeebe.backup.upload.UploadProgress} intact across role changes.
 *
 * <p>Ordered before {@link BackupServiceTransitionStep} and {@link
 * SnapshotDirectorPartitionTransitionStep} so upload progress replication is active before backup
 * and snapshot directors start.
 */
public final class UploadProgressTransitionStep implements PartitionTransitionStep {

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var service = context.getUploadProgressDistributionService();
    if (service != null) {
      context.setUploadProgressBroadcaster(UploadProgressBroadcaster.noop());
      return service
          .closeAsync()
          .thenApply(
              ignored -> {
                context.setUploadProgressDistributionService(null);
                return null;
              });
    }
    return CompletableActorFuture.completed(null);
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var logUploadInterval =
        context.getBrokerCfg().getData().getBackup().getLogUploadInterval();
    if (logUploadInterval == null || targetRole == Role.INACTIVE) {
      return CompletableActorFuture.completed(null);
    }

    final var raftPartition = context.getRaftPartition();
    final var service =
        new UploadProgressDistributionService(
            context.partitionId(),
            term,
            () -> raftPartition != null ? Math.max(term, raftPartition.term()) : term,
            targetRole,
            context.getUploadProgress(),
            context.getMessagingService(),
            UploadProgressDistributionService.distributionIntervalFor(logUploadInterval));
    return context
        .getActorSchedulingService()
        .submitActor(service, SchedulingHints.ioBound())
        .thenApply(
            ignored -> {
              context.setUploadProgressDistributionService(service);
              context.setUploadProgressBroadcaster(
                  targetRole == Role.LEADER ? service : UploadProgressBroadcaster.noop());
              return null;
            });
  }

  @Override
  public String getName() {
    return "UploadProgress";
  }
}

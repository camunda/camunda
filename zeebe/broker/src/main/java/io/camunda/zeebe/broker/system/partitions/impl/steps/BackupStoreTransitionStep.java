/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.util.Objects;
import java.util.function.Consumer;

public final class BackupStoreTransitionStep implements PartitionTransitionStep {

  private final TenantBackupStore tenantBackupStore;
  private final Consumer<ThreadGroup> tenantThreadGroupRecorder;

  public BackupStoreTransitionStep(final TenantBackupStore tenantBackupStore) {
    this(tenantBackupStore, ignored -> {});
  }

  public BackupStoreTransitionStep(
      final TenantBackupStore tenantBackupStore,
      final Consumer<ThreadGroup> tenantThreadGroupRecorder) {
    this.tenantBackupStore = Objects.requireNonNull(tenantBackupStore, "tenantBackupStore");
    this.tenantThreadGroupRecorder =
        Objects.requireNonNull(tenantThreadGroupRecorder, "tenantThreadGroupRecorder");
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    if (context.getBackupStore() != null
        && shouldCloseOnTransition(context.getCurrentRole(), targetRole)) {
      // Detach from this partition without closing the tenant-shared BackupStore; the shared store
      // is closed once when the tenant's PartitionManager stops.
      context.setBackupStore(null);
      context.setCheckpointProcessor(null);
    }
    return CompletableActorFuture.completed(null);
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var threadGroup = Thread.currentThread().getThreadGroup();
    if (threadGroup != null) {
      tenantThreadGroupRecorder.accept(threadGroup);
    }

    final ActorFuture<Void> installed = context.getConcurrencyControl().createFuture();

    if (targetRole != Role.INACTIVE
        && (shouldInstallOnTransition(context.getCurrentRole(), targetRole)
            || context.getBackupStore() == null)) {
      final var backupCfg = context.getBrokerCfg().getData().getBackup();
      tenantBackupStore
          .acquire(backupCfg)
          .whenCompleteAsync(
              (store, err) -> {
                if (err != null) {
                  context.setBackupStore(null);
                  installed.completeExceptionally(err);
                } else {
                  context.setBackupStore(store);
                  installed.complete(null);
                }
              },
              context.getConcurrencyControl());
    } else {
      installed.complete(null);
    }
    return installed;
  }

  @Override
  public String getName() {
    return "BackupStore";
  }

  private boolean shouldInstallOnTransition(final Role currentRole, final Role targetRole) {
    return targetRole == Role.LEADER
        || (targetRole == Role.FOLLOWER && currentRole != Role.CANDIDATE)
        || (targetRole == Role.CANDIDATE && currentRole != Role.FOLLOWER);
  }

  private boolean shouldCloseOnTransition(final Role currentRole, final Role targetRole) {
    return shouldInstallOnTransition(currentRole, targetRole) || targetRole == Role.INACTIVE;
  }
}

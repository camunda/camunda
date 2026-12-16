/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.LongSupplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The health and the readiness of the meta store on this replica, for the broker's health
 * monitoring. The store is healthy while its state machine applies the log: a view that has stalled
 * is unhealthy, a closed one is dead. It is ready as {@link MetaStoreStateMachine#isReady} defines
 * it, which does not mean caught up. The readiness of the store does not gate the readiness of the
 * broker.
 */
@NullMarked
public final class MetaStoreHealth implements HealthMonitorable {
  private final MetaStoreStateMachine machine;
  private final LongSupplier leaderTerm;
  private final InstantSource clock;
  private final Set<FailureListener> listeners = new CopyOnWriteArraySet<>();
  private volatile @Nullable Instant stalledSince;

  /**
   * @param leaderTerm the term in which this replica leads, or 0 if it does not lead
   */
  public MetaStoreHealth(
      final MetaStoreStateMachine machine,
      final LongSupplier leaderTerm,
      final InstantSource clock) {
    this.machine = machine;
    this.leaderTerm = leaderTerm;
    this.clock = clock;
    // no index is ever applied past the last one, so this fails only when the view stalls or the
    // machine closes: the moment a listener has to hear of, as the monitor polls only rarely
    machine
        .awaitApplied(Long.MAX_VALUE)
        .onComplete(
            (ignored, error) -> {
              if (error instanceof ViewStalledException) {
                final var report = getHealthReport();
                listeners.forEach(listener -> listener.onFailure(report));
              }
            },
            Runnable::run);
  }

  /** Whether consumers can read from the store, as {@link MetaStoreStateMachine#isReady}. */
  public boolean isReady() {
    return machine.isReady(leaderTerm.getAsLong());
  }

  @Override
  public String componentName() {
    return "MetaStore";
  }

  @Override
  public HealthReport getHealthReport() {
    if (machine.isClosed()) {
      return HealthReport.dead(this);
    }
    final var stalled = machine.stalled();
    if (stalled != null) {
      var since = stalledSince;
      if (since == null) {
        since = clock.instant();
        stalledSince = since;
      }
      return HealthReport.unhealthy(this).withIssue(stalled, since);
    }
    return HealthReport.healthy(this);
  }

  @Override
  public void addFailureListener(final FailureListener failureListener) {
    listeners.add(failureListener);
    // the view may have stalled after the monitor read the report and before it got here, and the
    // stall is told only once; a healthy report is not repeated, as it could hide a failure told
    // in the meantime
    final var report = getHealthReport();
    switch (report.getStatus()) {
      case UNHEALTHY -> failureListener.onFailure(report);
      case DEAD -> failureListener.onUnrecoverableFailure(report);
      default -> {}
    }
  }

  @Override
  public void removeFailureListener(final FailureListener failureListener) {
    listeners.remove(failureListener);
  }
}

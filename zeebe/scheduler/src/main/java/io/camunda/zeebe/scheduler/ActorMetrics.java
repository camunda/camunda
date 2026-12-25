/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import io.camunda.zeebe.util.CloseableSilently;
import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.Nullable;

public interface ActorMetrics {

  boolean isEnabled();

  default ActorMetricsScoped scoped(final String actorName) {
    return scoped(actorName, null);
  }

  ActorMetricsScoped scoped(String actorName, @Nullable String physicalTenant);

  void observeJobSchedulingLatency(final long waitTimeNs, final SubscriptionType subscriptionType);

  static ActorMetrics ofNullable(final MeterRegistry registry, final String schedulerName) {
    if (registry == null) {
      return disabled();
    } else {
      return new ActorMetricsImpl(registry, schedulerName);
    }
  }

  static ActorMetrics disabled() {
    return new ActorMetrics() {
      @Override
      public boolean isEnabled() {
        return false;
      }

      @Override
      public ActorMetricsScoped scoped(
          final String actorName, @Nullable final String physicalTenant) {
        return ActorMetricsScoped.noop();
      }

      @Override
      public void observeJobSchedulingLatency(
          final long waitTimeNs, final SubscriptionType subscriptionType) {}
    };
  }

  interface ActorMetricsScoped extends CloseableSilently {
    ActorMetricsScoped NOOP =
        new ActorMetricsScoped() {
          private final CloseableSilently closeable = () -> {};

          @Override
          public void close() {}

          @Override
          public void countExecution() {}

          @Override
          public void updateJobQueueLength(final int length) {}

          @Override
          public CloseableSilently startExecutionTimer() {
            return closeable;
          }

          @Override
          public boolean isEnabled() {
            return false;
          }
        };

    void countExecution();

    void updateJobQueueLength(final int length);

    CloseableSilently startExecutionTimer();

    static ActorMetricsScoped noop() {
      return NOOP;
    }

    boolean isEnabled();
  }

  enum SubscriptionType {
    FUTURE("Future"),
    TIMER("Timer"),
    NONE("None");

    private final String name;

    SubscriptionType(final String name) {
      this.name = name;
    }

    public String getName() {
      return name;
    }
  }
}

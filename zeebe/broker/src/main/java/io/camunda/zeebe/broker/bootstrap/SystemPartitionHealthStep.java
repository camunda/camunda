/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import org.jspecify.annotations.NullMarked;

/**
 * Adds the {@link SystemPartition} to the health and the readiness of the broker. It is a step of
 * its own, after the health check service, because the system partition starts before that service,
 * which drops the calls made before it runs. Without a system partition the step does nothing.
 */
@NullMarked
final class SystemPartitionHealthStep extends AbstractBrokerStartupStep {

  @Override
  public String getName() {
    return "System Partition Health";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var systemPartition = brokerStartupContext.getSystemPartition();
    if (systemPartition != null) {
      systemPartition.attachHealth();
    }
    startupFuture.complete(brokerStartupContext);
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    final var systemPartition = brokerShutdownContext.getSystemPartition();
    if (systemPartition != null) {
      systemPartition.detachHealth();
    }
    shutdownFuture.complete(brokerShutdownContext);
  }
}

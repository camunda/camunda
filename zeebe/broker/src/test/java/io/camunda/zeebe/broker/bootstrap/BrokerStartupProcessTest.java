/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.partitioning.PartitionManagerImpl;
import io.camunda.zeebe.broker.system.management.BrokerAdminServiceImpl;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.HealthTreeMetrics;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.startup.StartupStep;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class BrokerStartupProcessTest {

  private static final Duration TIME_OUT = Duration.ofSeconds(10);

  private final TestConcurrencyControl concurrencyControl = new TestConcurrencyControl();
  private final MockBrokerStartupContext context = new MockBrokerStartupContext();
  private final StartupStep<BrokerStartupContext> coreStep = step("core");
  private final StartupStep<BrokerStartupContext> gatedStep = step("gated");
  private BrokerStartupProcess process;

  @BeforeEach
  void setUp() {
    context.setConcurrencyControl(concurrencyControl);
    context.addPartitionManager(
        PartitionManagerImpl.DEFAULT_GROUP_NAME, mock(PartitionManager.class));
    context.addBrokerAdminService(
        PartitionManagerImpl.DEFAULT_GROUP_NAME, mock(BrokerAdminServiceImpl.class));
    process = new BrokerStartupProcess(context, List.of(coreStep), List.of(gatedStep));
  }

  @Test
  void shouldStartTheCorePartThenTheGatedPartAndStopThemInReverse() {
    // when
    final var started = process.start();
    final var stopped = process.stop();

    // then
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(stopped).succeedsWithin(TIME_OUT);
    final var order = inOrder(coreStep, gatedStep);
    order.verify(coreStep).startup(any());
    order.verify(gatedStep).startup(any());
    order.verify(gatedStep).shutdown(any());
    order.verify(coreStep).shutdown(any());
  }

  @Test
  void shouldNotStartTheGatedPartWhenTheCorePartFailsToStart() {
    // given
    when(coreStep.startup(any()))
        .thenReturn(CompletableActorFuture.completedExceptionally(new RuntimeException("core")));

    // when
    final var started = process.start();

    // then
    assertThat(started.isCompletedExceptionally()).as("start failed").isTrue();
    verify(gatedStep, never()).startup(any());
  }

  @Test
  void shouldRunOnlyTheCorePartWhenTheBrokerIsRefused() {
    // given a core step refuses the broker, like the cluster behavior check does
    final var healthCheckService =
        new BrokerHealthCheckService(
            MemberId.from("0"), new HealthTreeMetrics(new SimpleMeterRegistry()), Set.of());
    context.setHealthCheckService(healthCheckService);
    when(coreStep.startup(any()))
        .thenAnswer(
            invocation -> {
              healthCheckService.refuse();
              return CompletableActorFuture.completed(invocation.getArgument(0));
            });

    // when
    final var started = process.start();
    final var stopped = process.stop();

    // then
    assertThat(started).succeedsWithin(TIME_OUT).isNull();
    assertThat(stopped).succeedsWithin(TIME_OUT);
    verify(gatedStep, never()).startup(any());
    verify(gatedStep, never()).shutdown(any());
    verify(coreStep).shutdown(any());
  }

  @Test
  void shouldNotStartTheGatedPartWhenStoppedDuringTheCorePart() {
    // given the core part waits for its only step
    final ActorFuture<BrokerStartupContext> coreStepStarted = concurrencyControl.createFuture();
    when(coreStep.startup(any())).thenReturn(coreStepStarted);
    final var started = process.start();

    // when the step completes after the stop, so the core part still finishes
    final var stopped = process.stop();
    coreStepStarted.complete(context);

    // then
    assertThat(started.isCompletedExceptionally()).as("start failed").isTrue();
    assertThat(stopped).succeedsWithin(TIME_OUT);
    verify(gatedStep, never()).startup(any());
    verify(coreStep).shutdown(any());
  }

  @Test
  void shouldStopTheCorePartWhenTheGatedPartFailsToStop() {
    // given
    when(gatedStep.shutdown(any()))
        .thenReturn(CompletableActorFuture.completedExceptionally(new RuntimeException("gated")));
    when(coreStep.shutdown(any()))
        .thenReturn(CompletableActorFuture.completedExceptionally(new RuntimeException("core")));
    process.start();

    // when
    final var stopped = process.stop();

    // then
    verify(coreStep).shutdown(any());
    assertThat(stopped.isCompletedExceptionally()).as("stop failed").isTrue();
    assertThat(stopped.getException()).hasMessageContaining("[gated]");
    assertThat(stopped.getException().getSuppressed())
        .as("the error of the core part is kept")
        .anySatisfy(error -> assertThat(error).hasMessageContaining("[core]"));
  }

  @Test
  void shouldCompleteEveryStopWhenStoppedTwice() {
    // given the gated part waits for its only step to stop
    final ActorFuture<BrokerStartupContext> gatedStepStopped = concurrencyControl.createFuture();
    when(gatedStep.shutdown(any())).thenReturn(gatedStepStopped);
    process.start();

    // when
    final var firstStop = process.stop();
    final var secondStop = process.stop();
    gatedStepStopped.complete(context);

    // then
    assertThat(firstStop).succeedsWithin(TIME_OUT);
    assertThat(secondStop).succeedsWithin(TIME_OUT);
    verify(gatedStep).shutdown(any());
    verify(coreStep).shutdown(any());
  }

  @SuppressWarnings("unchecked")
  private static StartupStep<BrokerStartupContext> step(final String name) {
    final StartupStep<BrokerStartupContext> step = mock(StartupStep.class);
    when(step.getName()).thenReturn(name);
    when(step.startup(any()))
        .thenAnswer(invocation -> CompletableActorFuture.completed(invocation.getArgument(0)));
    when(step.shutdown(any()))
        .thenAnswer(invocation -> CompletableActorFuture.completed(invocation.getArgument(0)));
    return step;
  }
}

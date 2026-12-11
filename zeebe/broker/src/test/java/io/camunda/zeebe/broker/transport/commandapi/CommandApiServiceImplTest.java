/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.commandapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.atomix.raft.RaftServer.Role;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.system.configuration.QueryApiCfg;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.protocol.impl.encoding.ErrorResponse;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.test.util.junit.RegressionTest;
import io.camunda.zeebe.transport.RequestHandler;
import io.camunda.zeebe.transport.RequestType;
import io.camunda.zeebe.transport.ServerOutput;
import io.camunda.zeebe.transport.ServerTransport;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mock.Strictness;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class CommandApiServiceImplTest {

  private static final PartitionId PARTITION_ID =
      new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1);

  @Mock private ServerTransport serverTransport;
  @Mock private QueryApiCfg queryApi;
  private CommandApiServiceImpl commandApiService;

  @Mock(strictness = Strictness.LENIENT)
  private PartitionTransitionContext transitionContext;

  @Mock(strictness = Strictness.LENIENT)
  private LogStream logStream;

  @RegisterExtension
  private ControlledActorSchedulerExtension scheduler = new ControlledActorSchedulerExtension();

  @BeforeEach
  public void setup() {
    final ConcurrencyControl cc =
        mock(
            ConcurrencyControl.class,
            withSettings().strictness(org.mockito.quality.Strictness.LENIENT));
    when(cc.createCompletedFuture()).thenReturn(CompletableActorFuture.completed(null));
    commandApiService =
        new CommandApiServiceImpl(
            PARTITION_ID, serverTransport, scheduler.getActorScheduler(), queryApi);
    when(transitionContext.getCommandApiService()).thenReturn(commandApiService);
    when(transitionContext.getConcurrencyControl()).thenReturn(cc);
    scheduler.submitActor(commandApiService);
    scheduler.workUntilDone();
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"FOLLOWER", "CANDIDATE"})
  public void subscribesWhenBecomingLeader(final Role nonLeaderRole) {
    // given
    when(transitionContext.getPartitionId()).thenReturn(1);
    when(logStream.newLogStreamWriter()).thenReturn(mock());
    when(transitionContext.getLogStream()).thenReturn(logStream);
    when(transitionContext.getQueryService()).thenReturn(mock());
    final var transitionStep = new CommandApiServiceTransitionStep();
    transitionStep.onNewRaftRole(transitionContext, Role.LEADER);
    final var prepareFuture = transitionStep.prepareTransition(transitionContext, 1L, Role.LEADER);
    scheduler.workUntilDone();
    prepareFuture.join();

    // when - becomes LEADER for the partition
    final var transitionFuture = transitionStep.transitionTo(transitionContext, 1, Role.LEADER);
    scheduler.workUntilDone();
    transitionFuture.join();

    // then
    verify(logStream, times(1)).newLogStreamWriter();
    verify(serverTransport, times(1)).subscribe(eq(PARTITION_ID), eq(RequestType.QUERY), any());
    verify(serverTransport, times(1)).subscribe(eq(PARTITION_ID), eq(RequestType.COMMAND), any());

    // when - transitions to follower/candidate: deactivate handlers but keep transport subscription
    transitionStep.onNewRaftRole(transitionContext, nonLeaderRole);
    final var prepareFollowerFuture =
        transitionStep.prepareTransition(transitionContext, 2, nonLeaderRole);
    assertThat(prepareFollowerFuture).isNotDone();
    scheduler.workUntilDone();
    prepareFollowerFuture.join();

    // then - transport subscription is kept
    verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
    verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
  }

  @Test
  public void shouldUnsubscribeWhenTransitioningToInactive() {
    // given
    when(transitionContext.getPartitionId()).thenReturn(1);
    when(logStream.newLogStreamWriter()).thenReturn(mock());
    when(transitionContext.getLogStream()).thenReturn(logStream);
    when(transitionContext.getQueryService()).thenReturn(mock());
    final var transitionStep = new CommandApiServiceTransitionStep();
    transitionStep.onNewRaftRole(transitionContext, Role.LEADER);
    final var prepareFuture = transitionStep.prepareTransition(transitionContext, 1L, Role.LEADER);
    scheduler.workUntilDone();
    prepareFuture.join();
    final var transitionFuture = transitionStep.transitionTo(transitionContext, 1, Role.LEADER);
    scheduler.workUntilDone();
    transitionFuture.join();
    clearInvocations(serverTransport);

    // when - transitions to INACTIVE
    transitionStep.onNewRaftRole(transitionContext, Role.INACTIVE);
    final var prepareInactiveFuture =
        transitionStep.prepareTransition(transitionContext, 2, Role.INACTIVE);
    assertThat(prepareInactiveFuture).isNotDone();
    scheduler.workUntilDone();
    prepareInactiveFuture.join();

    // then - transport subscription is removed
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
  }

  @RegressionTest("https://github.com/camunda/camunda/issues/25897")
  @Timeout(value = 10)
  public void shouldUnsubscribeOnceWhenTransitioningFromFollowerToInactive() {
    // given - partition transitions to FOLLOWER first (deactivate, no unsubscribe)
    when(transitionContext.getPartitionId()).thenReturn(1);
    final var transitionStep = new CommandApiServiceTransitionStep();
    transitionStep.onNewRaftRole(transitionContext, Role.FOLLOWER);
    final var prepareFollowerFuture =
        transitionStep.prepareTransition(transitionContext, 1, Role.FOLLOWER);
    scheduler.workUntilDone();
    prepareFollowerFuture.join();

    final var transitionFollowerFuture =
        transitionStep.transitionTo(transitionContext, 1, Role.FOLLOWER);
    scheduler.workUntilDone();
    transitionFollowerFuture.join();

    // then - no unsubscribe yet (kept subscription for graceful rejection)
    verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
    verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));

    // when - transitions to INACTIVE
    transitionStep.onNewRaftRole(transitionContext, Role.INACTIVE);
    final var unregisterFuture =
        transitionStep.prepareTransition(transitionContext, 2, Role.INACTIVE);
    scheduler.workUntilDone();
    unregisterFuture.join();

    final var transitionInactiveFuture =
        transitionStep.transitionTo(transitionContext, 2, Role.INACTIVE);
    scheduler.workUntilDone();
    transitionInactiveFuture.join();

    // then - unsubscribed exactly once
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
  }

  @RegressionTest("https://github.com/camunda/camunda/issues/25897")
  @Timeout(value = 10)
  public void shouldUnsubscribeOnActorClosing() {
    // given
    when(logStream.newLogStreamWriter()).thenReturn(mock());
    when(transitionContext.getQueryService()).thenReturn(mock());

    commandApiService.registerHandlers(1, logStream, transitionContext.getQueryService());
    scheduler.workUntilDone();

    verify(serverTransport, times(1)).subscribe(eq(PARTITION_ID), eq(RequestType.QUERY), any());
    verify(serverTransport, times(1)).subscribe(eq(PARTITION_ID), eq(RequestType.COMMAND), any());

    // when - closing the actor
    final ActorFuture<Void> closeFuture = commandApiService.closeAsync();
    scheduler.workUntilDone();
    closeFuture.join();

    // then - subscriptions are cleaned up
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
    verify(serverTransport, times(1)).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"FOLLOWER", "CANDIDATE", "INACTIVE"})
  public void shouldReturnLeaderMismatchOnStepDownWhileCpuBudgetIsExhausted(
      final Role nonLeaderRole) throws Exception {
    // given - leader with an exhausted CPU budget
    try (final var actorScheduler = startSingleThreadScheduler()) {
      final var service =
          new CommandApiServiceImpl(PARTITION_ID, serverTransport, actorScheduler, queryApi);
      actorScheduler.submitActor(service).join();
      when(transitionContext.getPartitionId()).thenReturn(1);
      when(transitionContext.getCommandApiService()).thenReturn(service);
      when(logStream.newLogStreamWriter()).thenReturn(mock());
      when(transitionContext.getLogStream()).thenReturn(logStream);
      when(transitionContext.getQueryService()).thenReturn(mock());

      final var transitionStep = new CommandApiServiceTransitionStep();
      transitionStep.transitionTo(transitionContext, 1, Role.LEADER).join();
      final var handlerCaptor = ArgumentCaptor.forClass(RequestHandler.class);
      verify(serverTransport)
          .subscribe(eq(PARTITION_ID), eq(RequestType.COMMAND), handlerCaptor.capture());
      final var commandHandler = handlerCaptor.getValue();

      actorScheduler.cpuBudgetGate().setExhausted(true);
      assertThat(sendEmptyRequest(commandHandler).getErrorCode())
          .isEqualTo(ErrorCode.RESOURCE_EXHAUSTED);

      // when - role changes away from LEADER without prepareTransition having run
      transitionStep.onNewRaftRole(transitionContext, nonLeaderRole);

      // then - commands are rejected with PARTITION_LEADER_MISMATCH even while budget is exhausted,
      // and INACTIVE also unsubscribes transport immediately
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                assertThat(sendEmptyRequest(commandHandler).getErrorCode())
                    .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
                if (nonLeaderRole == Role.INACTIVE) {
                  verify(serverTransport, times(1))
                      .unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
                  verify(serverTransport, times(1))
                      .unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
                }
              });
      if (nonLeaderRole != Role.INACTIVE) {
        verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.COMMAND));
        verify(serverTransport, never()).unsubscribe(eq(PARTITION_ID), eq(RequestType.QUERY));
      }
    }
  }

  @Test
  public void shouldReportOutOfDiskSpaceThroughServiceWhileCpuBudgetIsExhausted() throws Exception {
    // given - leader with an exhausted CPU budget
    try (final var actorScheduler = startSingleThreadScheduler()) {
      final var service =
          new CommandApiServiceImpl(PARTITION_ID, serverTransport, actorScheduler, queryApi);
      actorScheduler.submitActor(service).join();
      when(logStream.newLogStreamWriter()).thenReturn(mock());
      service.registerHandlers(1, logStream, mock()).join();

      final var handlerCaptor = ArgumentCaptor.forClass(RequestHandler.class);
      verify(serverTransport)
          .subscribe(eq(PARTITION_ID), eq(RequestType.COMMAND), handlerCaptor.capture());
      final var commandHandler = handlerCaptor.getValue();

      actorScheduler.cpuBudgetGate().setExhausted(true);
      assertThat(BufferUtil.bufferAsString(sendEmptyRequest(commandHandler).getErrorData()))
          .contains("CPU budget exhausted");

      // when - disk space runs out while the CPU budget is exhausted
      service.onDiskSpaceNotAvailable();

      // then - out-of-disk-space takes precedence without waiting for a budget refill
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                final var error = sendEmptyRequest(commandHandler);
                assertThat(error.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_EXHAUSTED);
                assertThat(BufferUtil.bufferAsString(error.getErrorData()))
                    .contains("out of disk space");
              });
    }
  }

  private static ActorScheduler startSingleThreadScheduler() {
    final var actorScheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    actorScheduler.start();
    return actorScheduler;
  }

  private static ErrorResponse sendEmptyRequest(final RequestHandler handler) {
    final var responseFuture = new CompletableFuture<ErrorResponse>();
    final ServerOutput serverOutput =
        serverResponse -> {
          final var buffer = new ExpandableArrayBuffer();
          serverResponse.write(buffer, 0);
          final var error = new ErrorResponse();
          error.wrap(buffer, 0, serverResponse.getLength());
          responseFuture.complete(error);
        };
    handler.onRequest(serverOutput, 1, 1L, new UnsafeBuffer(new byte[0]), 0, 0);
    assertThat(responseFuture).succeedsWithin(Duration.ofSeconds(5));
    return responseFuture.join();
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.ProcessingScheduleService;
import io.camunda.zeebe.stream.api.scheduling.SimpleProcessingScheduleService.ScheduledTask;
import io.camunda.zeebe.stream.api.scheduling.Task;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

final class StorageOrdinalRolloverExecutionSchedulerTest {

  private static final long ROLLOVER_INTERVAL =
      FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.toMillis();
  // later than the oldest stored storage ordinal of the tests, so that no time is negative
  private static final long MIN_INTERVAL =
      StorageOrdinalRolloverExecutionScheduler.MIN_ORDINAL_ROLLOVER_DURATION.toMillis();
  private static final long NOW = 10 * ROLLOVER_INTERVAL;

  private final InstantSource clock = InstantSource.fixed(Instant.ofEpochMilli(NOW));
  private final StorageOrdinalManagementState managementState =
      mock(StorageOrdinalManagementState.class);
  private final ProcessingScheduleService scheduleService = mock(ProcessingScheduleService.class);
  private final ReadonlyStreamProcessorContext context = mock(ReadonlyStreamProcessorContext.class);
  private final TaskResultBuilder taskResultBuilder = mock(TaskResultBuilder.class);
  private final TaskResult taskResult = mock(TaskResult.class);
  private final ScheduledTask firstRun = mock(ScheduledTask.class);
  private final ScheduledTask secondRun = mock(ScheduledTask.class);

  @Test
  void shouldScheduleNothingOnPartitionThatDoesNotManageStorageOrdinals() {
    // given
    final var scheduler = scheduler(true);
    when(context.getPartitionId()).thenReturn(Protocol.DEPLOYMENT_PARTITION + 1);

    // when
    scheduler.onRecovered(context);
    scheduler.onResumed();

    // then
    verify(context, never()).getScheduleService();
  }

  @Test
  void shouldScheduleNothingWhenArchiverlessIsDisabled() {
    // given
    final var scheduler = scheduler(false);
    onManagementPartition();

    // when
    scheduler.onRecovered(context);
    scheduler.onResumed();

    // then
    verify(context, never()).getScheduleService();
  }

  @Test
  void shouldScheduleFirstRunOnRecovery() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();

    // when
    scheduler.onRecovered(context);

    // then
    verify(scheduleService).runAtAsync(eq(0L), any(Task.class));
  }

  @Test
  void shouldScheduleNextRunAtDueTimeOfIssuedStorageOrdinal() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();
    scheduler.onRecovered(context);

    // when
    final var result = scheduledRun().execute(taskResultBuilder);

    // then
    assertThat(result).isSameAs(taskResult);
    verify(scheduleService).runAtAsync(eq(NOW + ROLLOVER_INTERVAL), any(Task.class));
  }

  @Test
  void shouldIssueFirstStorageOrdinalThatReplacesNone() {
    // given no active storage ordinal
    final var scheduler = scheduler(true);
    onManagementPartition();
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then
    final var command = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.ROLLOVER), command.capture());
    assertThat(command.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(command.getValue().getReplacedStorageOrdinal()).isEqualTo(-1);
  }

  @Test
  void shouldRollOverDueStorageOrdinalAndNameItAsTheReplacedOne() {
    // given an active storage ordinal that is due
    final var scheduler = scheduler(true);
    onManagementPartition();
    final var active =
        new PersistedManagementStorageOrdinal()
            .setStorageOrdinal(11)
            .setCreatedAt(NOW - ROLLOVER_INTERVAL)
            .setTransitionedAt(NOW - ROLLOVER_INTERVAL)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of(active));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then
    final var command = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.ROLLOVER), command.capture());
    assertThat(command.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(command.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
    assertThat(command.getValue().getCreatedAt()).isEqualTo(NOW);
    assertThat(command.getValue().getTransitionedAt()).isEqualTo(NOW);
  }

  @Test
  void shouldMakeStoredStorageOrdinalActiveAgainAndKeepItsCreationTime() {
    // given an active storage ordinal that is due, and the next one of the pool is in the state
    // already, because the pool issued it before
    final var scheduler = scheduler(true);
    onManagementPartition();
    final var active =
        new PersistedManagementStorageOrdinal()
            .setStorageOrdinal(11)
            .setCreatedAt(NOW - 5 * ROLLOVER_INTERVAL)
            .setTransitionedAt(NOW - ROLLOVER_INTERVAL)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");
    final var stored =
        new PersistedManagementStorageOrdinal()
            .setStorageOrdinal(22)
            .setCreatedAt(100L)
            .setTransitionedAt(200L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setIssuedByStrategy("earlier")
            .setIssuedByStrategyScope("4")
            .setReplacedStorageOrdinal(5)
            .setClosedByStrategy("fixed");
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of(active));
    when(managementState.getStorageOrdinal(22)).thenReturn(Optional.of(stored));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then the command keeps the creation time, and all other values are those of the new use
    final var command = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.ROLLOVER), command.capture());
    assertThat(command.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(command.getValue().getCreatedAt()).isEqualTo(100L);
    assertThat(command.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(command.getValue().getTransitionedAt()).isEqualTo(NOW);
    assertThat(command.getValue().getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(command.getValue().getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(command.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
    assertThat(command.getValue().getClosedByStrategy()).isEmpty();

    // and the next run is one interval after the new activation, not after the old creation time
    verify(scheduleService).runAtAsync(eq(NOW + ROLLOVER_INTERVAL), any(Task.class));
  }

  @Test
  void shouldReplaceUnmanagedStorageOrdinalOfTheScopeWithTheFirstOneOfTheStrategy() {
    // given an active storage ordinal in the scope of the strategy that no strategy manages
    final var scheduler = scheduler(true);
    onManagementPartition();
    when(managementState.getActiveStorageOrdinals())
        .thenReturn(List.of(unmanagedActiveStorageOrdinal(2001, "global")));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then one rollover command replaces it, and no close command is sent for it
    final var command = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.ROLLOVER), command.capture());
    assertThat(command.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(command.getValue().getReplacedStorageOrdinal()).isEqualTo(2001);
    assertThat(command.getValue().getIssuedByStrategyScope()).isEqualTo("global");
    verify(taskResultBuilder, never())
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.CLOSE), any());
  }

  @Test
  void shouldCloseUnmanagedStorageOrdinalOfAScopeWithNoStrategy() {
    // given an active storage ordinal that no strategy manages, in a scope with no strategy
    final var scheduler = scheduler(true);
    onManagementPartition();
    when(managementState.getActiveStorageOrdinals())
        .thenReturn(List.of(unmanagedActiveStorageOrdinal(2001, "4")));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then the strategy issues its first storage ordinal with nothing to replace
    final var rollover = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.ROLLOVER), rollover.capture());
    assertThat(rollover.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(rollover.getValue().getReplacedStorageOrdinal()).isEqualTo(-1);

    // and a close command is sent for the unmanaged one
    final var close = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(taskResultBuilder)
        .appendCommandRecord(eq(StorageOrdinalManagementIntent.CLOSE), close.capture());
    assertThat(close.getValue().getStorageOrdinal()).isEqualTo(2001);
    assertThat(close.getValue().getIssuedByStrategyScope()).isEqualTo("4");
    assertThat(close.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(close.getValue().getClosedByStrategy()).isEmpty();
  }

  @Test
  void shouldNotRollOverTheOnlyStorageOrdinalOfThePool() {
    // given a pool of one storage ordinal, which is active longer than the rollover interval
    final var scheduler = scheduler(true, List.of(11));
    onManagementPartition();
    final var active =
        new PersistedManagementStorageOrdinal()
            .setStorageOrdinal(11)
            .setCreatedAt(NOW - 3 * ROLLOVER_INTERVAL)
            .setTransitionedAt(NOW - 3 * ROLLOVER_INTERVAL)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of(active));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then no command is sent, and the next run is after the default interval of the scheduler,
    // not at a time in the past
    verify(taskResultBuilder, never()).appendCommandRecord(any(), any());
    verify(scheduleService)
        .runAtAsync(
            eq(
                NOW
                    + StorageOrdinalRolloverExecutionScheduler.DEFAULT_ORDINAL_ROLLOVER_DURATION
                        .toMillis()),
            any(Task.class));
    verify(scheduleService, times(2)).runAtAsync(anyLong(), any(Task.class));
  }

  @Test
  void shouldNotScheduleNextRunEarlierThanTheMinimumInterval() {
    // given an active storage ordinal that is not due now, but is due before the minimum interval
    final var scheduler = scheduler(true);
    onManagementPartition();
    when(managementState.getActiveStorageOrdinals())
        .thenReturn(List.of(activeStorageOrdinalDueAt(NOW + MIN_INTERVAL - 1)));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then
    verify(taskResultBuilder, never()).appendCommandRecord(any(), any());
    verify(scheduleService).runAtAsync(eq(NOW + MIN_INTERVAL), any(Task.class));
    verify(scheduleService, times(2)).runAtAsync(anyLong(), any(Task.class));
  }

  @Test
  void shouldScheduleNextRunAtDueTimeThatIsAfterTheMinimumInterval() {
    // given an active storage ordinal that is due just after the minimum interval
    final var scheduler = scheduler(true);
    onManagementPartition();
    when(managementState.getActiveStorageOrdinals())
        .thenReturn(List.of(activeStorageOrdinalDueAt(NOW + MIN_INTERVAL + 1)));
    scheduler.onRecovered(context);

    // when
    scheduledRun().execute(taskResultBuilder);

    // then
    verify(taskResultBuilder, never()).appendCommandRecord(any(), any());
    verify(scheduleService).runAtAsync(eq(NOW + MIN_INTERVAL + 1), any(Task.class));
    verify(scheduleService, times(2)).runAtAsync(anyLong(), any(Task.class));
  }

  @Test
  void shouldCancelScheduledRunWhenResumeSchedulesNewRun() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();
    scheduler.onRecovered(context);

    // when
    scheduler.onPaused();
    scheduler.onResumed();

    // then
    verify(scheduleService, times(2)).runAtAsync(eq(0L), any(Task.class));
    verify(firstRun).cancel();
    verify(secondRun, never()).cancel();
  }

  @Test
  void shouldNotCancelNextRunWhenFirstRunEndsBeforeItsHandleIsStored() throws InterruptedException {
    // given a schedule service that executes the first run on another thread before it returns the
    // handle of that run, as the asynchronous actor can do with a run that is due at once
    final var scheduler = scheduler(true);
    onManagementPartition();
    final var actor = new AtomicReference<Thread>();
    doAnswer(
            invocation -> {
              final Task run = invocation.getArgument(1);
              final var thread = new Thread(() -> run.execute(taskResultBuilder));
              actor.set(thread);
              thread.start();
              // the run either ends, or it waits for the thread that schedules the first run
              await().until(() -> !thread.isAlive() || thread.getState() == Thread.State.BLOCKED);
              return firstRun;
            })
        .doReturn(secondRun)
        .when(scheduleService)
        .runAtAsync(anyLong(), any(Task.class));

    // when
    scheduler.onRecovered(context);

    // then the next run, which the first run scheduled, stays scheduled
    assertThat(actor.get().join(Duration.ofSeconds(5))).isTrue();
    verify(scheduleService, times(2)).runAtAsync(anyLong(), any(Task.class));
    verify(secondRun, never()).cancel();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stoppingLifecycleEvents")
  void shouldNotScheduleNextRunAfterStreamProcessorStopped(
      final String name, final Consumer<StreamProcessorLifecycleAware> lifecycleEvent) {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();
    scheduler.onRecovered(context);
    final var run = scheduledRun();
    lifecycleEvent.accept(scheduler);

    // when
    final var result = run.execute(taskResultBuilder);

    // then
    assertThat(result).isSameAs(taskResult);
    verify(scheduleService, times(1)).runAtAsync(anyLong(), any(Task.class));
  }

  @Test
  void shouldScheduleNextRunAgainAfterResume() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();
    scheduler.onRecovered(context);
    scheduler.onPaused();
    scheduler.onResumed();

    // when
    scheduledRun().execute(taskResultBuilder);

    // then
    verify(scheduleService).runAtAsync(eq(NOW + ROLLOVER_INTERVAL), any(Task.class));
  }

  private static Stream<Arguments> stoppingLifecycleEvents() {
    return Stream.of(
        Arguments.of("paused", (Consumer<StreamProcessorLifecycleAware>) l -> l.onPaused()),
        Arguments.of("closed", (Consumer<StreamProcessorLifecycleAware>) l -> l.onClose()),
        Arguments.of("failed", (Consumer<StreamProcessorLifecycleAware>) l -> l.onFailed()));
  }

  private StorageOrdinalRolloverExecutionScheduler scheduler(final boolean archiverlessEnabled) {
    return scheduler(archiverlessEnabled, List.of(11, 22));
  }

  private StorageOrdinalRolloverExecutionScheduler scheduler(
      final boolean archiverlessEnabled, final List<Integer> storageOrdinals) {
    when(taskResultBuilder.build()).thenReturn(taskResult);
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of());
    when(scheduleService.runAtAsync(anyLong(), any(Task.class))).thenReturn(firstRun, secondRun);
    final var config = new EngineConfiguration().setArchiverlessEnabled(archiverlessEnabled);
    final List<StorageOrdinalRolloverStrategy> strategies =
        List.of(new FixedStorageOrdinalRolloverStrategy(storageOrdinals, clock));
    return new StorageOrdinalRolloverExecutionScheduler(
        new StorageOrdinalManagementBehaviours(managementState, strategies, clock), config, clock);
  }

  /**
   * An active storage ordinal of the fixed strategy that is due for a rollover at the given time.
   */
  private static PersistedManagementStorageOrdinal activeStorageOrdinalDueAt(final long dueTime) {
    return new PersistedManagementStorageOrdinal()
        .setStorageOrdinal(11)
        .setCreatedAt(dueTime - ROLLOVER_INTERVAL)
        .setTransitionedAt(dueTime - ROLLOVER_INTERVAL)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope("global");
  }

  /** An active storage ordinal that the fixed strategy does not manage. */
  private static PersistedManagementStorageOrdinal unmanagedActiveStorageOrdinal(
      final int storageOrdinal, final String scope) {
    return new PersistedManagementStorageOrdinal()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(NOW)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setIssuedByStrategy("other")
        .setIssuedByStrategyScope(scope);
  }

  private void onManagementPartition() {
    when(context.getPartitionId()).thenReturn(Protocol.DEPLOYMENT_PARTITION);
    when(context.getScheduleService()).thenReturn(scheduleService);
  }

  /** Returns the run that the scheduler scheduled last from a lifecycle event. */
  private Task scheduledRun() {
    final var task = ArgumentCaptor.forClass(Task.class);
    verify(scheduleService, atLeastOnce()).runAtAsync(eq(0L), task.capture());
    return task.getValue();
  }
}

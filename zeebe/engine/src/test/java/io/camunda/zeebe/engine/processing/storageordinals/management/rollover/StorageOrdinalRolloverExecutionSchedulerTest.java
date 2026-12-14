/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.scheduling.ProcessingScheduleService;
import io.camunda.zeebe.stream.api.scheduling.Task;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class StorageOrdinalRolloverExecutionSchedulerTest {

  private static final long NOW = 5000L;
  private static final long ROLLOVER_INTERVAL = 10_000L;

  private final InstantSource clock = InstantSource.fixed(Instant.ofEpochMilli(NOW));
  private final StorageOrdinalManagementState managementState =
      mock(StorageOrdinalManagementState.class);
  private final ProcessingScheduleService scheduleService = mock(ProcessingScheduleService.class);
  private final ReadonlyStreamProcessorContext context = mock(ReadonlyStreamProcessorContext.class);
  private final TaskResultBuilder taskResultBuilder = mock(TaskResultBuilder.class);
  private final TaskResult taskResult = mock(TaskResult.class);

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
  void shouldScheduleRunOnRecoveryAndOnResume() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();

    // when
    scheduler.onRecovered(context);
    scheduler.onResumed();

    // then
    verify(scheduleService, times(2)).runAtAsync(eq(0L), any(Task.class));
  }

  @Test
  void shouldNotScheduleNextRunWhenArchiverlessIsDisabledAndNoStorageOrdinalExists() {
    // given
    final var scheduler = scheduler(false);
    onManagementPartition();
    when(managementState.hasManagementStorageOrdinal()).thenReturn(false);
    scheduler.onRecovered(context);

    // when
    final var result = scheduledTask().execute(taskResultBuilder);

    // then
    assertThat(result).isSameAs(taskResult);
    verify(scheduleService, times(1)).runAtAsync(anyLong(), any(Task.class));
    verify(taskResultBuilder, never()).appendCommandRecord(any(), any());
  }

  @Test
  void shouldScheduleNextRunAtDueTimeOfIssuedStorageOrdinal() {
    // given
    final var scheduler = scheduler(true);
    onManagementPartition();
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of());
    scheduler.onRecovered(context);

    // when
    final var result = scheduledTask().execute(taskResultBuilder);

    // then
    assertThat(result).isSameAs(taskResult);
    verify(scheduleService).runAtAsync(eq(NOW + ROLLOVER_INTERVAL), any(Task.class));
  }

  private StorageOrdinalRolloverExecutionScheduler scheduler(final boolean archiverlessEnabled) {
    when(taskResultBuilder.build()).thenReturn(taskResult);
    final var config = new EngineConfiguration().setArchiverlessEnabled(archiverlessEnabled);
    final List<StorageOrdinalRolloverStrategy> strategies =
        List.of(new FixedStorageOrdinalRolloverStrategy(List.of(11, 22), clock));
    return new StorageOrdinalRolloverExecutionScheduler(
        new StorageOrdinalManagementBehaviours(managementState, strategies, clock), config, clock);
  }

  private void onManagementPartition() {
    when(context.getPartitionId()).thenReturn(Protocol.DEPLOYMENT_PARTITION);
    when(context.getScheduleService()).thenReturn(scheduleService);
  }

  private Task scheduledTask() {
    final var task = ArgumentCaptor.forClass(Task.class);
    verify(scheduleService).runAtAsync(eq(0L), task.capture());
    return task.getValue();
  }
}

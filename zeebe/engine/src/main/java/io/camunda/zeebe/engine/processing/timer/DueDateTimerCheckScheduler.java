/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.timer;

import io.camunda.zeebe.engine.processing.scheduled.DueDateCheckScheduler;
import io.camunda.zeebe.engine.processing.storageordinals.TimerStorageOrdinals;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.immutable.TimerInstanceState;
import io.camunda.zeebe.engine.state.immutable.TimerInstanceState.TimerPosition;
import io.camunda.zeebe.engine.state.immutable.TimerInstanceState.TimerVisitor;
import io.camunda.zeebe.engine.state.instance.TimerInstance;
import io.camunda.zeebe.protocol.impl.record.value.timer.TimerRecord;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.time.Duration;
import java.time.InstantSource;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

public class DueDateTimerCheckScheduler implements StreamProcessorLifecycleAware {

  private static final long TIMER_RESOLUTION = Duration.ofMillis(100).toMillis();
  private static final long BLOCKED_TIMER_RECHECK_INTERVAL = Duration.ofSeconds(1).toMillis();
  private static final double GIVE_YIELD_FACTOR = 0.5;
  private final DueDateCheckScheduler dueDateChecker;

  public DueDateTimerCheckScheduler(
      final TimerInstanceState timerInstanceState,
      final IncidentState incidentState,
      final FeatureFlags featureFlags,
      final InstantSource clock) {
    dueDateChecker =
        new DueDateCheckScheduler(
            TIMER_RESOLUTION,
            featureFlags.enableTimerDueDateCheckerAsync(),
            new TriggerTimersSideEffect(
                timerInstanceState, incidentState, clock, featureFlags.yieldingDueDateChecker()),
            clock);
  }

  public void scheduleTimer(final long dueDate) {
    dueDateChecker.schedule(dueDate);
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    dueDateChecker.onRecovered(context);
  }

  @Override
  public void onClose() {
    dueDateChecker.onClose();
  }

  @Override
  public void onFailed() {
    dueDateChecker.onFailed();
  }

  @Override
  public void onPaused() {
    dueDateChecker.onPaused();
  }

  @Override
  public void onResumed() {
    dueDateChecker.onResumed();
  }

  static boolean isBlockedByLoopIncident(final TimerInstance timer, final IncidentState incidents) {
    return timer.getElementInstanceKey() >= 0
        && incidents.hasUnresolvedLoopDetectionIncident(
            timer.getProcessInstanceKey(), BufferUtil.bufferAsString(timer.getHandlerNodeId()));
  }

  protected static final class TriggerTimersSideEffect
      implements Function<TaskResultBuilder, Long> {

    private final InstantSource clock;

    private final TimerInstanceState timerInstanceState;
    private final IncidentState incidentState;
    private final boolean yieldControl;
    private @Nullable TimerPosition resumeAt;
    private long scanThrough;

    public TriggerTimersSideEffect(
        final TimerInstanceState timerInstanceState,
        final IncidentState incidentState,
        final InstantSource clock,
        final boolean yieldControl) {
      this.timerInstanceState = timerInstanceState;
      this.incidentState = incidentState;
      this.clock = clock;
      this.yieldControl = yieldControl;
    }

    @Override
    public Long apply(final TaskResultBuilder taskResultBuilder) {
      final var now = clock.millis();

      final var yieldAfter = now + Math.round(TIMER_RESOLUTION * GIVE_YIELD_FACTOR);

      final var visitor = new WriteTriggerTimerCommandVisitor(taskResultBuilder, incidentState);
      final var timerVisitor =
          yieldControl ? new YieldingDecorator(clock, yieldAfter, visitor) : visitor;
      final var startAt = resumeAt;
      resumeAt = null;
      // Finish the original due range before returning to blocked or newly due timers at its head.
      scanThrough = startAt == null ? now : scanThrough;
      final var nextDueDate =
          timerInstanceState.processTimersWithDueDateBefore(
              scanThrough,
              startAt,
              timer -> {
                final var consumed = timerVisitor.visit(timer);
                if (!consumed && (startAt != null || visitor.skippedBlockedTimer)) {
                  resumeAt =
                      new TimerPosition(
                          timer.getDueDate(), timer.getElementInstanceKey(), timer.getKey());
                }
                return consumed;
              });
      if (resumeAt != null) {
        return nextDueDate;
      }
      if (startAt != null || visitor.skippedBlockedTimer) {
        final var recheckAt = now + BLOCKED_TIMER_RECHECK_INTERVAL;
        return nextDueDate <= 0 ? recheckAt : Math.min(nextDueDate, recheckAt);
      }
      return nextDueDate;
    }
  }

  protected static final class WriteTriggerTimerCommandVisitor implements TimerVisitor {

    private final TimerRecord timerRecord = new TimerRecord();

    private final TaskResultBuilder taskResultBuilder;
    private final IncidentState incidentState;
    private boolean skippedBlockedTimer;

    public WriteTriggerTimerCommandVisitor(
        final TaskResultBuilder taskResultBuilder, final IncidentState incidentState) {
      this.taskResultBuilder = taskResultBuilder;
      this.incidentState = incidentState;
    }

    @Override
    public boolean visit(final TimerInstance timer) {
      if (isBlockedByLoopIncident(timer, incidentState)) {
        skippedBlockedTimer = true;
        return true;
      }
      timerRecord.reset();
      timerRecord
          .setElementInstanceKey(timer.getElementInstanceKey())
          .setProcessInstanceKey(timer.getProcessInstanceKey())
          .setDueDate(timer.getDueDate())
          .setTargetElementId(timer.getHandlerNodeId())
          .setRepetitions(timer.getRepetitions())
          .setProcessDefinitionKey(timer.getProcessDefinitionKey())
          .setTenantId(timer.getTenantId())
          .setRootProcessInstanceKey(timer.getRootProcessInstanceKey())
          .setStorageOrdinal(TimerStorageOrdinals.of(timer))
          .setBpmnProcessId(timer.getBpmnProcessId())
          .setElementType(timer.getElementType());

      return taskResultBuilder.appendCommandRecord(
          timer.getKey(), TimerIntent.TRIGGER, timerRecord);
    }
  }

  protected static final class YieldingDecorator implements TimerVisitor {

    private final TimerVisitor delegate;
    private final InstantSource clock;
    private final long giveYieldAfter;

    public YieldingDecorator(
        final InstantSource clock, final long giveYieldAfter, final TimerVisitor delegate) {
      this.delegate = delegate;
      this.clock = clock;
      this.giveYieldAfter = giveYieldAfter;
    }

    @Override
    public boolean visit(final TimerInstance timer) {
      if (clock.millis() >= giveYieldAfter) {
        return false;
      }
      return delegate.visit(timer);
    }
  }
}

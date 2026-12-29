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
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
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
import java.time.Duration;
import java.time.InstantSource;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class DueDateTimerCheckScheduler implements StreamProcessorLifecycleAware {

  private static final long TIMER_RESOLUTION = Duration.ofMillis(100).toMillis();
  private static final long HELD_TIMER_RECHECK = Duration.ofSeconds(1).toMillis();
  private static final double GIVE_YIELD_FACTOR = 0.5;
  private final DueDateCheckScheduler dueDateChecker;

  public DueDateTimerCheckScheduler(
      final ScheduledTaskState scheduledTaskState,
      final FeatureFlags featureFlags,
      final InstantSource clock) {
    this(scheduledTaskState.getTimerState(), timerHold(scheduledTaskState), featureFlags, clock);
  }

  DueDateTimerCheckScheduler(
      final TimerInstanceState timerInstanceState,
      final Predicate<TimerInstance> isBlocked,
      final FeatureFlags featureFlags,
      final InstantSource clock) {
    dueDateChecker =
        new DueDateCheckScheduler(
            TIMER_RESOLUTION,
            featureFlags.enableTimerDueDateCheckerAsync(),
            new TriggerTimersSideEffect(
                timerInstanceState, isBlocked, clock, featureFlags.yieldingDueDateChecker()),
            clock);
  }

  private static Predicate<TimerInstance> timerHold(final ScheduledTaskState state) {
    final var check = new TimerExecutionLimitCheck(state.getExecutionCounterState());
    final Supplier<ProcessState> processState = state::getProcessState;
    return timer -> check.isBlocked(timer, processState);
  }

  public void scheduleTimer(final long dueDate) {
    dueDateChecker.schedule(dueDate);
  }

  void recheckHeldTimers(final long now) {
    scheduleTimer(now + HELD_TIMER_RECHECK);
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

  protected static final class TriggerTimersSideEffect
      implements Function<TaskResultBuilder, Long> {

    private final InstantSource clock;

    private final TimerInstanceState timerInstanceState;
    private final Predicate<TimerInstance> isBlocked;
    private final boolean yieldControl;
    private TimerPosition resumeAt;

    public TriggerTimersSideEffect(
        final TimerInstanceState timerInstanceState,
        final Predicate<TimerInstance> isBlocked,
        final InstantSource clock,
        final boolean yieldControl) {
      this.timerInstanceState = timerInstanceState;
      this.isBlocked = isBlocked;
      this.clock = clock;
      this.yieldControl = yieldControl;
    }

    @Override
    public Long apply(final TaskResultBuilder taskResultBuilder) {
      final var now = clock.millis();

      final var yieldAfter = now + Math.round(TIMER_RESOLUTION * GIVE_YIELD_FACTOR);

      final var visitor = new WriteTriggerTimerCommandVisitor(taskResultBuilder, isBlocked);
      final TimerVisitor timerVisitor =
          yieldControl ? new YieldingDecorator(clock, yieldAfter, visitor) : visitor;
      final var startAt = resumeAt;
      resumeAt = null;
      final long nextDueDate =
          timerInstanceState.processTimersWithDueDateBefore(
              now,
              startAt,
              timer -> {
                if (timerVisitor.visit(timer)) {
                  return true;
                }
                if (visitor.hasHeldTimer || startAt != null) {
                  // Continuing past the held prefix prevents it from consuming every time slice.
                  resumeAt =
                      new TimerPosition(
                          timer.getDueDate(), timer.getElementInstanceKey(), timer.getKey());
                }
                return false;
              });
      if (resumeAt != null || (!visitor.hasHeldTimer && startAt == null)) {
        return nextDueDate;
      }
      // Scan from the head again for held timers and timers inserted before the cursor.
      final long nextRecheck = now + HELD_TIMER_RECHECK;
      return nextDueDate < 0 ? nextRecheck : Math.min(nextDueDate, nextRecheck);
    }
  }

  protected static final class WriteTriggerTimerCommandVisitor implements TimerVisitor {

    private final TimerRecord timerRecord = new TimerRecord();

    private final TaskResultBuilder taskResultBuilder;
    private final Predicate<TimerInstance> isBlocked;
    private boolean hasHeldTimer;

    public WriteTriggerTimerCommandVisitor(
        final TaskResultBuilder taskResultBuilder, final Predicate<TimerInstance> isBlocked) {
      this.taskResultBuilder = taskResultBuilder;
      this.isBlocked = isBlocked;
    }

    @Override
    public boolean visit(final TimerInstance timer) {
      if (isBlocked.test(timer)) {
        hasHeldTimer = true;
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

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions;
import org.jetbrains.lincheck.datastructures.Operation;
import org.jetbrains.lincheck.datastructures.Validate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Model checks {@link CpuBudgetGate} with Lincheck under concurrent exhaust, refill, retire, and
 * worker dispatch operations across two thread groups (CPU and I/O).
 *
 * <p>Operations return nothing because dispatch and state transitions are not linearizable against
 * a single sequential spec; {@link #validate()} checks the invariants that must hold once all
 * threads finish.
 */
// Lincheck instruments classes in the whole JVM while it runs
@Isolated
public final class CpuBudgetGateLincheckTest {

  private final ActorScheduler.ActorSchedulerBuilder builder =
      new ActorScheduler.ActorSchedulerBuilder();
  private final CpuBudgetGate gate = builder.getCpuBudgetGate();
  private final AtomicLong seq = new AtomicLong();
  private final ConcurrentLinkedQueue<ActorTask> pending = new ConcurrentLinkedQueue<>();
  private final ConcurrentLinkedQueue<ActorTask> dispatched = new ConcurrentLinkedQueue<>();
  private final RecordingThreadGroup cpuGroup =
      new RecordingThreadGroup("cpu", builder, pending, seq);
  private final RecordingThreadGroup ioGroup =
      new RecordingThreadGroup("io", builder, pending, seq);
  private final ActorTask nonPausableTask;
  private final List<ActorTask> allTasks;
  private final AtomicBoolean retired = new AtomicBoolean();

  public CpuBudgetGateLincheckTest() {
    final ActorTask cpuTask1 = scheduledTask(new PausableActor("cpu-1"), cpuGroup);
    final ActorTask cpuTask2 = scheduledTask(new PausableActor("cpu-2"), cpuGroup);
    final ActorTask ioTask = scheduledTask(new PausableActor("io-1"), ioGroup);
    nonPausableTask = scheduledTask(new NonPausableActor("control"), cpuGroup);
    allTasks = List.of(cpuTask1, cpuTask2, ioTask, nonPausableTask);
    pending.addAll(allTasks);
  }

  private static ActorTask scheduledTask(final Actor actor, final ActorThreadGroup group) {
    final ActorTask task = new ActorTask(actor);
    task.onTaskScheduled(group);
    return task;
  }

  @Operation
  public void exhaust() {
    gate.setExhausted(true);
  }

  @Operation
  public void refill() {
    gate.setExhausted(false);
  }

  @Operation
  public void retire() {
    gate.retire();
    retired.set(true);
  }

  /** Simulates a worker dequeuing a task and running it to completion unless set aside. */
  @Operation
  public void dispatch() {
    final ActorTask task = pending.poll();
    if (task != null) {
      if (!gate.trySetAside(task)) {
        dispatched.add(task);
      } else if (!task.getActor().pausesWhenCpuBudgetExhausted()) {
        throw new AssertionError("Non-pausable actor was set aside");
      }
    }
  }

  /**
   * Simulates a worker dequeuing a task, running it, and yielding it back to the queue unless set
   * aside, so tasks stay active across multiple exhaust/refill cycles.
   */
  @Operation
  public void dispatchAndResubmit() {
    final ActorTask task = pending.poll();
    if (task != null) {
      if (!gate.trySetAside(task)) {
        pending.add(task);
      } else if (!task.getActor().pausesWhenCpuBudgetExhausted()) {
        throw new AssertionError("Non-pausable actor was set aside");
      }
    }
  }

  @Validate
  public void validate() {
    if (retired.get() && gate.isExhausted()) {
      throw new AssertionError("Retired gate must remain open");
    }
    assertWokenAfterResubmit(cpuGroup);
    assertWokenAfterResubmit(ioGroup);

    if (!pending.contains(nonPausableTask) && !dispatched.contains(nonPausableTask)) {
      throw new AssertionError("Non-pausable task was held by the gate");
    }

    if (gate.isExhausted()) {
      gate.setExhausted(false);
      if (gate.isExhausted()) {
        throw new AssertionError("Gate remained exhausted after refill");
      }
      assertWokenAfterResubmit(cpuGroup);
      assertWokenAfterResubmit(ioGroup);
    }

    // Every task must appear exactly once across pending and dispatched, with none left in gate.
    final Set<ActorTask> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    int count = 0;
    for (final ActorTask task : pending) {
      count++;
      if (!seen.add(task)) {
        throw new AssertionError("Duplicate task in pending: " + task.getActor().getName());
      }
    }
    for (final ActorTask task : dispatched) {
      count++;
      if (!seen.add(task)) {
        throw new AssertionError(
            "Duplicate task across pending/dispatched: " + task.getActor().getName());
      }
    }
    if (count != allTasks.size() || !seen.containsAll(allTasks)) {
      throw new AssertionError(
          "Expected all %d tasks accounted for exactly once, but found %d"
              .formatted(allTasks.size(), count));
    }
  }

  private static void assertWokenAfterResubmit(final RecordingThreadGroup group) {
    final long lastSubmit = group.lastSubmitSeq.get();
    final long lastWake = group.lastWakeSeq.get();
    if (lastSubmit > 0 && lastWake <= lastSubmit) {
      throw new AssertionError(
          "Group %s was resubmitted at seq %d without a subsequent wakeAll (lastWake=%d)"
              .formatted(group.groupName, lastSubmit, lastWake));
    }
  }

  @Test
  void shouldNeverLoseDuplicateOrStrandTasks() {
    new ModelCheckingOptions()
        .iterations(5)
        .invocationsPerIteration(500)
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(3)
        .actorsAfter(0)
        .check(CpuBudgetGateLincheckTest.class);
  }

  @Tag("randomized")
  @Test
  void shouldNeverLoseDuplicateOrStrandTasksInLargerScenarios() {
    new ModelCheckingOptions()
        .iterations(30)
        .invocationsPerIteration(2_000)
        .threads(3)
        .actorsPerThread(3)
        .actorsBefore(4)
        .actorsAfter(0)
        .check(CpuBudgetGateLincheckTest.class);
  }

  private static final class RecordingThreadGroup extends ActorThreadGroup {
    private final ConcurrentLinkedQueue<ActorTask> queue;
    private final AtomicLong seq;
    private final AtomicLong lastSubmitSeq = new AtomicLong();
    private final AtomicLong lastWakeSeq = new AtomicLong();

    private RecordingThreadGroup(
        final String name,
        final ActorScheduler.ActorSchedulerBuilder builder,
        final ConcurrentLinkedQueue<ActorTask> queue,
        final AtomicLong seq) {
      super(name, 0, builder, "lincheck");
      this.queue = queue;
      this.seq = seq;
    }

    @Override
    public void submit(final ActorTask actorTask) {
      queue.add(actorTask);
      lastSubmitSeq.accumulateAndGet(seq.incrementAndGet(), Math::max);
    }

    @Override
    void wakeAll() {
      lastWakeSeq.accumulateAndGet(seq.incrementAndGet(), Math::max);
    }
  }

  private static final class PausableActor extends Actor {
    private PausableActor(final String name) {
      super(name);
    }
  }

  private static final class NonPausableActor extends Actor {
    private NonPausableActor(final String name) {
      super(name);
    }

    @Override
    protected boolean pausesWhenCpuBudgetExhausted() {
      return false;
    }
  }
}

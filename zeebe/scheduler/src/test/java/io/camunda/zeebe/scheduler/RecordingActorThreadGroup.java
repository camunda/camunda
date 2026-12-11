/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A thread group without workers that records every task submitted to it and every {@code wakeAll},
 * so the CPU budget tests can observe what {@link CpuBudgetGate} released and how often each group
 * was woken. One fixture instead of one bespoke recording group per test class.
 *
 * <p>Submits can arrive from model-checked threads (see the Lincheck test), so the recordings are
 * concurrent collections.
 */
class RecordingActorThreadGroup extends ActorThreadGroup {

  final List<ActorTask> submitted = new CopyOnWriteArrayList<>();
  final AtomicInteger wakeAlls = new AtomicInteger();

  RecordingActorThreadGroup(final String name) {
    super(name, 0, new ActorScheduler.ActorSchedulerBuilder(), "test");
  }

  /** Returns the actor's task as the scheduler would hand it to this group: queued, not run. */
  ActorTask scheduledTask(final Actor actor) {
    final var task = new ActorTask(actor);
    task.onTaskScheduled(this);
    return task;
  }

  @Override
  public void submit(final ActorTask actorTask) {
    submitted.add(actorTask);
  }

  @Override
  void wakeAll() {
    wakeAlls.incrementAndGet();
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.NullMarked;

/**
 * Pauses the actors of one {@link ActorScheduler} while its CPU budget is exhausted, except those
 * that opt out with {@link Actor#pausesWhenCpuBudgetExhausted()}.
 *
 * <p>While exhausted, a worker sets aside each paused actor it dequeues instead of running it, so
 * the queues soon hold only the actors that keep running. A set-aside task keeps its {@code QUEUED}
 * state, so new jobs do not submit it again. A refill resubmits the set-aside tasks and wakes every
 * worker of their thread groups, so that workers which received no task can steal one instead of
 * idling until their next park timeout. Without a CPU sampler, the gate stays open.
 */
@NullMarked
public final class CpuBudgetGate {

  // Written only under `this`, read lock-free on the dispatch fast path via isExhausted().
  private volatile State state = State.OPEN;

  @GuardedBy("this")
  private List<ActorTask> setAside = new ArrayList<>();

  public boolean isExhausted() {
    return state == State.EXHAUSTED;
  }

  /** Waits for budget refill or retirement. Intended only for dedicated background workers. */
  public void awaitOpen() throws InterruptedException {
    awaitOpen(() -> false, 0);
  }

  boolean awaitOpen(final BooleanSupplier cancelled, final long cancellationCheckIntervalMs)
      throws InterruptedException {
    if (!isExhausted()) {
      return true;
    }
    synchronized (this) {
      while (state == State.EXHAUSTED) {
        if (cancelled.getAsBoolean()) {
          return false;
        }
        wait(cancellationCheckIntervalMs);
      }
      return !cancelled.getAsBoolean();
    }
  }

  synchronized void wakeWaitingWorkers() {
    if (state == State.EXHAUSTED) {
      notifyAll();
    }
  }

  /** Updates the budget state; a retired gate stays open. */
  public void setExhausted(final boolean exhausted) {
    if (exhausted == isExhausted()) {
      return;
    }
    if (exhausted) {
      synchronized (this) {
        if (state == State.OPEN) {
          state = State.EXHAUSTED;
        }
      }
    } else {
      open(State.OPEN);
    }
  }

  /** Opens the gate for good, so that the scheduler can drain its actors on shutdown. */
  void retire() {
    open(State.RETIRED);
  }

  /**
   * Sets the given dequeued task aside if the gate is exhausted and the actor pauses.
   *
   * @return true if the task was set aside and must not run now
   */
  boolean trySetAside(final ActorTask task) {
    if (!isExhausted() || !task.getActor().pausesWhenCpuBudgetExhausted()) {
      return false;
    }
    synchronized (this) {
      // checked under the lock that open() takes, so no task is set aside after a refill
      if (state != State.EXHAUSTED) {
        return false;
      }
      setAside.add(task);
      return true;
    }
  }

  private void open(final State next) {
    final List<ActorTask> released;
    synchronized (this) {
      if (state == State.RETIRED) {
        return;
      }
      state = next;
      notifyAll();
      if (setAside.isEmpty()) {
        return;
      }
      released = setAside;
      setAside = new ArrayList<>();
    }
    // outside the lock: a worker may dequeue a resubmitted task and set it aside again
    released.forEach(ActorTask::resubmit);
    released.stream()
        .map(ActorTask::getActorThreadGroup)
        .distinct()
        .forEach(ActorThreadGroup::wakeAll);
  }

  /**
   * The gate's budget state. {@link CpuBudgetGate#setExhausted} moves between {@link #OPEN} and
   * {@link #EXHAUSTED}; {@link CpuBudgetGate#retire} moves from either to {@link #RETIRED}, which
   * is final.
   */
  private enum State {
    /** The budget has room, so every actor runs and nothing is set aside. */
    OPEN,
    /**
     * The budget is exhausted. Workers set aside each dequeued actor that pauses, until the gate
     * opens again.
     */
    EXHAUSTED,
    /**
     * The scheduler is stopping. The gate stays open whatever the sampler reports, so that the
     * scheduler can drain its actors.
     */
    RETIRED
  }
}

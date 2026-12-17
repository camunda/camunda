/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;

/** Runs background work on dedicated threads charged to the same budget as the tenant's actors. */
public final class CpuBudgetScheduledThreadPoolExecutor extends ScheduledThreadPoolExecutor {

  private static final long CANCELLATION_CHECK_INTERVAL_MS = 100;

  private final ThreadGroup threadGroup;
  private final CpuBudgetGate gate;

  public CpuBudgetScheduledThreadPoolExecutor(
      final ThreadGroup threadGroup,
      final CpuBudgetGate gate,
      final int corePoolSize,
      final ThreadFactory threadFactory,
      final RejectedExecutionHandler handler) {
    super(corePoolSize, inGroup(threadGroup, threadFactory), handler);
    this.threadGroup = threadGroup;
    this.gate = Objects.requireNonNull(gate);
  }

  @Override
  public void setThreadFactory(final ThreadFactory threadFactory) {
    super.setThreadFactory(inGroup(threadGroup, threadFactory));
  }

  @Override
  public void shutdown() {
    super.shutdown();
    gate.wakeWaitingWorkers();
  }

  @Override
  public void setExecuteExistingDelayedTasksAfterShutdownPolicy(final boolean value) {
    super.setExecuteExistingDelayedTasksAfterShutdownPolicy(value);
    if (!value && isShutdown()) {
      gate.wakeWaitingWorkers();
    }
  }

  @Override
  public void setContinueExistingPeriodicTasksAfterShutdownPolicy(final boolean value) {
    super.setContinueExistingPeriodicTasksAfterShutdownPolicy(value);
    if (!value && isShutdown()) {
      gate.wakeWaitingWorkers();
    }
  }

  private boolean discardDeferredTask(final RunnableScheduledFuture<?> task) {
    if (!isShutdown()) {
      return false;
    }
    return task.isPeriodic()
        ? !getContinueExistingPeriodicTasksAfterShutdownPolicy()
        : !getExecuteExistingDelayedTasksAfterShutdownPolicy();
  }

  @Override
  protected void beforeExecute(final Thread thread, final Runnable task) {
    super.beforeExecute(thread, task);
    final var future = (RunnableScheduledFuture<?>) task;
    if (future.isCancelled()) {
      return;
    }
    try {
      // Before run() starts, cancelling the future cannot interrupt the worker waiting here.
      if (!gate.awaitOpen(
          () -> future.isCancelled() || discardDeferredTask(future),
          CANCELLATION_CHECK_INTERVAL_MS)) {
        future.cancel(false);
      }
    } catch (final InterruptedException e) {
      future.cancel(false);
      thread.interrupt();
    }
  }

  private static ThreadFactory inGroup(final ThreadGroup group, final ThreadFactory factory) {
    Objects.requireNonNull(group);
    Objects.requireNonNull(factory);
    // Callers may create the executor from outside the tenant thread or supply a factory that
    // chooses another group, so the inherited group is not guaranteed.
    return runnable -> {
      final var thread = factory.newThread(runnable);
      if (thread == null || thread.getThreadGroup() == group) {
        return thread;
      }
      if (thread.isVirtual() || thread.getState() != Thread.State.NEW) {
        throw new IllegalArgumentException("Expected an unstarted platform thread");
      }
      // A thread's group cannot be changed. Preserve its settings, not custom run semantics.
      final var worker = new Thread(group, runnable, thread.getName());
      worker.setDaemon(thread.isDaemon());
      worker.setPriority(thread.getPriority());
      worker.setContextClassLoader(thread.getContextClassLoader());
      final var handler = thread.getUncaughtExceptionHandler();
      if (handler != thread.getThreadGroup()) {
        worker.setUncaughtExceptionHandler(handler);
      }
      return worker;
    };
  }
}

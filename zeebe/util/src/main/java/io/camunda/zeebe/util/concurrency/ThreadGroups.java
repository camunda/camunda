/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.concurrency;

import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.function.BiFunction;

public final class ThreadGroups {

  private ThreadGroups() {}

  /** The JVM root group, outside any tenant group, even when called from a tenant thread. */
  public static ThreadGroup rootGroup() {
    var group = Thread.currentThread().getThreadGroup();
    while (group.getParent() != null) {
      group = group.getParent();
    }
    return group;
  }

  /**
   * Copies thread settings when changing groups, but runs the supplied task directly without
   * delegating to the original thread's custom run method.
   */
  public static ThreadFactory inGroup(final ThreadGroup group, final ThreadFactory factory) {
    return groupedFactory(group, factory, (thread, task) -> new Thread(group, task));
  }

  /**
   * Returns a thread factory that creates every thread of the given factory in the given group.
   *
   * <p>A thread's group cannot be changed after construction, so the factory creates a new thread
   * with the same settings and delegates its run to the thread the wrapped factory created. This
   * keeps any wrapper the original factory installed. The supplied creator chooses the thread type,
   * for example a subclass required by a thread context.
   */
  public static ThreadFactory inGroup(
      final ThreadGroup group,
      final ThreadFactory factory,
      final BiFunction<ThreadGroup, Runnable, Thread> threadCreator) {
    Objects.requireNonNull(threadCreator, "threadCreator");
    return groupedFactory(group, factory, (thread, task) -> threadCreator.apply(group, thread));
  }

  private static ThreadFactory groupedFactory(
      final ThreadGroup group,
      final ThreadFactory factory,
      final BiFunction<Thread, Runnable, Thread> createWorker) {
    Objects.requireNonNull(group, "group");
    Objects.requireNonNull(factory, "factory");
    return runnable -> {
      final var thread = factory.newThread(runnable);
      if (thread == null || thread.getThreadGroup() == group) {
        return thread;
      }
      if (thread.isVirtual() || thread.getState() != Thread.State.NEW) {
        throw new IllegalArgumentException("Expected an unstarted platform thread");
      }
      final var grouped = createWorker.apply(thread, runnable);
      Objects.requireNonNull(grouped, "threadCreator returned null");
      grouped.setName(thread.getName());
      grouped.setDaemon(thread.isDaemon());
      grouped.setPriority(thread.getPriority());
      grouped.setContextClassLoader(thread.getContextClassLoader());
      final var handler = thread.getUncaughtExceptionHandler();
      if (handler != thread.getThreadGroup()) {
        grouped.setUncaughtExceptionHandler(handler);
      }
      return grouped;
    };
  }
}

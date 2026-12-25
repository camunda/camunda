/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import io.atomix.raft.RaftThreadContextFactory;
import io.atomix.utils.concurrent.AtomixThread;
import io.atomix.utils.concurrent.SingleThreadContext;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.zeebe.util.concurrency.ThreadGroups;
import java.util.Optional;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Creates Raft threads in a tenant thread group when one is configured, so the sampler charges
 * their CPU to the tenant. The threads never check the tenant's CPU budget gate, even when the
 * group's budget is exhausted, so Raft is accounted but never paused.
 */
final class ThreadGroupRaftThreadContextFactory implements RaftThreadContextFactory {

  private final Supplier<Optional<ThreadGroup>> threadGroupSupplier;

  ThreadGroupRaftThreadContextFactory(final Supplier<Optional<ThreadGroup>> threadGroupSupplier) {
    this.threadGroupSupplier = threadGroupSupplier;
  }

  @Override
  public ThreadContext createContext(
      final ThreadFactory factory, final Consumer<Throwable> uncaughtExceptionHandler) {
    final var threadFactory =
        threadGroupSupplier
            .get()
            .<ThreadFactory>map(group -> ThreadGroups.inGroup(group, factory, AtomixThread::new))
            .orElse(factory);
    return new SingleThreadContext(threadFactory, uncaughtExceptionHandler);
  }
}

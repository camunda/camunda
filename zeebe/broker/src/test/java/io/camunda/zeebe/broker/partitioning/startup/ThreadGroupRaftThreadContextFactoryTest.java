/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.utils.concurrent.AtomixThread;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ThreadGroupRaftThreadContextFactoryTest {

  @ParameterizedTest(name = "tenant group configured: {0}")
  @ValueSource(booleans = {true, false})
  void shouldPreserveFactorySetupAndUseTenantGroupWhenConfigured(final boolean hasTenantGroup)
      throws Exception {
    // given
    final Optional<ThreadGroup> group =
        hasTenantGroup ? Optional.of(new ThreadGroup("tenant")) : Optional.empty();
    final var factory = new ThreadGroupRaftThreadContextFactory(() -> group);
    final var initialized = new AtomicReference<Thread>();
    final var original = new AtomicReference<Thread>();
    final ThreadFactory threads =
        task -> {
          final var thread =
              new AtomixThread(
                  () -> {
                    initialized.set(Thread.currentThread());
                    task.run();
                  });
          original.set(thread);
          return thread;
        };

    // when
    try (final var context = factory.createContext(threads, error -> {})) {
      final var worker =
          CompletableFuture.supplyAsync(Thread::currentThread, context).get(5, TimeUnit.SECONDS);

      // then
      assertThat(worker).isSameAs(initialized.get());
      if (hasTenantGroup) {
        assertThat(group).containsSame(worker.getThreadGroup());
      } else {
        assertThat(worker).isSameAs(original.get());
      }
    }
  }
}

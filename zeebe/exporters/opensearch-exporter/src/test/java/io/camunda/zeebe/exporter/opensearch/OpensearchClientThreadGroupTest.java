/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.opensearch;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Spike for camunda#71023: does the OpenSearch client start its threads in the {@link ThreadGroup}
 * of the thread that creates it? The CPU budget of a physical tenant charges the threads of the
 * group of the tenant, so a thread that a client starts in another group is not charged.
 *
 * <p>The client is created as the exporter creates it in {@code open()}, on a thread of the tenant
 * group. No request is sent, so the test only looks at the threads that the client starts. The
 * group of a thread is read before the client is closed: {@link Thread#getThreadGroup()} returns
 * {@code null} once the thread has terminated.
 */
final class OpensearchClientThreadGroupTest {

  @Test
  void shouldStartTheClientThreadsInTheThreadGroupOfTheCallingThread() throws Exception {
    // given a thread group of a physical tenant, as the broker creates one for each tenant
    final var tenantGroup =
        new ThreadGroup(new ThreadGroup("physical-tenants"), "physical-tenant-t1");
    final var startedThreads = new AtomicReference<List<StartedThread>>();
    final var failure = new AtomicReference<Throwable>();

    // when the client is created on a thread of the tenant
    final var creator =
        new Thread(
            tenantGroup,
            () -> {
              final var before = liveThreads();
              try (final var client =
                  new OpensearchClient(
                      new OpensearchExporterConfiguration(), new SimpleMeterRegistry())) {
                startedThreads.set(startedSince(before));
              } catch (final Throwable e) {
                failure.set(e);
              }
            },
            "physical-tenant-t1-exporter-director");
    creator.start();
    creator.join();

    // then the client started its threads in the group of the tenant
    assertThat(failure.get()).isNull();
    startedThreads.get().forEach(t -> System.out.println(t.name() + " -> " + t.group()));
    assertThat(startedThreads.get())
        .as("the OpenSearch client must start threads of its own")
        .isNotEmpty();
    assertThat(startedThreads.get())
        .as("the threads that the OpenSearch client starts must be in the group of the tenant")
        .allMatch(t -> t.group() == tenantGroup);
  }

  private record StartedThread(String name, ThreadGroup group) {}

  private static List<StartedThread> startedSince(final Set<Thread> before) {
    final var started = liveThreads();
    started.removeAll(before);
    return started.stream().map(t -> new StartedThread(t.getName(), t.getThreadGroup())).toList();
  }

  private static Set<Thread> liveThreads() {
    // Thread.enumerate only sees the group of the calling thread, which would hide a thread that
    // the client started in another group
    return new HashSet<>(Thread.getAllStackTraces().keySet());
  }
}

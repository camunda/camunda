/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Spike for camunda#71023: does HikariCP start its threads in the {@link ThreadGroup} of the thread
 * that creates the pool? The CPU budget of a physical tenant charges the threads of the group of
 * the tenant, so a thread that a client starts in another group is not charged.
 *
 * <p>HikariCP builds the pool, and so the housekeeper thread, when the first connection is asked
 * for, not when the {@link com.zaxxer.hikari.HikariDataSource} is built. The group of the
 * housekeeper is therefore the group of the thread that first uses the pool, which is not
 * necessarily the thread that builds the registry. {@code RdbmsDataSources} builds the pools for
 * all physical tenants on the startup thread and shares each of them between the partitions of its
 * tenant.
 *
 * <p>The group of a thread is read before the pool is closed: {@link Thread#getThreadGroup()}
 * returns {@code null} once the thread has terminated.
 */
final class RdbmsDataSourcesThreadGroupTest {

  @Test
  void shouldStartTheHousekeeperInTheGroupOfTheThreadThatInitializesThePool() throws Exception {
    // given a registry that is built on the startup thread, as the broker builds it, so no pool has
    // opened a connection yet
    final var tenantGroup =
        new ThreadGroup(new ThreadGroup("physical-tenants"), "physical-tenant-t1");
    final var startedThreads = new AtomicReference<List<StartedThread>>();
    final var failure = new AtomicReference<Throwable>();

    try (final var registry =
        RdbmsDataSources.of(
            Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, h2Rdbms()),
            new SimpleMeterRegistry())) {
      final var dataSource =
          registry.exporterDataSourceFor(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);

      // when the exporter asks the pool for its first connection, on a thread of the tenant
      final var creator =
          new Thread(
              tenantGroup,
              () -> {
                final var before = liveThreads();
                try (final var connection = dataSource.getConnection()) {
                  startedThreads.set(startedSince(before));
                } catch (final Throwable e) {
                  failure.set(e);
                }
              },
              "physical-tenant-t1-exporter-director");
      creator.start();
      creator.join();
    }

    // then HikariCP started its housekeeper in the group of the tenant
    assertThat(failure.get()).isNull();
    startedThreads.get().forEach(t -> System.out.println(t.name() + " -> " + t.group()));
    assertThat(startedThreads.get()).as("HikariCP must start a housekeeper thread").isNotEmpty();
    assertThat(startedThreads.get())
        .as("the threads that HikariCP starts must be in the group of the tenant")
        .allMatch(t -> t.group() == tenantGroup);
  }

  private record StartedThread(String name, ThreadGroup group) {}

  private static Rdbms h2Rdbms() {
    final var rdbms = new Rdbms();
    rdbms.setUrl(
        "jdbc:h2:mem:thread-group-test-"
            + UUID.randomUUID()
            + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    rdbms.setUsername("sa");
    rdbms.setPassword("");
    return rdbms;
  }

  private static List<StartedThread> startedSince(final Set<Thread> before) {
    final var started = liveThreads();
    started.removeAll(before);
    return started.stream().map(t -> new StartedThread(t.getName(), t.getThreadGroup())).toList();
  }

  private static Set<Thread> liveThreads() {
    // Thread.enumerate only sees the group of the calling thread, which would hide a thread that
    // the pool started in another group
    return new HashSet<>(Thread.getAllStackTraces().keySet());
  }
}

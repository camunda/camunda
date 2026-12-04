/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.actor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.application.commons.actor.ActorIdleStrategyConfiguration.IdleStrategySupplier;
import io.camunda.application.commons.configuration.ActorPoolSizing;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

final class ActorSchedulerConfigurationTest {

  @TempDir private Path dataDirectory;

  private ActorScheduler sharedScheduler;
  private PhysicalTenantActorSchedulers tenantSchedulers;

  @AfterEach
  void tearDown() throws Exception {
    if (tenantSchedulers != null) {
      tenantSchedulers.close();
    }
    if (sharedScheduler != null) {
      sharedScheduler.close();
    }
    UnifiedConfigurationHelper.setCustomEnvironment(null);
  }

  @ParameterizedTest
  @CsvSource({
    "4, 2, 3, 2, 3",
    "4, 2, , 2, 4",
    "4, , 3, 4, 3",
    "4, , , 4, 4",
    "1, , , 1, 1",
    "0, , , 1, 1"
  })
  void shouldSizeTenantActorPool(
      final int localPartitions,
      final Integer cpuOverride,
      final Integer ioOverride,
      final int expectedCpuThreads,
      final int expectedIoThreads)
      throws Exception {
    // given a tenant with a local replica assignment and optional thread-count overrides
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.system.actor-pool.enabled", "true")
            .withProperty(
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.authorizations.enabled", "false");
    if (cpuOverride != null) {
      environment.setProperty(
          "camunda.physical-tenants.tenanta.system.actor-pool.cpu-thread-count",
          cpuOverride.toString());
    }
    if (ioOverride != null) {
      environment.setProperty(
          "camunda.physical-tenants.tenanta.system.actor-pool.io-thread-count",
          ioOverride.toString());
    }
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var tenantResolver = PhysicalTenantResolver.of(environment, rootConfig);
    final var schedulerConfiguration =
        new ActorSchedulerConfiguration.SchedulerConfiguration(
            1, 1, 0, false, "Broker", "node", true);
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            schedulerConfiguration,
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = actorSchedulerConfiguration.scheduler();
    tenantSchedulers =
        actorSchedulerConfiguration.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver, providerOf(sizingOf("tenanta", localPartitions)));

    // when
    final var threadNames =
        tenantThreadNames(tenantSchedulers.schedulingService("tenanta"), "count-tenant-threads");

    // then the explicit count wins for each thread type independently
    assertThat(threadNames)
        .filteredOn(name -> name.startsWith("tenanta-zb-actors-"))
        .hasSize(expectedCpuThreads);
    assertThat(threadNames)
        .filteredOn(name -> name.startsWith("tenanta-zb-fs-workers-"))
        .hasSize(expectedIoThreads);
  }

  @Test
  void shouldSizeEachTenantActorPoolFromItsOwnThreadCounts() throws Exception {
    // given two tenants that override the broker-wide default with distinct counts
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.system.actor-pool.enabled", "true")
            .withProperty("camunda.system.actor-pool.cpu-thread-count", "2")
            .withProperty("camunda.system.actor-pool.io-thread-count", "2")
            .withProperty(
                "camunda.physical-tenants.tenanta.system.actor-pool.cpu-thread-count", "1")
            .withProperty("camunda.physical-tenants.tenanta.system.actor-pool.io-thread-count", "2")
            .withProperty(
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.authorizations.enabled", "false")
            .withProperty(
                "camunda.physical-tenants.tenantb.system.actor-pool.cpu-thread-count", "3")
            .withProperty("camunda.physical-tenants.tenantb.system.actor-pool.io-thread-count", "5")
            .withProperty(
                "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                "tenantb")
            .withProperty(
                "camunda.physical-tenants.tenantb.security.authorizations.enabled", "false");
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var tenantResolver = PhysicalTenantResolver.of(environment, rootConfig);
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            new ActorSchedulerConfiguration.SchedulerConfiguration(
                1, 1, 0, false, "Broker", "node", true),
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = actorSchedulerConfiguration.scheduler();
    tenantSchedulers =
        actorSchedulerConfiguration.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver, providerOf(sizingOf("tenanta", 0)));

    // when each tenant's first actor is submitted
    final var tenantAThreads =
        tenantThreadNames(tenantSchedulers.schedulingService("tenanta"), "count-tenant-a-threads");
    final var tenantBThreads =
        tenantThreadNames(tenantSchedulers.schedulingService("tenantb"), "count-tenant-b-threads");

    // then each pool is sized from the counts of its own tenant
    assertThat(tenantAThreads).filteredOn(name -> name.startsWith("tenanta-zb-actors-")).hasSize(1);
    assertThat(tenantAThreads)
        .filteredOn(name -> name.startsWith("tenanta-zb-fs-workers-"))
        .hasSize(2);
    assertThat(tenantBThreads).filteredOn(name -> name.startsWith("tenantb-zb-actors-")).hasSize(3);
    assertThat(tenantBThreads)
        .filteredOn(name -> name.startsWith("tenantb-zb-fs-workers-"))
        .hasSize(5);
  }

  @Test
  void shouldUseSharedSchedulerWhenTenantActorPoolIsDisabled() throws Exception {
    // given a broker-wide pool with the tenant pools disabled
    final var environment = new MockEnvironment();
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var tenantResolver = PhysicalTenantResolver.of(environment, rootConfig);
    final var schedulerConfiguration =
        new ActorSchedulerConfiguration.SchedulerConfiguration(
            1, 1, 0, false, "Broker", "node", false);
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            schedulerConfiguration,
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = actorSchedulerConfiguration.scheduler();
    tenantSchedulers =
        actorSchedulerConfiguration.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver, providerOf(sizingOf("tenanta", 0)));

    // when an actor of a tenant is submitted
    final var tenantThread = threadNameOf(tenantSchedulers.schedulingService("default"));

    // then it runs on the broker-wide pool instead of a pool named after the tenant
    assertThat(tenantThread).isEqualTo("zb-actors-0");
    assertThat(threadNameOf(sharedScheduler)).isEqualTo(tenantThread);
  }

  @Test
  void shouldCreateTheThreadGroupsOfAllTenantsAsSiblings() throws Exception {
    // given two tenants that override the root pool
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.system.actor-pool.enabled", "true")
            .withProperty("camunda.system.actor-pool.cpu-thread-count", "1")
            .withProperty("camunda.system.actor-pool.io-thread-count", "1")
            .withProperty(
                "camunda.physical-tenants.tenanta.system.actor-pool.cpu-thread-count", "1")
            .withProperty("camunda.physical-tenants.tenanta.system.actor-pool.io-thread-count", "1")
            .withProperty(
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.authorizations.enabled", "false")
            .withProperty(
                "camunda.physical-tenants.tenantb.system.actor-pool.cpu-thread-count", "1")
            .withProperty("camunda.physical-tenants.tenantb.system.actor-pool.io-thread-count", "1")
            .withProperty(
                "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                "tenantb")
            .withProperty(
                "camunda.physical-tenants.tenantb.security.authorizations.enabled", "false");
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var tenantResolver = PhysicalTenantResolver.of(environment, rootConfig);
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            new ActorSchedulerConfiguration.SchedulerConfiguration(
                1, 1, 0, false, "Broker", "node", true),
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = actorSchedulerConfiguration.scheduler();
    tenantSchedulers =
        actorSchedulerConfiguration.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver, providerOf(sizingOf("tenanta", 0)));

    // when each tenant's first actor is submitted from a thread group of its own
    final var first =
        actorThreadGroupOf(tenantSchedulers.schedulingService("tenanta"), "creator-a");
    final var second =
        actorThreadGroupOf(tenantSchedulers.schedulingService("tenantb"), "creator-b");

    // then
    assertThat(first).isNotSameAs(second);
    assertThat(first.getParent()).isSameAs(second.getParent());
    assertThat(tenantSchedulers.threadGroupOf("tenanta")).containsSame(first);
    assertThat(tenantSchedulers.threadGroupOf("tenantb")).containsSame(second);
  }

  @Test
  void shouldCreateAFreshThreadGroupWhenATenantPoolIsRecreated() throws Exception {
    // given
    final var tenantId = "default";
    final var environment =
        new MockEnvironment().withProperty("camunda.system.actor-pool.enabled", "true");
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var configuration =
        new ActorSchedulerConfiguration(
            new ActorSchedulerConfiguration.SchedulerConfiguration(
                1, 1, 0, false, "Broker", "node", true),
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = configuration.scheduler();
    tenantSchedulers =
        configuration.physicalTenantActorSchedulers(
            sharedScheduler,
            PhysicalTenantResolver.of(environment, rootConfig),
            providerOf(sizingOf(tenantId, 1)));
    final var service = tenantSchedulers.schedulingService(tenantId);
    final var original = actorThreadGroupOf(service, "original-pool-creator");

    // when
    tenantSchedulers.release(tenantId).get(10, TimeUnit.SECONDS);
    final var replacement = actorThreadGroupOf(service, "replacement-pool-creator");

    // then
    assertThat(replacement).isNotSameAs(original);
    assertThat(replacement.getName()).isEqualTo(original.getName());
    assertThat(tenantSchedulers.threadGroupOf(tenantId)).containsSame(replacement);
  }

  @Test
  void shouldNotRequireASizingBeanWhenTheTenantPoolsAreDisabled() throws Exception {
    // given a gateway-like context: it has no broker properties, so no ActorPoolSizing bean, and
    // it cannot enable the tenant pools
    final var environment = new MockEnvironment();
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            new ActorSchedulerConfiguration.SchedulerConfiguration(
                1, 1, 0, false, "Gateway", "node", false),
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            new SimpleMeterRegistry());
    sharedScheduler = actorSchedulerConfiguration.scheduler();

    // when the schedulers are created from a provider that resolves nothing
    final ObjectProvider<ActorPoolSizing> noSizing = mock(ObjectProvider.class);
    tenantSchedulers =
        actorSchedulerConfiguration.physicalTenantActorSchedulers(
            sharedScheduler, PhysicalTenantResolver.of(environment, rootConfig), noSizing);

    // then the tenants run on the broker-wide pool, and the sizing is never asked for
    assertThat(threadNameOf(tenantSchedulers.schedulingService("default")))
        .isEqualTo("zb-actors-0");
    verifyNoInteractions(noSizing);
  }

  /**
   * The sizing of a broker whose tenant holds the given number of partitions, with nothing
   * persisted: the default count of its pool is derived from the static distribution.
   */
  private ActorPoolSizing sizingOf(final String tenantId, final int partitionCount) {
    return new ActorPoolSizing(
        new BrokerCfg(),
        new ResolvedDataDirectory(dataDirectory.toString()),
        Map.of(tenantId, partitionCount));
  }

  private static ObjectProvider<ActorPoolSizing> providerOf(final ActorPoolSizing sizing) {
    @SuppressWarnings("unchecked")
    final ObjectProvider<ActorPoolSizing> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(sizing);
    return provider;
  }

  private static String threadNameOf(final ActorSchedulingService schedulingService)
      throws Exception {
    final var threadName = new CompletableFuture<String>();
    schedulingService.submitActor(
        new Actor() {
          @Override
          protected void onActorStarted() {
            threadName.complete(Thread.currentThread().getName());
          }
        },
        SchedulingHints.cpuBound());
    return threadName.get(10, TimeUnit.SECONDS);
  }

  /**
   * The names of the threads of the given tenant's pool, created from a thread group of its own.
   */
  private static List<String> tenantThreadNames(
      final ActorSchedulingService tenantScheduler, final String creatorGroupName)
      throws Exception {
    final var threadGroup = actorThreadGroupOf(tenantScheduler, creatorGroupName);
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getThreadGroup() == threadGroup)
        .map(Thread::getName)
        .toList();
  }

  private static ThreadGroup actorThreadGroupOf(
      final ActorSchedulingService scheduler, final String creatorGroupName) throws Exception {
    final var actorGroup = new CompletableFuture<ThreadGroup>();
    final var actor =
        new Actor() {
          @Override
          protected void onActorStarted() {
            actorGroup.complete(Thread.currentThread().getThreadGroup());
          }
        };
    final var creator =
        new Thread(new ThreadGroup(creatorGroupName), () -> scheduler.submitActor(actor));
    creator.start();
    assertThat(creator.join(Duration.ofSeconds(10))).isTrue();
    try {
      return actorGroup.get(10, TimeUnit.SECONDS);
    } finally {
      actor.closeAsync().get(10, TimeUnit.SECONDS);
    }
  }
}

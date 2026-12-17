/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import static io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import io.camunda.application.commons.actor.GatewayActorScheduler;
import io.camunda.client.CamundaClient;
import io.camunda.configuration.system.CpuAllocation.CpuAllocationMode;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.cpu.CpuBudgetMetricsDoc;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies that embedded gateway actor work is tied to the physical tenant's {@link ThreadGroup}
 * and charged to {@code camunda.cpu.budget.used} when {@code camunda.system.cpu-allocation.mode} is
 * {@code fixed}, and remains uncharged and unregistered when the mode is {@code none}.
 */
@Timeout(180)
final class PhysicalTenantGatewayCpuAccountingIT {

  private static final String TENANT_A = "tenanta";

  private static final PhysicalTenantsITHelper TENANTS =
      PhysicalTenantsITHelper.builder()
          .withTenant(DEFAULT_TENANT_ID, Storage.none(), 1)
          .withTenant(TENANT_A, Storage.none(), 1)
          .build();

  @Test
  void shouldChargeGatewayActorWorkToOwningTenantWhenCpuAllocationIsFixed() throws Exception {
    try (final var broker =
        TENANTS
            .configure(new TestStandaloneBroker().withUnauthenticatedAccess())
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                  camunda.getSystem().getCpuAllocation().setShare(1.0);
                  camunda.getSystem().getCpuAllocation().setSamplePeriod(Duration.ofMillis(50));
                })
            .start()) {
      try (final var defaultClient = TENANTS.newClientBuilder(broker, DEFAULT_TENANT_ID).build();
          final var tenantAClient = TENANTS.newClientBuilder(broker, TENANT_A).build()) {
        awaitWritesAccepted(defaultClient);
        awaitWritesAccepted(tenantAClient);

        // Verify per-tenant gateway threads live in child ThreadGroups of their tenant ThreadGroups
        final var tenantSchedulers = broker.bean(PhysicalTenantActorSchedulers.class);
        final var gatewayScheduler = broker.bean(GatewayActorScheduler.class);
        final var meterRegistry = broker.bean(MeterRegistry.class);

        final var defaultTenantGroup =
            tenantSchedulers.threadGroupOf(DEFAULT_TENANT_ID).orElseThrow();
        final var tenantAGroup = tenantSchedulers.threadGroupOf(TENANT_A).orElseThrow();

        final var tenantAGateway = gatewayScheduler.tenantScheduler(TENANT_A).orElseThrow();
        final var defaultGateway =
            gatewayScheduler.tenantScheduler(DEFAULT_TENANT_ID).orElseThrow();

        final var tenantAGatewayThread = awaitThread(tenantAGateway);
        final var defaultGatewayThread = awaitThread(defaultGateway);

        assertThat(tenantAGatewayThread.getName())
            .isEqualTo("gateway-" + TENANT_A + "-zb-actors-0");
        assertThat(tenantAGatewayThread.getThreadGroup().getParent()).isSameAs(tenantAGroup);
        assertThat(defaultGatewayThread.getName())
            .isEqualTo("gateway-" + DEFAULT_TENANT_ID + "-zb-actors-0");
        assertThat(defaultGatewayThread.getThreadGroup().getParent()).isSameAs(defaultTenantGroup);

        // Wait for baseline CPU samples of both tenants
        await("both tenants have CPU budget samples")
            .atMost(Duration.ofSeconds(15))
            .untilAsserted(
                () -> {
                  assertThat(periodsCounter(meterRegistry, TENANT_A)).isGreaterThanOrEqualTo(2.0);
                  assertThat(periodsCounter(meterRegistry, DEFAULT_TENANT_ID))
                      .isGreaterThanOrEqualTo(2.0);
                });

        final double tenantAUsedBefore = usedCounter(meterRegistry, TENANT_A);
        final double defaultUsedBefore = usedCounter(meterRegistry, DEFAULT_TENANT_ID);

        // when - burn CPU on tenant A's gateway actor thread while default tenant is idle
        final var keepBurning = new AtomicBoolean(true);
        final var burnStarted = new CompletableFuture<Void>();
        tenantAGateway.submitActor(
            new Actor() {
              @Override
              protected void onActorStarted() {
                burnStarted.complete(null);
                long sink = 0;
                while (keepBurning.get()) {
                  for (int i = 0; i < 10_000; i++) {
                    sink += i * 31L;
                  }
                }
                if (sink == Long.MIN_VALUE) {
                  throw new AssertionError("unreachable");
                }
              }
            });
        burnStarted.get(10, TimeUnit.SECONDS);

        try {
          // then - tenant A's gateway CPU is charged to tenant A
          await("tenant A gateway CPU appears in camunda.cpu.budget.used")
              .atMost(Duration.ofSeconds(15))
              .untilAsserted(
                  () ->
                      assertThat(usedCounter(meterRegistry, TENANT_A) - tenantAUsedBefore)
                          .isGreaterThan(0.05));
        } finally {
          keepBurning.set(false);
        }

        // and default tenant's CPU budget was not consumed by tenant A's gateway work
        assertThat(usedCounter(meterRegistry, DEFAULT_TENANT_ID) - defaultUsedBefore)
            .isLessThan(0.02);
      }
    }
  }

  @Test
  void shouldNotRegisterOrChargeGatewayActorsWhenCpuAllocationModeIsNone() {
    try (final var broker =
        TENANTS
            .configure(new TestStandaloneBroker().withUnauthenticatedAccess())
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.NONE);
                })
            .start()) {
      try (final var defaultClient = TENANTS.newClientBuilder(broker, DEFAULT_TENANT_ID).build();
          final var tenantAClient = TENANTS.newClientBuilder(broker, TENANT_A).build()) {
        awaitWritesAccepted(defaultClient);
        awaitWritesAccepted(tenantAClient);

        final var gatewayScheduler = broker.bean(GatewayActorScheduler.class);
        final var meterRegistry = broker.bean(MeterRegistry.class);

        assertThat(gatewayScheduler.tenantScheduler(TENANT_A)).isEmpty();
        assertThat(gatewayScheduler.tenantScheduler(DEFAULT_TENANT_ID)).isEmpty();
        assertThat(Thread.getAllStackTraces().keySet().stream().map(Thread::getName))
            .noneMatch(
                name ->
                    name.startsWith("gateway-" + TENANT_A + "-")
                        || name.startsWith("gateway-" + DEFAULT_TENANT_ID + "-"));
        assertThat(meterRegistry.find(CpuBudgetMetricsDoc.USED.getName()).meters()).isEmpty();
      }
    }
  }

  private static Thread awaitThread(final ActorSchedulingService service) throws Exception {
    final var thread = new CompletableFuture<Thread>();
    service.submitActor(
        new Actor() {
          @Override
          protected void onActorStarted() {
            thread.complete(Thread.currentThread());
          }
        });
    return thread.get(10, TimeUnit.SECONDS);
  }

  private static void awaitWritesAccepted(final CamundaClient client) {
    await("tenant accepts writes")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThatCode(
                        () ->
                            client
                                .newPublishMessageCommand()
                                .messageName("gateway-cpu-msg")
                                .correlationKey(UUID.randomUUID().toString())
                                .requestTimeout(Duration.ofSeconds(5))
                                .send()
                                .join())
                    .doesNotThrowAnyException());
  }

  private static double usedCounter(final MeterRegistry registry, final String tenantId) {
    final var counter =
        registry
            .find(CpuBudgetMetricsDoc.USED.getName())
            .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId)
            .functionCounter();
    return counter == null ? 0.0 : counter.count();
  }

  private static double periodsCounter(final MeterRegistry registry, final String tenantId) {
    final var counter =
        registry
            .find(CpuBudgetMetricsDoc.PERIODS.getName())
            .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId)
            .functionCounter();
    return counter == null ? 0.0 : counter.count();
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import io.camunda.client.CamundaClient;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies that, with an actor pool per physical tenant, a tenant that blocks all of its actor
 * threads does not stall its neighbour. The test occupies tenant A's only CPU thread, standing in
 * for a long-running job such as a slow FEEL evaluation.
 *
 * <p>With the tenant pools disabled, the partitions of all tenants run on the broker-wide
 * scheduler, so a tenant that blocks its threads takes them from its neighbour.
 */
@ZeebeIntegration
final class PhysicalTenantActorPoolIsolationIT {

  private static final String TENANT_A = "tenanta";
  private static final int DEFAULT_PARTITION_COUNT = 3;

  private static final PhysicalTenantsITHelper TENANTS =
      PhysicalTenantsITHelper.builder()
          .withTenant(
              PhysicalTenantsITHelper.DEFAULT_TENANT_ID, Storage.none(), DEFAULT_PARTITION_COUNT)
          .withTenant(TENANT_A, Storage.none(), 1)
          .build();

  @TestZeebe(partitionCount = DEFAULT_PARTITION_COUNT)
  private final TestStandaloneBroker broker =
      TENANTS
          .configure(new TestStandaloneBroker().withUnauthenticatedAccess())
          .withUnifiedConfig(camunda -> camunda.getSystem().getActorPool().setEnabled(true));

  @AutoClose private CamundaClient defaultClient;
  @AutoClose private CamundaClient tenantAClient;

  @BeforeEach
  void beforeEach() {
    defaultClient =
        TENANTS.newClientBuilder(broker, PhysicalTenantsITHelper.DEFAULT_TENANT_ID).build();
    tenantAClient = TENANTS.newClientBuilder(broker, TENANT_A).build();

    awaitWritesAccepted(defaultClient);
    awaitWritesAccepted(tenantAClient);
  }

  @Test
  void shouldNotStallNeighbourWhenTenantBlocksItsActorThreads() throws InterruptedException {
    // given - tenant A's only CPU thread is blocked
    final var release = new CountDownLatch(1);
    final var blockedThread = new AtomicReference<String>();
    final var tenantAPartition = awaitPartition(TENANT_A);
    tenantAPartition.run(
        () -> {
          blockedThread.set(Thread.currentThread().getName());
          try {
            release.await();
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });

    try {
      await("tenant A's actor thread is blocked")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(blockedThread).hasValue("tenanta-zb-actors-0"));

      // when - then: the default tenant keeps accepting and processing writes
      for (int i = 0; i < 20; i++) {
        assertThatCode(() -> publishMessage(defaultClient)).doesNotThrowAnyException();
      }
    } finally {
      release.countDown();
    }

    // and tenant A recovers once its thread is released
    awaitWritesAccepted(tenantAClient);
  }

  @Test
  void shouldSizeEachActorPoolFromItsOwnPartitions() {
    // given
    final var defaultTenant = PhysicalTenantsITHelper.DEFAULT_TENANT_ID;
    final var defaultPartition = awaitPartition(defaultTenant);
    final var tenantAPartition = awaitPartition(TENANT_A);

    // when
    final var defaultThreads = actorThreadNames(defaultPartition, defaultTenant);
    final var tenantAThreads = actorThreadNames(tenantAPartition, TENANT_A);

    // then
    assertThat(defaultThreads)
        .containsExactlyInAnyOrder(
            defaultTenant + "-zb-actors-0",
            defaultTenant + "-zb-actors-1",
            defaultTenant + "-zb-actors-2",
            defaultTenant + "-zb-fs-workers-0",
            defaultTenant + "-zb-fs-workers-1",
            defaultTenant + "-zb-fs-workers-2");
    assertThat(tenantAThreads)
        .containsExactlyInAnyOrder(TENANT_A + "-zb-actors-0", TENANT_A + "-zb-fs-workers-0");
  }

  private static List<String> actorThreadNames(
      final ZeebePartition partition, final String tenantId) {
    final var group = new AtomicReference<ThreadGroup>();
    partition.run(() -> group.set(Thread.currentThread().getThreadGroup()));
    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(group.get()).isNotNull());
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getThreadGroup() == group.get())
        .map(Thread::getName)
        .filter(
            name ->
                name.startsWith(tenantId + "-zb-actors-")
                    || name.startsWith(tenantId + "-zb-fs-workers-"))
        .toList();
  }

  private ZeebePartition awaitPartition(final String tenantId) {
    final var reference = new AtomicReference<ZeebePartition>();
    await("partition of " + tenantId + " exists")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var partitions =
                  broker
                      .bean(Broker.class)
                      .getBrokerContext()
                      .getPartitionManagers()
                      .get(tenantId)
                      .getZeebePartitions();
              assertThat(partitions).isNotEmpty();
              reference.set(partitions.iterator().next());
            });
    return reference.get();
  }

  private static void awaitWritesAccepted(final CamundaClient client) {
    await("tenant accepts writes")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () -> assertThatCode(() -> publishMessage(client)).doesNotThrowAnyException());
  }

  private static void publishMessage(final CamundaClient client) {
    client
        .newPublishMessageCommand()
        .messageName("actor-pool-msg")
        .correlationKey(UUID.randomUUID().toString())
        .requestTimeout(Duration.ofSeconds(5))
        .send()
        .join();
  }
}

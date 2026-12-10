/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.impl.containers.CamundaContainer;
import io.camunda.zeebe.config.DefinitionSuspenderProperties;
import io.camunda.zeebe.suspender.DefinitionSuspensionMeter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs one short cycle of {@link DefinitionSuspensionMeter} against a real cluster, to check that
 * the target process deploys, the instances wait on their timers, and the suspend and resume batch
 * operations cover every instance. One container per test, so each batch sees only its own
 * instances.
 */
@Testcontainers
class DefinitionSuspensionMeterIT {

  private static final int INSTANCE_COUNT = 20;

  @Container
  private final CamundaContainer camunda = CamundaContainerProvider.createCamundaContainer();

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private CamundaClient client;
  private DefinitionSuspensionMeter meter;

  @BeforeEach
  void setUp() {
    client =
        CamundaClient.newClientBuilder()
            .grpcAddress(camunda.getGrpcApiAddress())
            .restAddress(camunda.getRestApiAddress())
            .build();
  }

  @AfterEach
  void tearDown() {
    if (meter != null) {
      meter.close();
    }
    if (client != null) {
      client.close();
    }
  }

  @Test
  void shouldSuspendAndResumeEveryInstanceWithTheDefinition() {
    // given
    final var cfg = shortCycle();
    cfg.setTimerOffset(Duration.ofHours(1));

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", INSTANCE_COUNT);
    assertThat(batchItems("suspend", "completed")).isEqualTo(INSTANCE_COUNT);
    assertThat(batchItems("suspend", "failed")).isZero();
    assertThat(batchItems("resume", "failed")).isZero();
    assertThat(registry.counter("definition_suspender_created_instances_total").count())
        .isEqualTo(INSTANCE_COUNT);
  }

  @Test
  void shouldCompleteInstancesWhoseTimersCameDueWhileSuspended() {
    // given
    final var cfg = shortCycle();
    cfg.setHoldDuration(Duration.ofSeconds(20));
    cfg.setTimerOffset(Duration.ofSeconds(10));

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", INSTANCE_COUNT);
    await()
        .atMost(Duration.ofMinutes(1))
        .untilAsserted(
            () ->
                assertThat(countInstances(cfg.getProcessId(), ProcessInstanceState.COMPLETED))
                    .isEqualTo(INSTANCE_COUNT));
  }

  private DefinitionSuspenderProperties shortCycle() {
    final var cfg = new DefinitionSuspenderProperties();
    cfg.setInstanceCount(INSTANCE_COUNT);
    cfg.setFillRate(20);
    cfg.setFillMargin(Duration.ofSeconds(5));
    cfg.setVisibilityTimeout(Duration.ofMinutes(1));
    cfg.setHoldDuration(Duration.ofSeconds(5));
    cfg.setTimerSpread(Duration.ofSeconds(2));
    cfg.setSettle(Duration.ofSeconds(1));
    cfg.setCycleGap(Duration.ofHours(1));
    cfg.setBatchPollInterval(Duration.ofMillis(500));
    cfg.setBatchTimeout(Duration.ofMinutes(1));
    return cfg;
  }

  private void startMeter(final DefinitionSuspenderProperties cfg) {
    meter =
        new DefinitionSuspensionMeter(
            registry, Executors.newSingleThreadScheduledExecutor(), client, client, cfg);
    meter.start();
  }

  private void awaitBatchItems(final String operation, final String outcome, final int expected) {
    await()
        .atMost(Duration.ofMinutes(3))
        .untilAsserted(() -> assertThat(batchItems(operation, outcome)).isEqualTo(expected));
  }

  private double batchItems(final String operation, final String outcome) {
    final Gauge gauge =
        registry
            .find("definition_suspender_batch_items")
            .tag("op", operation)
            .tag("outcome", outcome)
            .gauge();
    return gauge == null ? -1 : gauge.value();
  }

  private long countInstances(final String processId, final ProcessInstanceState state) {
    return client
        .newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processId).state(state))
        .send()
        .join()
        .page()
        .totalItems();
  }
}

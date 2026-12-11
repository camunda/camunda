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
import io.camunda.zeebe.config.DefinitionSuspenderProperties.SuspendMode;
import io.camunda.zeebe.suspender.DefinitionSuspensionMeter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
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
    final var cfg = singleCycle();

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
    final var cfg = singleCycle();
    cfg.setHoldDuration(Duration.ofSeconds(20));
    cfg.setBufferedTimerCount(5);
    cfg.setBufferedTimerOffset(Duration.ofSeconds(8));
    cfg.setBufferedTimerSpread(Duration.ofSeconds(1));

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", INSTANCE_COUNT);
    await()
        .atMost(Duration.ofMinutes(1))
        .untilAsserted(
            () ->
                assertThat(countInstances(cfg.getProcessId(), ProcessInstanceState.COMPLETED))
                    .isEqualTo(5));
    assertThat(countInstances(cfg.getProcessId(), ProcessInstanceState.ACTIVE))
        .isEqualTo(INSTANCE_COUNT - 5);
  }

  @Test
  void shouldSuspendAndResumeEveryVersionWithItsInstances() {
    // given
    final var cfg = singleCycle();
    cfg.setVersionCount(50);
    cfg.setInstanceCount(100);
    cfg.setFillRate(50);

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", 100);
    assertThat(batchItems("suspend", "completed")).isEqualTo(100);
    assertThat(changedVersions("suspend")).isEqualTo(50);
    assertThat(changedVersions("resume")).isEqualTo(50);
  }

  @Test
  void shouldSuspendAndResumeTheInstancesByBatchOperationWithoutTheDefinition() {
    // given
    final var cfg = singleCycle();
    cfg.setSuspendMode(SuspendMode.INSTANCES);

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", INSTANCE_COUNT);
    assertThat(batchItems("suspend", "completed")).isEqualTo(INSTANCE_COUNT);
    assertThat(changedVersions("suspend")).isEqualTo(-1);
  }

  @Test
  void shouldSuspendHeavyInstancesAndCancelThemAfterTheCycle() {
    // given
    final var cfg = singleCycle();
    cfg.setBpmnPath("bpmn/definition_suspend_heavy_target.bpmn");
    cfg.setProcessId("definitionSuspendHeavyTarget");
    cfg.setInstanceCount(5);
    cfg.setFillRate(5);
    cfg.setJobCount(2);
    cfg.setSubscriptionCount(2);
    cfg.setTimerCount(10);
    cfg.setRecreateEachCycle(true);
    cfg.setSettle(Duration.ofSeconds(1));

    // when
    startMeter(cfg);

    // then
    awaitBatchItems("resume", "completed", 5);
    assertThat(batchItems("suspend", "completed")).isEqualTo(5);
    await()
        .atMost(Duration.ofMinutes(1))
        .untilAsserted(
            () ->
                assertThat(countInstances(cfg.getProcessId(), ProcessInstanceState.TERMINATED))
                    .isGreaterThanOrEqualTo(5));
  }

  @Test
  void shouldHandStartEventsOverToThePreviousVersionAndBack() {
    // given
    final var cfg = singleCycle();
    cfg.setBpmnPath("bpmn/definition_suspend_start_events.bpmn");
    cfg.setProcessId("definitionSuspendStartEvents");
    cfg.setVersionCount(2);
    cfg.setInstanceCount(0);
    cfg.setLatestVersionOnly(true);
    cfg.setStartEventRate(2);
    cfg.setHoldDuration(Duration.ofSeconds(25));

    // when
    startMeter(cfg);

    // then
    await()
        .atMost(Duration.ofMinutes(3))
        .untilAsserted(
            () -> {
              for (final String type : List.of("message", "signal", "conditional", "timer")) {
                assertThat(handovers("suspend", type)).describedAs(type).isPositive();
                assertThat(handovers("resume", type)).describedAs(type).isPositive();
                assertThat(startEvents(type, "v1")).describedAs(type).isPositive();
              }
            });
    assertThat(changedVersions("suspend")).isEqualTo(1);
    assertThat(registry.find("definition_suspender_start_duplicates_total").counter()).isNull();
  }

  @Test
  void shouldTimeUntilNewDeploymentsAreUsableWhileSuspending() {
    // given
    final var cfg = singleCycle();
    cfg.setHoldDuration(Duration.ofSeconds(15));
    cfg.setDeployProbeInterval(Duration.ofSeconds(2));

    // when
    startMeter(cfg);

    // then
    await()
        .atMost(Duration.ofMinutes(2))
        .untilAsserted(
            () ->
                assertThat(
                        registry.find("definition_suspender_deploy_probe_usable_duration").timers())
                    .extracting(t -> t.getId().getTag("phase"))
                    .contains("holding"));
    assertThat(registry.find("definition_suspender_deploy_probe_timeouts_total").counter())
        .isNull();
    assertThat(registry.find("definition_suspender_deploy_probe_errors_total").counter()).isNull();
  }

  /** A cycle whose settle outlasts the test, so the meter runs it only once. */
  private DefinitionSuspenderProperties singleCycle() {
    final var cfg = new DefinitionSuspenderProperties();
    cfg.setInstanceCount(INSTANCE_COUNT);
    cfg.setFillRate(20);
    cfg.setDeployRate(100);
    cfg.setQuietBeforeSuspend(Duration.ofSeconds(5));
    cfg.setVisibilityTimeout(Duration.ofMinutes(1));
    cfg.setHoldDuration(Duration.ofSeconds(5));
    cfg.setSettle(Duration.ofHours(1));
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

  private double changedVersions(final String operation) {
    final Gauge gauge =
        registry.find("definition_suspender_changed_versions").tag("op", operation).gauge();
    return gauge == null ? -1 : gauge.value();
  }

  private long handovers(final String operation, final String type) {
    final var timer =
        registry
            .find("definition_suspender_handover_duration")
            .tag("op", operation)
            .tag("type", type)
            .timer();
    return timer == null ? 0 : timer.count();
  }

  private double startEvents(final String type, final String version) {
    final var counter =
        registry
            .find("definition_suspender_start_events_total")
            .tag("type", type)
            .tag("version", version)
            .counter();
    return counter == null ? 0 : counter.count();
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

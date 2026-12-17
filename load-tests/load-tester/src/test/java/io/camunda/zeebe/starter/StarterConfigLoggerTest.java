/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.StarterProperties;
import io.camunda.zeebe.config.StarterProperties.WorkloadModel;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

final class StarterConfigLoggerTest {

  @Test
  void shouldDescribeTheStarterSettingsAndBothClients() {
    // given
    final var starterProperties = new StarterProperties();
    starterProperties.setThreads(3);
    starterProperties.setRate(50);
    starterProperties.setWorkloadModel(WorkloadModel.CLOSED);
    starterProperties.setPayloadPath("bpmn/small_payload.json");
    starterProperties.setDurationLimit(600);
    final var properties = new LoadTesterProperties();
    properties.setStarter(starterProperties);
    properties.setMonitorDataAvailabilityInterval(Duration.ofMillis(500));
    final var clients = new LinkedHashMap<String, CamundaClientProperties>();
    clients.put("main", new CamundaClientProperties());
    clients.put("query", new CamundaClientProperties());
    final var logger =
        new StarterConfigLogger(properties, new MultiCamundaClientProperties(clients, "main"));

    // when
    final var line = logger.describe();

    // then — one line, with the values that no other log line shows
    assertThat(line)
        .startsWith(
            "Starter config: threads=3, maxInFlightRequests=50, "
                + "payloadPath=bpmn/small_payload.json, durationLimit=600, "
                + "availabilityCheckInterval=PT0.5S, clients=[main{")
        .contains("}, query{")
        .doesNotContain("\n");
  }

  @Test
  @Timeout(30)
  void shouldLogBeforeTheProcessDeployerWaitsForTheCluster() {
    // given — the deployer is registered first, as component scanning does it, so only its
    // dependency on the logger can make the logger run first
    final var events = new ArrayList<String>();
    final var connectionMonitor = mock(ConnectionMonitor.class);
    doAnswer(
            invocation -> {
              events.add("waiting for the cluster");
              return null;
            })
        .when(connectionMonitor)
        .awaitAndPrintTopology();
    final var client = clientAcceptingDeployments();

    try (final var context = new AnnotationConfigApplicationContext()) {
      context.getEnvironment().setActiveProfiles("starter");
      context.registerBean(
          ProcessDeployer.class,
          () ->
              new ProcessDeployer(
                  client,
                  new LoadTesterProperties(),
                  connectionMonitor,
                  mock(StarterLivenessIndicator.class)));
      context.registerBean(
          "starterConfigLogger",
          RecordingConfigLogger.class,
          () -> new RecordingConfigLogger(events));

      // when
      context.refresh();
    }

    // then
    assertThat(events).containsExactly("configuration logged", "waiting for the cluster");
  }

  private static CamundaClient clientAcceptingDeployments() {
    final var client = mock(CamundaClient.class);
    final var firstStep = mock(DeployResourceCommandStep1.class);
    final var nextStep = mock(DeployResourceCommandStep2.class, RETURNS_DEEP_STUBS);
    when(client.newDeployResourceCommand()).thenReturn(firstStep);
    when(firstStep.addResourceFromClasspath(anyString())).thenReturn(nextStep);
    when(nextStep.send().join().getProcesses()).thenReturn(List.of());
    return client;
  }

  /** Records when the line is built, which {@code @PostConstruct} triggers. */
  private static final class RecordingConfigLogger extends StarterConfigLogger {

    private final List<String> events;

    private RecordingConfigLogger(final List<String> events) {
      super(new LoadTesterProperties(), new MultiCamundaClientProperties(Map.of(), null));
      this.events = events;
    }

    @Override
    String describe() {
      events.add("configuration logged");
      return super.describe();
    }
  }
}

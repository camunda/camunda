/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.exporter;

import static io.camunda.zeebe.test.StableValuePredicate.hasStableValue;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Restarts an exporter with new arguments on every partition of a broker. */
@Timeout(2 * 60)
@ZeebeIntegration
final class ExporterRestartIT {
  private static final String EXPORTER_ID = "restarted";

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(1)
          .withPartitionsCount(2)
          .withReplicationFactor(1)
          .withBrokerConfig(
              broker ->
                  broker.withExporter(
                      EXPORTER_ID,
                      config -> {
                        config.setClassName(GenerationExporter.class.getName());
                        config.setArgs(Map.of("generation", "first"));
                      }))
          .build();

  @AutoClose private CamundaClient client;

  @BeforeEach
  void setUp() {
    GenerationExporter.EXPORTED.clear();
    client = cluster.newClientBuilder().build();
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess("process").startEvent().endEvent().done(), "process.bpmn")
        .send()
        .join();
  }

  @Test
  void shouldExportFromTheSamePositionWithTheNewArguments() {
    // given
    createProcessInstances(4);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .during(Duration.ofSeconds(2))
        .until(GenerationExporter.EXPORTED::size, hasStableValue());
    final var exportedBefore = List.copyOf(GenerationExporter.EXPORTED);

    // when
    cluster
        .brokers()
        .values()
        .iterator()
        .next()
        .bean(Broker.class)
        .getBrokerContext()
        .getPartitionManager()
        .restartExporter(EXPORTER_ID, Map.of("generation", "second"))
        .join();
    createProcessInstances(4);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(GenerationExporter.EXPORTED)
                    .filteredOn(exported -> exported.generation().equals("second"))
                    .extracting(Exported::partitionId)
                    .contains(1, 2));
    for (final var partitionId : List.of(1, 2)) {
      final var lastBefore =
          exportedBefore.stream()
              .filter(exported -> exported.partitionId() == partitionId)
              .mapToLong(Exported::position)
              .max()
              .orElseThrow();
      assertThat(GenerationExporter.EXPORTED)
          .filteredOn(
              exported ->
                  exported.partitionId() == partitionId && exported.generation().equals("second"))
          .extracting(Exported::position)
          .allSatisfy(position -> assertThat(position).isGreaterThan(lastBefore));
    }
  }

  private void createProcessInstances(final int count) {
    for (int i = 0; i < count; i++) {
      client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();
    }
  }

  record Exported(String generation, int partitionId, long position) {}

  /** Acknowledges every record, and records which arguments it was exported with. */
  public static final class GenerationExporter implements Exporter {
    static final List<Exported> EXPORTED = new CopyOnWriteArrayList<>();

    private String generation;
    private Controller controller;

    @Override
    public void configure(final Context context) {
      generation = (String) context.getConfiguration().getArguments().get("generation");
    }

    @Override
    public void open(final Controller controller) {
      this.controller = controller;
    }

    @Override
    public void export(final Record<?> record) {
      EXPORTED.add(new Exported(generation, record.getPartitionId(), record.getPosition()));
      controller.updateLastExportedRecordPosition(record.getPosition());
    }
  }
}

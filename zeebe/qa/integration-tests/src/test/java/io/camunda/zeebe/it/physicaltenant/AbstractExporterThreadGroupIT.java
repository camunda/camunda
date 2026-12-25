/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import static io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride.CAMUNDA_EXPORTER_NAME;
import static io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.configuration.data.Exporter;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.management.cluster.ConfigurationChange.StatusEnum;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.actuator.ExportersActuator;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Inspects secondary-storage workers across the test JVM")
@Timeout(180)
abstract class AbstractExporterThreadGroupIT {

  private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(30);
  private static final String OTHER_TENANT = "workercheck";
  private static final String LEGACY_EXPORTER_ID = "legacy-exporter";

  abstract Storage storageFor(String tenantId);

  abstract List<String> workerPrefixes(String tenantId);

  List<String> configureSearchExporters(final TestStandaloneBroker broker) {
    return List.of();
  }

  final List<String> configureLegacySearchExporter(
      final TestStandaloneBroker broker, final String className, final String url) {
    broker
        .withExporter(
            LEGACY_EXPORTER_ID,
            config -> {
              config.setClassName(className);
              config.setArgs(
                  Map.of("url", url, "index", Map.of("prefix", "legacy-" + DEFAULT_TENANT_ID)));
            })
        .withPtConfig(
            OTHER_TENANT,
            camunda -> {
              final var exporter = new Exporter();
              exporter.setArgs(Map.of("index", Map.of("prefix", "legacy-" + OTHER_TENANT)));
              camunda.getData().getExporters().put(LEGACY_EXPORTER_ID, exporter);
            })
        .withProperty(
            "camunda.physical-tenants." + OTHER_TENANT + ".data.exporters-assigned[0]",
            LEGACY_EXPORTER_ID);
    return List.of(CAMUNDA_EXPORTER_NAME, LEGACY_EXPORTER_ID);
  }

  @Test
  void shouldRunExporterWorkersInTheirPhysicalTenantsThreadGroup() {
    // given a real broker with a dedicated scheduler for each physical tenant
    final var tenants =
        PhysicalTenantsITHelper.builder()
            .withTenant(DEFAULT_TENANT_ID, storageFor(DEFAULT_TENANT_ID))
            .withTenant(OTHER_TENANT, storageFor(OTHER_TENANT))
            .build();
    try (final var broker = new TestStandaloneBroker()) {
      tenants.configure(
          broker
              .withUnauthenticatedAccess()
              .withCreateSchema(true)
              .withProperty("camunda.system.actor-pool.enabled", "true"));
      final var searchExporterIds = configureSearchExporters(broker);
      broker.start();

      // when each tenant has written a process definition to secondary storage
      for (final var tenantId : tenants.tenantIds()) {
        awaitExport(tenants, broker, tenantId);
      }

      // then all observed exporter workers belong to the corresponding tenant's scheduler
      final var schedulers = broker.bean(PhysicalTenantActorSchedulers.class);
      for (final var tenantId : tenants.tenantIds()) {
        assertThat(schedulers.threadGroupOf(tenantId))
            .as("scheduler thread group for %s", tenantId)
            .hasValueSatisfying(
                group -> assertExporterWorkers(broker, tenantId, group, searchExporterIds));
      }
    }
  }

  private static void awaitExport(
      final PhysicalTenantsITHelper tenants,
      final TestStandaloneBroker broker,
      final String tenantId) {
    try (final var client = tenants.newClientBuilder(broker, tenantId).build()) {
      final var processId = Strings.newRandomValidBpmnId();
      final var process = Bpmn.createExecutableProcess(processId).startEvent().endEvent().done();
      final long processKey = tenants.deploy(client, process, processId);
      await("process definition exported for " + tenantId)
          .atMost(WAIT_TIMEOUT)
          .untilAsserted(
              () ->
                  assertThat(
                          client
                              .newProcessDefinitionSearchRequest()
                              .filter(f -> f.processDefinitionKey(processKey))
                              .send()
                              .join()
                              .items())
                      .hasSize(1));
    }
  }

  void assertExporterWorkers(
      final TestStandaloneBroker broker,
      final String tenantId,
      final ThreadGroup expectedGroup,
      final List<String> searchExporterIds) {
    final var actuator = ExportersActuator.of(broker);
    final var cluster = ClusterActuator.of(broker);
    for (final var exporterId : searchExporterIds) {
      // The prefixes identify the transport, not the tenant or the exporter. Disable one exporter
      // at a time to identify its workers by which Thread instances stop, even in the wrong group.
      final var before = snapshotWorkers(workerPrefixes(tenantId));
      final var description = exporterId + " for physical tenant " + tenantId;
      final var change = actuator.disableExporter(exporterId, tenantId);
      await(description + " disabled")
          .atMost(WAIT_TIMEOUT)
          .untilAsserted(
              () ->
                  assertThat(cluster.getChange(change.getChangeId()).getStatus())
                      .isEqualTo(StatusEnum.COMPLETED));
      final var stopped =
          awaitWorkers(
              tenantId,
              description,
              () -> before.stream().filter(worker -> !worker.thread().isAlive()).toList());
      assertWorkerGroups(stopped, expectedGroup, description);
    }

    // The gateway readers can stay up once both exporters have been disabled.
    await("no transport workers remain in the group for " + tenantId)
        .atMost(WAIT_TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(snapshotWorkers(workerPrefixes(tenantId)))
                    .filteredOn(worker -> worker.group() == expectedGroup)
                    .isEmpty());
  }

  static void assertWorkerGroups(
      final List<Worker> workers, final ThreadGroup expectedGroup, final String description) {
    assertThat(workers)
        .as("workers for %s", description)
        .isNotEmpty()
        .allSatisfy(
            worker ->
                assertThat(worker.group())
                    .as("thread group for %s", worker.thread().getName())
                    .isSameAs(expectedGroup));
  }

  final List<Worker> awaitWorkers(
      final String tenantId, final String description, final Supplier<List<Worker>> workers) {
    return await("workers for " + description)
        .atMost(WAIT_TIMEOUT)
        .until(
            workers::get,
            observed ->
                workerPrefixes(tenantId).stream()
                    .allMatch(
                        prefix -> observed.stream().anyMatch(worker -> worker.matches(prefix))));
  }

  static List<Worker> snapshotWorkers(final List<String> prefixes) {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> prefixes.stream().anyMatch(thread.getName()::startsWith))
        .map(thread -> new Worker(thread, thread.getThreadGroup()))
        .filter(worker -> worker.group() != null)
        .toList();
  }

  record Worker(Thread thread, ThreadGroup group) {
    boolean matches(final String prefix) {
      return thread.getName().startsWith(prefix);
    }
  }
}

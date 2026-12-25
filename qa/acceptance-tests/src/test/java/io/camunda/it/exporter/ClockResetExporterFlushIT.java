/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.exporter;

import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.client.CamundaClient;
import io.camunda.qa.util.cluster.TestCamundaApplication;
import io.camunda.qa.util.multidb.MultiDbConfigurator;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.agrona.CloseHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Moving the clock forward and resetting it, as process tests with {@code increaseTime} do, must
 * not delay the time-based flush of the exporter to secondary storage by the size of the jump.
 *
 * <p>The bulk size is raised so that records are only flushed by the time-based flush; the shared
 * multi-db test setup would otherwise flush every record by size.
 */
@Testcontainers
@ZeebeIntegration
class ClockResetExporterFlushIT {

  private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

  @TestZeebe(autoStart = false)
  private TestCamundaApplication broker;

  private ElasticsearchContainer elasticsearch;
  private CamundaClient camundaClient;

  @BeforeEach
  void setUp() {
    elasticsearch =
        TestSearchContainers.createDefaultElasticsearchContainer()
            .withStartupTimeout(Duration.ofMinutes(5));
    elasticsearch.start();

    broker =
        new TestCamundaApplication()
            .withAuthenticationMethod(AuthenticationMethod.BASIC)
            .withUnauthenticatedAccess();
    new MultiDbConfigurator(broker)
        .configureElasticsearchSupport(
            "http://" + elasticsearch.getHttpHostAddress(), "clockresetflush", false);
    broker.withUnifiedConfig(
        cfg -> {
          final var bulk = cfg.getData().getSecondaryStorage().getDocumentBasedDatabase().getBulk();
          bulk.setSize(1_000);
          bulk.setDelay(Duration.ofSeconds(2));
        });
    broker.start().awaitCompleteTopology();
    camundaClient = broker.newClientBuilder().defaultRequestTimeout(Duration.ofSeconds(30)).build();
  }

  @AfterEach
  void tearDown() {
    CloseHelper.quietClose(camundaClient);
    broker.stop();
    elasticsearch.stop();
  }

  @Test
  void shouldExportWithinBulkDelayAfterClockWasMovedForwardAndReset() throws Exception {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(processId).startEvent().endEvent().done(),
        processId + ".bpmn");

    // the exporter flushes while the clock is ahead, so it remembers a flush time in the future
    postClock("add", "{\"offset\":\"PT5M\"}");
    final var instanceWhileAhead = startProcessInstance(camundaClient, processId);
    awaitSearchable(instanceWhileAhead.getProcessInstanceKey(), Duration.ofSeconds(60));

    // when
    postClock("reset", null);
    final var instanceAfterReset = startProcessInstance(camundaClient, processId);

    // then - the bulk delay is 2 seconds, the jump was 300 seconds
    awaitSearchable(instanceAfterReset.getProcessInstanceKey(), Duration.ofSeconds(30));
  }

  private void awaitSearchable(final long processInstanceKey, final Duration timeout) {
    await("process instance " + processInstanceKey + " is searchable")
        .atMost(timeout)
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () ->
                assertThat(
                        camundaClient
                            .newProcessInstanceSearchRequest()
                            .filter(f -> f.processInstanceKey(processInstanceKey))
                            .send()
                            .join()
                            .items())
                    .hasSize(1));
  }

  private void postClock(final String action, final String body)
      throws IOException, InterruptedException {
    final var base = camundaClient.getConfiguration().getRestAddress().toString();
    final var uri = URI.create(base + (base.endsWith("/") ? "" : "/") + "v2/clock/" + action);
    final var request =
        HttpRequest.newBuilder()
            .uri(uri)
            .header("Content-Type", "application/json")
            .POST(body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
            .build();
    final var response = HTTP_CLIENT.send(request, BodyHandlers.ofString());
    assertThat(response.statusCode())
        .describedAs("clock %s failed: %s", action, response.body())
        .isLessThan(300);
  }
}

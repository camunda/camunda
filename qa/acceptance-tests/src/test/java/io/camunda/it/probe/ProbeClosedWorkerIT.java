/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.client.api.worker.probe.ProbeWorker;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A worker that stops while its poll is held must not take a probe with it: the gateway cannot send
 * the probe to a closed connection, so it yields it, and the next poll collects it (D41, AT10).
 *
 * <p>Each test waits until the closing worker's poll is held before it closes the worker, so the
 * probe always reaches that poll first: a poll that never arrived could not collect it.
 */
@ZeebeIntegration
final class ProbeClosedWorkerIT {

  private static final Duration POLL_TIMEOUT = Duration.ofSeconds(30);
  private static final long PROBE_TIMEOUT = 5_000;

  @TestZeebe(purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withUnauthenticatedAccess();

  @AutoClose private final HttpClient httpClient = HttpClient.newHttpClient();
  @AutoClose private final CamundaClient liveClient = BROKER.newClientBuilder().build();

  private LogCapturer longPollingLogs;
  private String probeId;

  @BeforeEach
  void setUp() {
    // the gateway logs at trace when it holds a poll: the only sign that the poll has arrived
    longPollingLogs = LogCapturer.capturing("io.camunda.zeebe.gateway.longPolling", Level.TRACE);
    probeId = "closed-worker-" + UUID.randomUUID();
  }

  @AfterEach
  void tearDown() {
    longPollingLogs.close();
  }

  @Test
  void shouldAnswerNoWorkerWhenTheOnlyWorkerClosedWhileItsPollWasHeld() throws Exception {
    // given - the only worker of the probe ID stops while its poll is held
    final var closedClient = BROKER.newClientBuilder().build();
    openWorker(closedClient, "closed-worker");
    awaitPollHeld("closed-worker");
    closedClient.close();

    // when
    final var response = createProbe();

    // then - nobody can answer, so the probe ends as if no worker had collected it
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(new ObjectMapper().readTree(response.body()).get("title").asText())
        .isEqualTo("NO_WORKER");
  }

  @Test
  void shouldHandTheProbeToALiveWorkerWhenAClientClosedWhileItsPollWasHeld() throws Exception {
    // given - the first poll stops while held, a second worker keeps polling
    final var closedClient = BROKER.newClientBuilder().build();
    openWorker(closedClient, "closed-worker");
    awaitPollHeld("closed-worker");
    closedClient.close();
    openWorker(liveClient, "live-worker");
    awaitPollHeld("live-worker");

    // when
    final var response = createProbe();

    // then
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(new ObjectMapper().readTree(response.body()).get("worker").asText())
        .isEqualTo("live-worker");
  }

  @Test
  void shouldHandTheProbeToALiveWorkerWhenAWorkerClosedWhileItsPollWasHeld() throws Exception {
    // given - a worker stops while its client stays open, a second worker keeps polling
    try (final var closedWorker = openWorker(liveClient, "closed-worker")) {
      awaitPollHeld("closed-worker");
      closedWorker.close();
      openWorker(liveClient, "live-worker");
      awaitPollHeld("live-worker");

      // when
      final var response = createProbe();

      // then
      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(new ObjectMapper().readTree(response.body()).get("worker").asText())
          .isEqualTo("live-worker");
    }
  }

  private ProbeWorker openWorker(final CamundaClient client, final String workerName) {
    return client
        .newProbeWorker()
        .probeId(probeId, probe -> ProbeAnswer.ok(Map.of("answeredBy", workerName)))
        .name(workerName)
        .requestTimeout(POLL_TIMEOUT)
        .open();
  }

  private void awaitPollHeld(final String workerName) {
    await()
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                longPollingLogs.contains(
                    "Worker '%s' polled probes of [%s]".formatted(workerName, probeId)));
  }

  private java.net.http.HttpResponse<String> createProbe() throws Exception {
    final var request =
        HttpRequest.newBuilder(BROKER.restAddress().resolve("v2/probes"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, application/problem+json")
            .timeout(Duration.ofMillis(PROBE_TIMEOUT + 5_000))
            .POST(
                BodyPublishers.ofString(
                    """
                    {"probeId": "%s", "input": "={}", "requestTimeout": %d}"""
                        .formatted(probeId, PROBE_TIMEOUT)))
            .build();
    return httpClient.send(request, BodyHandlers.ofString());
  }
}

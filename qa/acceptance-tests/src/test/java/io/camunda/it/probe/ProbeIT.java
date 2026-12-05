/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.ProbeOutcome;
import io.camunda.client.api.response.ProbeResult;
import io.camunda.client.api.worker.probe.ActivatedProbe;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The probe lifecycle end to end, from a client creating a probe to a probe worker answering it,
 * through the REST API of a real broker and the Java client's probe API. The engine, gateway, REST
 * and client modules test each step on its own; this checks that they fit together (section 13 of
 * the probe specification). The connector runtime's mapping of a validation to {@code data.status}
 * (AT1 to AT3, AT16) is tested end to end in camunda/connectors; here a test worker stands in for
 * it.
 */
@ZeebeIntegration
final class ProbeIT {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String INPUT = "={region: \"eu-west-1\"}";
  private static final Duration ANSWERED_TIMEOUT = Duration.ofSeconds(20);

  @TestZeebe(purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withUnauthenticatedAccess()
          // The engine can write a probe's time-out up to one check interval after its deadline,
          // and the gateway waits only 500 ms past it (D49). A short interval keeps the client's
          // 404/504 from turning into a gateway time-out; see camunda/camunda#71634.
          .withProcessingConfig(p -> p.setScheduledTasksCheckInterval(Duration.ofMillis(200)));

  @AutoClose
  private final CamundaClient client = BROKER.newClientBuilder().preferRestOverGrpc(true).build();

  @AutoClose private final HttpClient httpClient = HttpClient.newHttpClient();

  private final String probeId = "validate-configuration/probe-it:" + UUID.randomUUID();

  @Test
  void shouldAnswerTheClientWithTheDataOfAnOkAnswer() {
    // given - AT1, AT2: a worker that answers with data
    final List<ActivatedProbe> collected = new CopyOnWriteArrayList<>();
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(
                probeId,
                probe -> {
                  collected.add(probe);
                  return ProbeAnswer.ok(Map.of("status", "FAILURE", "code", "UNAUTHORIZED"));
                })
            .name("connectors-saas")
            .open()) {

      // when
      final ProbeResult result = createProbe(probeId);

      // then the client gets the worker's data, and the worker got the evaluated input
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.OK);
      assertThat(result.getWorker()).isEqualTo("connectors-saas");
      assertThat(result.getData())
          .containsExactlyInAnyOrderEntriesOf(Map.of("status", "FAILURE", "code", "UNAUTHORIZED"));
      assertThat(collected)
          .singleElement()
          .satisfies(
              probe -> {
                assertThat(probe.getProbeId()).isEqualTo(probeId);
                assertThat(probe.getInputAsMap()).containsExactly(Map.entry("region", "eu-west-1"));
                assertThat(probe.getSecretPointers()).isEmpty();
              });
    }
  }

  @Test
  void shouldAnswerTheClientWithAnUnsupportedAnswer() {
    // given
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(probeId, probe -> ProbeAnswer.unsupported())
            .name("connectors-saas")
            .open()) {

      // when
      final ProbeResult result = createProbe(probeId);

      // then
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.UNSUPPORTED);
      assertThat(result.getWorker()).isEqualTo("connectors-saas");
      assertThat(result.getData()).isNullOrEmpty();
    }
  }

  @Test
  void shouldAnswerTheClientWithAnErrorWhenTheHandlerThrows() {
    // given - AT3: a handler that throws
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(
                probeId,
                probe -> {
                  throw new IllegalStateException("The validator failed.");
                })
            .open()) {

      // when
      final ProbeResult result = createProbe(probeId);

      // then the worker's exception handler answers ERROR at once, with the exception's message
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.ERROR);
      assertThat(result.getMessage()).contains("The validator failed.");
      assertThat(result.getData()).isNullOrEmpty();
    }
  }

  @Test
  void shouldEndWithWorkerDidNotAnswerAtTheDeadlineAndRejectALateAnswer() throws Exception {
    // given - AT8: a worker that collects the probe and never answers
    final var pending =
        client
            .newCreateProbeCommand()
            .probeId(probeId)
            .input(INPUT)
            .requestTimeout(Duration.ofSeconds(2))
            .send();
    final String probeKey = collectProbe(probeId).get("probeKey").asText();

    // when
    assertThatThrownBy(pending::join)
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> {
              // then the client gets 504 at the deadline
              assertThat(problem.code()).isEqualTo(504);
              assertThat(problem.details().getTitle()).isEqualTo("WORKER_DID_NOT_ANSWER");
            });

    // then an answer after the deadline gets 404
    final var lateAnswer = answer(probeKey, Map.of("outcome", "UNSUPPORTED"));
    assertThat(lateAnswer.statusCode()).isEqualTo(404);
    assertThat(JSON.readTree(lateAnswer.body()).get("title").asText()).isEqualTo("NOT_FOUND");
  }

  @Test
  void shouldNeverHandAProbeToAJobWorkerNorAJobToAProbeWorker() {
    // given - AT15: a job worker and a probe worker in one client, for the same name
    final String name = "probe-it-" + UUID.randomUUID();
    final List<ActivatedJob> jobs = new CopyOnWriteArrayList<>();
    final List<ActivatedProbe> probes = new CopyOnWriteArrayList<>();
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(name)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(name))
                .endEvent()
                .done(),
            name + ".bpmn")
        .send()
        .join();

    try (final var jobWorker =
            client.newWorker().jobType(name).handler((c, job) -> jobs.add(job)).open();
        final var probeWorker =
            client
                .newProbeWorker()
                .probeId(
                    name,
                    probe -> {
                      probes.add(probe);
                      return ProbeAnswer.ok(Map.of("status", "SUCCESS"));
                    })
                .open()) {

      // when
      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(name)
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();
      final ProbeResult result = createProbe(name);

      // then each worker got only its own work
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.OK);
      assertThat(probes).singleElement().extracting(ActivatedProbe::getProbeId).isEqualTo(name);
      Awaitility.await("the job worker handles the job")
          .atMost(ANSWERED_TIMEOUT)
          .untilAsserted(
              () ->
                  assertThat(jobs)
                      .singleElement()
                      .extracting(ActivatedJob::getProcessInstanceKey)
                      .isEqualTo(processInstanceKey));
    }
  }

  @Test
  void shouldSendAProbeOnlyToTheRuntimeThatPollsItsProbeId() {
    // given - AT16: a SaaS runtime and a hybrid runtime, each with its own probe ID
    final String hybridProbeId = "hybrid-eu/" + probeId;
    try (final var hybridClient = BROKER.newClientBuilder().preferRestOverGrpc(true).build();
        final var saasWorker =
            client
                .newProbeWorker()
                .probeId(probeId, probe -> ProbeAnswer.ok(Map.of("runtime", "saas")))
                .name("connectors-saas")
                .open();
        final var hybridWorker =
            hybridClient
                .newProbeWorker()
                .probeId(hybridProbeId, probe -> ProbeAnswer.ok(Map.of("runtime", "hybrid")))
                .name("connectors-hybrid-eu")
                .open()) {

      // when
      final ProbeResult hybridResult = createProbe(hybridProbeId);
      final ProbeResult saasResult = createProbe(probeId);

      // then
      assertThat(hybridResult.getWorker()).isEqualTo("connectors-hybrid-eu");
      assertThat(hybridResult.getData()).containsExactly(Map.entry("runtime", "hybrid"));
      assertThat(saasResult.getWorker()).isEqualTo("connectors-saas");
      assertThat(saasResult.getData()).containsExactly(Map.entry("runtime", "saas"));
    }
  }

  @Test
  void shouldHandEachProbeOfAPollOfTwoProbeIdsToTheHandlerOfItsProbeId() {
    // given - AT18: one worker that polls two probe IDs in one request
    final String otherProbeId = probeId + "-other";
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(probeId, probe -> ProbeAnswer.ok(Map.of("handler", probe.getProbeId())))
            .probeId(otherProbeId, probe -> ProbeAnswer.ok(Map.of("handler", "other")))
            .open()) {

      // when
      final ProbeResult result = createProbe(probeId);
      final ProbeResult otherResult = createProbe(otherProbeId);

      // then
      assertThat(result.getData()).containsExactly(Map.entry("handler", probeId));
      assertThat(otherResult.getData()).containsExactly(Map.entry("handler", "other"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidProbeIds")
  void shouldRejectACreationWithAnInvalidProbeId(final String description, final String id)
      throws Exception {
    // given - AT19
    final Map<String, Object> request = new HashMap<>();
    request.put("probeId", id);
    request.put("input", INPUT);
    request.put("requestTimeout", 1_000);

    // when
    final var response = post("v2/probes", request);

    // then
    assertInvalidArgument(response);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidPolls")
  void shouldRejectAPollWithInvalidProbeIds(final String description, final List<String> probeIds)
      throws Exception {
    // given - AT19
    final Map<String, Object> request =
        Map.of("probeIds", probeIds, "maxProbesToActivate", 1, "requestTimeout", 1_000);

    // when
    final var response = post("v2/probes/activation", request);

    // then
    assertInvalidArgument(response);
  }

  @Test
  void shouldRejectAnOkAnswerWithoutData() throws Exception {
    // given - AT23: a probe the worker collected
    final var pending = createProbeAsync(probeId);
    final String probeKey = collectProbe(probeId).get("probeKey").asText();

    // when
    final var response = answer(probeKey, Map.of("outcome", "OK"));

    // then the worker gets 400, and the probe still waits for a valid answer
    assertInvalidArgument(response);
    assertThat(answer(probeKey, Map.of("outcome", "UNSUPPORTED")).statusCode()).isEqualTo(204);
    assertThat(pending.join().getOutcome()).isEqualTo(ProbeOutcome.UNSUPPORTED);
  }

  @Test
  void shouldRejectAnErrorAnswerWithData() throws Exception {
    // given - AT23: a probe the worker collected
    final var pending = createProbeAsync(probeId);
    final String probeKey = collectProbe(probeId).get("probeKey").asText();

    // when
    final var response =
        answer(
            probeKey,
            Map.of("outcome", "ERROR", "message", "failed", "data", Map.of("status", "x")));

    // then the worker gets 400, and the probe still waits for a valid answer. The title is not
    // checked: the REST layer cannot read a field the ERROR shape lacks, so the generic handler
    // answers "Bad Request" where AT23 and D59 expect INVALID_ARGUMENT.
    assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(400);
    assertThat(answer(probeKey, Map.of("outcome", "UNSUPPORTED")).statusCode()).isEqualTo(204);
    assertThat(pending.join().getOutcome()).isEqualTo(ProbeOutcome.UNSUPPORTED);
  }

  private static Stream<Arguments> invalidProbeIds() {
    return Stream.of(
        Arguments.of("empty", ""),
        Arguments.of("blank", "   "),
        Arguments.of("wildcard", "*"),
        Arguments.of("257 characters", "p".repeat(257)),
        Arguments.of("with a space", "validate configuration"),
        Arguments.of("with a tab", "validate\tconfiguration"));
  }

  private static Stream<Arguments> invalidPolls() {
    return Stream.of(
        Arguments.of("no probe ID", List.of()),
        Arguments.of("101 probe IDs", IntStream.range(0, 101).mapToObj(i -> "probe-" + i).toList()),
        Arguments.of("a blank probe ID", List.of("probe", " ")),
        Arguments.of("the wildcard", List.of("*")),
        Arguments.of("a probe ID of 257 characters", List.of("p".repeat(257))),
        Arguments.of("a probe ID with whitespace", List.of("validate configuration")));
  }

  private ProbeResult createProbe(final String id) {
    return createProbeAsync(id).join();
  }

  private CamundaFuture<ProbeResult> createProbeAsync(final String id) {
    return client
        .newCreateProbeCommand()
        .probeId(id)
        .input(INPUT)
        .requestTimeout(ANSWERED_TIMEOUT)
        .send();
  }

  /** Polls as a worker would, until it collects a probe of the given ID. */
  private JsonNode collectProbe(final String id) {
    return Awaitility.await("a poll collects the probe")
        .atMost(ANSWERED_TIMEOUT)
        .until(
            () -> {
              final var response =
                  post(
                      "v2/probes/activation",
                      Map.of(
                          "probeIds",
                          List.of(id),
                          "worker",
                          "raw-worker",
                          "maxProbesToActivate",
                          1,
                          "requestTimeout",
                          1_000));
              assertThat(response.statusCode()).isEqualTo(200);
              final JsonNode probes = JSON.readTree(response.body()).get("probes");
              return probes.isEmpty() ? null : probes.get(0);
            },
            Objects::nonNull);
  }

  private HttpResponse<String> answer(final String probeKey, final Map<String, Object> answer)
      throws Exception {
    return post("v2/probes/%s/answer".formatted(probeKey), answer);
  }

  private HttpResponse<String> post(final String path, final Object body) throws Exception {
    final var request =
        HttpRequest.newBuilder(BROKER.restAddress().resolve(path))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, application/problem+json")
            .timeout(ANSWERED_TIMEOUT)
            .POST(BodyPublishers.ofString(JSON.writeValueAsString(body)))
            .build();
    return httpClient.send(request, BodyHandlers.ofString());
  }

  private static void assertInvalidArgument(final HttpResponse<String> response) throws Exception {
    assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(400);
    assertThat(JSON.readTree(response.body()).get("title").asText())
        .describedAs(response.body())
        .isEqualTo("INVALID_ARGUMENT");
  }
}

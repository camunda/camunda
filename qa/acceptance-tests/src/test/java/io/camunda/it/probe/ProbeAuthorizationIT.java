/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static io.camunda.client.api.search.enums.PermissionType.ANSWER;
import static io.camunda.client.api.search.enums.PermissionType.CREATE;
import static io.camunda.client.api.search.enums.PermissionType.READ;
import static io.camunda.client.api.search.enums.ResourceType.PROBE;
import static io.camunda.client.api.search.enums.ResourceType.SECRET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.ProbeOutcome;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.worker.probe.ActivatedProbe;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Probes against a broker with authorizations enabled (section 8 of the probe specification): a
 * client needs {@code PROBE:CREATE} on the probe ID and {@code SECRET:READ} on every secret its
 * input references, and a worker collects only the probes it holds {@code PROBE:ANSWER} on.
 */
@MultiDbTest
final class ProbeAuthorizationIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withAuthorizationsEnabled()
          .withRecordingExporter(true)
          .withFileBasedSecretStore(
              directory ->
                  Files.writeString(
                      directory.resolve("token"), "probe-token-value", StandardCharsets.UTF_8))
          // The engine can write a probe's time-out up to one check interval after its deadline,
          // and the gateway waits only 500 ms past it (D49). A short interval keeps the client's
          // 404 from turning into a gateway time-out; see camunda/camunda#71634.
          .withProcessingConfig(p -> p.setScheduledTasksCheckInterval(Duration.ofMillis(200)));

  private static final String CREATOR = "probeCreator";
  private static final String SECRET_READER = "probeSecretReader";
  private static final String NO_PERMISSION_USER = "probeNoPermissionUser";
  private static final String ANSWERER = "probeAnswerer";
  private static final Duration NO_WORKER_TIMEOUT = Duration.ofSeconds(2);

  @UserDefinition
  private static final TestUser CREATOR_USER =
      new TestUser(CREATOR, "password", List.of(new Permissions(PROBE, CREATE, List.of("*"))));

  @UserDefinition
  private static final TestUser SECRET_READER_USER =
      new TestUser(
          SECRET_READER, "password", List.of(new Permissions(PROBE, CREATE, List.of("*"))));

  @UserDefinition
  private static final TestUser NO_PERMISSION_USER_DEF =
      new TestUser(NO_PERMISSION_USER, "password", List.of());

  @UserDefinition
  private static final TestUser ANSWERER_USER =
      new TestUser(ANSWERER, "password", List.of(new Permissions(PROBE, ANSWER, List.of("*"))));

  private final String probeId = "validate-configuration/probe-authz:" + UUID.randomUUID();

  @Test
  void shouldRejectAProbeThatReferencesASecretTheClientMayNotRead(
      @Authenticated(CREATOR) final CamundaClient creator) {
    // given - AT6: the creator holds PROBE:CREATE but no SECRET:READ
    final String input = "={token: camunda.secrets.token}";

    // when / then
    assertForbidden(() -> createProbe(creator, input));
    assertNoProbeCreated();
  }

  @Test
  void shouldCreateAProbeWithSecretReadGrantedThroughTheApiOnTheSecret(
      @Authenticated final CamundaClient admin,
      @Authenticated(SECRET_READER) final CamundaClient creator,
      @Authenticated(ANSWERER) final CamundaClient workerClient) {
    // given - the grant goes through the API's resource ID validation, unlike a user definition's
    admin
        .newCreateAuthorizationCommand()
        .ownerId(SECRET_READER)
        .ownerType(OwnerType.USER)
        .resourceId("camunda.secrets.token")
        .resourceType(SECRET)
        .permissionTypes(READ)
        .send()
        .join();

    try (final var ignored =
        workerClient.newProbeWorker().probeId(probeId, probe -> ProbeAnswer.unsupported()).open()) {

      // when
      final var result =
          creator
              .newCreateProbeCommand()
              .probeId(probeId)
              .input("={token: camunda.secrets.token}")
              .requestTimeout(Duration.ofSeconds(20))
              .send()
              .join();

      // then
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.UNSUPPORTED);
    }
  }

  @Test
  void shouldRejectAProbeWithoutProbeCreateBeforeEvaluatingItsInput(
      @Authenticated(NO_PERMISSION_USER) final CamundaClient client,
      @Authenticated(CREATOR) final CamundaClient creator) {
    // given - AT24: an input that is not a valid expression
    final String input = "={region: ";
    assertThatThrownBy(() -> createProbe(creator, input))
        .describedAs("a client that may create the probe gets the input rejected")
        .isInstanceOfSatisfying(
            ProblemException.class, problem -> assertThat(problem.code()).isEqualTo(400));

    // when / then a client without PROBE:CREATE learns nothing about the input
    assertForbidden(() -> createProbe(client, input));
  }

  @Test
  void shouldNotHandAProbeToAWorkerWithoutProbeAnswer(
      @Authenticated(NO_PERMISSION_USER) final CamundaClient workerClient,
      @Authenticated(CREATOR) final CamundaClient creator) {
    // given - AT9: the only worker for the probe ID holds no PROBE:ANSWER
    final List<ActivatedProbe> collected = new CopyOnWriteArrayList<>();
    try (final var ignored =
        workerClient
            .newProbeWorker()
            .probeId(
                probeId,
                probe -> {
                  collected.add(probe);
                  return ProbeAnswer.unsupported();
                })
            .open()) {

      // when / then
      assertThatThrownBy(() -> createProbe(creator, "={region: \"eu-west-1\"}"))
          .isInstanceOfSatisfying(
              ProblemException.class,
              problem -> {
                assertThat(problem.code()).isEqualTo(404);
                assertThat(problem.details().getTitle()).isEqualTo("NO_WORKER");
              });
      assertThat(collected).describedAs("the worker collects nothing").isEmpty();
    }
  }

  @Test
  void shouldHandAProbeToAWorkerWithProbeAnswer(
      @Authenticated(ANSWERER) final CamundaClient workerClient,
      @Authenticated(CREATOR) final CamundaClient creator) {
    // given - the counterpart of AT9: a worker that holds PROBE:ANSWER
    try (final var ignored =
        workerClient.newProbeWorker().probeId(probeId, probe -> ProbeAnswer.unsupported()).open()) {

      // when
      final var result =
          creator
              .newCreateProbeCommand()
              .probeId(probeId)
              .input("={region: \"eu-west-1\"}")
              .requestTimeout(Duration.ofSeconds(20))
              .send()
              .join();

      // then
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.UNSUPPORTED);
    }
  }

  private void createProbe(final CamundaClient client, final String input) {
    client
        .newCreateProbeCommand()
        .probeId(probeId)
        .input(input)
        .requestTimeout(NO_WORKER_TIMEOUT)
        .send()
        .join();
  }

  private static void assertForbidden(final Runnable createProbe) {
    assertThatThrownBy(createProbe::run)
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> {
              assertThat(problem.code()).isEqualTo(403);
              assertThat(problem.details().getTitle()).isEqualTo("FORBIDDEN");
            });
  }

  /** The engine rejected the probe's CREATE: no probe exists to be collected or audited. */
  private void assertNoProbeCreated() {
    assertThat(
            RecordingExporter.probeRecords()
                .filter(r -> probeId.equals(r.getValue().getProbeId()))
                .limit(r -> r.getRecordType() == RecordType.COMMAND_REJECTION))
        .extracting(Record::getRecordType, Record::getIntent)
        .containsExactly(
            tuple(RecordType.COMMAND, ProbeIntent.CREATE),
            tuple(RecordType.COMMAND_REJECTION, ProbeIntent.CREATE));
  }
}

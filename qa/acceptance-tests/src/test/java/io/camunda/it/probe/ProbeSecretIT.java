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
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.ProbeOutcome;
import io.camunda.client.api.response.ProbeResult;
import io.camunda.client.api.worker.probe.ActivatedProbe;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.protocol.record.value.ProbeRecordValue;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;

/**
 * Probes with {@code camunda.secrets.*} references, against a broker with a real file-based secret
 * store (section 9 of the probe specification). The engine injects the secret value into what it
 * hands the worker only; the value must stay out of the record log, which is what every exporter
 * reads, and out of the client's answer (AT11).
 */
@ZeebeIntegration
final class ProbeSecretIT {

  private static final String TOKEN_VALUE = "probe-secret-token-value";
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

  @TestZeebe(purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withUnauthenticatedAccess()
          .withRecordingExporter(true)
          .withFileBasedSecretStore(
              directory ->
                  Files.writeString(
                      directory.resolve("token"), TOKEN_VALUE, StandardCharsets.UTF_8));

  @AutoClose
  private final CamundaClient client = BROKER.newClientBuilder().preferRestOverGrpc(true).build();

  private final String probeId = "validate-configuration/probe-secret:" + UUID.randomUUID();

  @Test
  void shouldRejectASecretReferenceInAList() {
    // given - AT5: a reference the engine cannot point at with a JSON pointer
    final String input = "={keys: [camunda.secrets.token]}";

    // when / then
    assertThatThrownBy(() -> createProbe(input))
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> {
              assertThat(problem.code()).isEqualTo(400);
              assertThat(problem.details().getTitle()).isEqualTo("INVALID_ARGUMENT");
            });

    // then no probe is created: the engine rejected the command
    assertThat(
            RecordingExporter.probeRecords()
                .filter(r -> probeId.equals(r.getValue().getProbeId()))
                .limit(r -> r.getRecordType() == RecordType.COMMAND_REJECTION))
        .extracting(Record::getRecordType, Record::getIntent)
        .containsExactly(
            tuple(RecordType.COMMAND, ProbeIntent.CREATE),
            tuple(RecordType.COMMAND_REJECTION, ProbeIntent.CREATE));
  }

  @Test
  void shouldAnswerSecretResolutionErrorNamingTheMissingSecret() {
    // given - AT7: a worker polls, and the probe references a secret the store does not hold
    final List<ActivatedProbe> collected = new CopyOnWriteArrayList<>();
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(
                probeId,
                probe -> {
                  collected.add(probe);
                  return ProbeAnswer.unsupported();
                })
            .open()) {

      // when / then
      assertThatThrownBy(() -> createProbe("={token: camunda.secrets.doesnotexist}"))
          .isInstanceOfSatisfying(
              ProblemException.class,
              problem -> {
                assertThat(problem.code()).isEqualTo(400);
                assertThat(problem.details().getTitle()).isEqualTo("SECRET_RESOLUTION_ERROR");
                assertThat(problem.details().getDetail()).contains("doesnotexist");
              });
      assertThat(collected).describedAs("the worker never gets the probe").isEmpty();
    }
  }

  @Test
  void shouldKeepTheSecretValueOutOfTheRecordsAndTheAnswer() {
    // given - AT11: a worker that gets the secret value injected and answers without it
    final List<ActivatedProbe> collected = new CopyOnWriteArrayList<>();
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(
                probeId,
                probe -> {
                  collected.add(probe);
                  return ProbeAnswer.ok(Map.of("status", "SUCCESS"));
                })
            .open()) {

      // when
      final ProbeResult result =
          createProbe("={region: \"eu-west-1\", token: camunda.secrets.token}");

      // then the worker got the value, at the pointer the engine names
      assertThat(collected)
          .singleElement()
          .satisfies(
              probe -> {
                assertThat(probe.getInputAsMap())
                    .containsExactlyInAnyOrderEntriesOf(
                        Map.of("region", "eu-west-1", "token", TOKEN_VALUE));
                assertThat(probe.getSecretPointers()).containsExactly("/token");
              });

      // then the client's answer does not hold it
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.OK);
      assertThat(result.getData()).containsExactly(Map.entry("status", "SUCCESS"));

      // then no record of the probe's lifecycle holds it, from its creation to the answer
      final var records =
          RecordingExporter.records()
              .limit(
                  r ->
                      r.getValueType() == ValueType.PROBE
                          && r.getIntent() == ProbeIntent.RESPOND
                          && probeId.equals(((ProbeRecordValue) r.getValue()).getProbeId()))
              .map(Record::toJson)
              .toList();
      assertThat(records)
          .anySatisfy(json -> assertThat(json).contains(probeId, "camunda.secrets.token"))
          .noneSatisfy(json -> assertThat(json).contains(TOKEN_VALUE));
    }
  }

  private ProbeResult createProbe(final String input) {
    return client
        .newCreateProbeCommand()
        .probeId(probeId)
        .input(input)
        .requestTimeout(REQUEST_TIMEOUT)
        .send()
        .join();
  }
}

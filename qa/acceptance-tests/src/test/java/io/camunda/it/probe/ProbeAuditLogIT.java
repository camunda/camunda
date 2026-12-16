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
import static io.camunda.client.api.search.enums.ResourceType.PROBE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProbeOutcome;
import io.camunda.client.api.search.enums.AuditLogActorTypeEnum;
import io.camunda.client.api.search.enums.AuditLogCategoryEnum;
import io.camunda.client.api.search.enums.AuditLogEntityTypeEnum;
import io.camunda.client.api.search.enums.AuditLogOperationTypeEnum;
import io.camunda.client.api.search.enums.AuditLogResultEnum;
import io.camunda.client.api.search.response.AuditLogResult;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * What a probe leaves behind in secondary storage (sections 7 and 8 of the probe specification):
 * audit entries for the actors that create and end it (D70, D76), and nothing that Operate,
 * Tasklist or the search API would show as a process instance, job, user task or incident (AT13).
 * With basic authentication, the creator and the worker are both users, so the default audit
 * configuration logs both entries.
 */
@MultiDbTest
final class ProbeAuditLogIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withAuthorizationsEnabled()
          .withRecordingExporter(true);

  private static final String ADMIN = "demo";
  private static final String CREATOR = "probeAuditCreator";
  private static final String ANSWERER = "probeAuditAnswerer";

  @UserDefinition
  private static final TestUser CREATOR_USER =
      new TestUser(CREATOR, "password", List.of(new Permissions(PROBE, CREATE, List.of("*"))));

  @UserDefinition
  private static final TestUser ANSWERER_USER =
      new TestUser(ANSWERER, "password", List.of(new Permissions(PROBE, ANSWER, List.of("*"))));

  private final String probeId = "validate-configuration/probe-audit:" + UUID.randomUUID();

  @Test
  void shouldAuditTheCreationAndTheAnswerOfAProbeWithTheActorOfEach(
      @Authenticated(CREATOR) final CamundaClient creator,
      @Authenticated(ANSWERER) final CamundaClient workerClient,
      @Authenticated(ADMIN) final CamundaClient admin) {
    // given - AT12
    answerProbe(creator, workerClient);

    // when
    final List<AuditLogResult> entries = awaitAuditEntries(admin, 2);

    // then one entry at the creation, by the creator, and one at the end, by the worker
    assertThat(entries)
        .extracting(
            AuditLogResult::getOperationType, AuditLogResult::getActorId, AuditLogResult::getResult)
        .containsExactlyInAnyOrder(
            tuple(AuditLogOperationTypeEnum.CREATE, CREATOR, AuditLogResultEnum.SUCCESS),
            tuple(AuditLogOperationTypeEnum.COMPLETE, ANSWERER, AuditLogResultEnum.SUCCESS));
    assertThat(entries)
        .allSatisfy(
            entry -> {
              assertThat(entry.getActorType()).isEqualTo(AuditLogActorTypeEnum.USER);
              assertThat(entry.getCategory()).isEqualTo(AuditLogCategoryEnum.ADMIN);
              assertThat(entry.getEntityDescription()).isEqualTo(probeId);
            })
        .extracting(AuditLogResult::getEntityKey)
        .containsOnly(entries.getFirst().getEntityKey());

    // then the ANSWERED record, which every exporter reads, does not carry the answer's data
    final var answered =
        RecordingExporter.probeRecords(ProbeIntent.ANSWERED)
            .filter(r -> probeId.equals(r.getValue().getProbeId()))
            .getFirst()
            .getValue();
    assertThat(answered.getOutcome())
        .isEqualTo(io.camunda.zeebe.protocol.record.value.ProbeOutcome.OK);
    assertThat(answered.getData()).isEmpty();
  }

  @Test
  void shouldShowNoProbeAsAProcessInstanceJobUserTaskOrIncident(
      @Authenticated(CREATOR) final CamundaClient creator,
      @Authenticated(ANSWERER) final CamundaClient workerClient,
      @Authenticated(ADMIN) final CamundaClient admin) {
    // given - AT13: an answered probe, exported up to its end entry
    answerProbe(creator, workerClient);
    awaitAuditEntries(admin, 2);

    // when / then
    assertThat(admin.newProcessInstanceSearchRequest().send().join().items()).isEmpty();
    assertThat(admin.newJobSearchRequest().send().join().items()).isEmpty();
    assertThat(admin.newUserTaskSearchRequest().send().join().items()).isEmpty();
    assertThat(admin.newIncidentSearchRequest().send().join().items()).isEmpty();
  }

  private void answerProbe(final CamundaClient creator, final CamundaClient workerClient) {
    try (final var ignored =
        workerClient
            .newProbeWorker()
            .probeId(probeId, probe -> ProbeAnswer.ok(Map.of("status", "SUCCESS")))
            .open()) {
      final var result =
          creator
              .newCreateProbeCommand()
              .probeId(probeId)
              .input("={region: \"eu-west-1\"}")
              .requestTimeout(Duration.ofSeconds(20))
              .send()
              .join();
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.OK);
    }
  }

  private List<AuditLogResult> awaitAuditEntries(final CamundaClient admin, final int count) {
    return Awaitility.await("the probe's audit entries are searchable")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .until(
            () ->
                admin
                    .newAuditLogSearchRequest()
                    .filter(
                        f -> f.entityType(AuditLogEntityTypeEnum.PROBE).entityDescription(probeId))
                    .send()
                    .join()
                    .items(),
            items -> items.size() == count);
  }
}

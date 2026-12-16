/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static io.camunda.client.api.search.enums.PermissionType.CREATE;
import static io.camunda.client.api.search.enums.ResourceType.PROBE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.AuditLogEntityTypeEnum;
import io.camunda.client.api.search.enums.AuditLogOperationTypeEnum;
import io.camunda.client.api.search.enums.AuditLogResultEnum;
import io.camunda.client.api.search.response.AuditLogResult;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.protocol.record.value.ProbeEndReason;
import io.camunda.zeebe.qa.util.actuator.ActorClockActuator;
import io.camunda.zeebe.qa.util.actuator.ActorClockActuator.AddTimeRequest;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * A probe whose CREATE the engine processes after its deadline, for example after a leader change,
 * ends at once (AT22). The gateway sets the deadline from its own clock, so moving the engine's
 * clock ahead of it puts every new probe past its deadline when the engine processes it. The broker
 * is this test's own, since no other probe could be answered on it.
 */
@MultiDbTest
final class ProbeLateCreationIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withAuthorizationsEnabled()
          .withRecordingExporter(true)
          .withProperty("zeebe.clock.controlled", "true");

  private static final String ADMIN = "demo";
  private static final String CREATOR = "probeLateCreator";

  @UserDefinition
  private static final TestUser CREATOR_USER =
      new TestUser(CREATOR, "password", List.of(new Permissions(PROBE, CREATE, List.of("*"))));

  private final String probeId = "validate-configuration/probe-late:" + UUID.randomUUID();

  @Test
  void shouldEndAProbeAtOnceWhenTheEngineProcessesItAfterItsDeadline(
      @Authenticated(CREATOR) final CamundaClient creator,
      @Authenticated(ADMIN) final CamundaClient admin) {
    // given - the engine's clock is ahead of the gateway's by more than the request timeout
    final Duration requestTimeout = Duration.ofSeconds(10);
    ActorClockActuator.of(BROKER)
        .addTime(new AddTimeRequest(requestTimeout.plusMinutes(1).toMillis()));

    // when
    assertThatThrownBy(
            () ->
                creator
                    .newCreateProbeCommand()
                    .probeId(probeId)
                    .input("={region: \"eu-west-1\"}")
                    .requestTimeout(requestTimeout)
                    .send()
                    .join())
        .isInstanceOfSatisfying(
            ProblemException.class,
            problem -> {
              // then the client gets NO_WORKER
              assertThat(problem.code()).isEqualTo(404);
              assertThat(problem.details().getTitle()).isEqualTo("NO_WORKER");
            });

    // then the probe was created and timed out, with nothing in between
    assertThat(
            RecordingExporter.probeRecords()
                .onlyEvents()
                .filter(r -> probeId.equals(r.getValue().getProbeId()))
                .limit(r -> r.getIntent() == ProbeIntent.TIMED_OUT))
        .extracting(Record::getIntent, r -> r.getValue().getEndReason())
        .containsExactly(
            tuple(ProbeIntent.CREATED, ProbeEndReason.UNSPECIFIED),
            tuple(ProbeIntent.TIMED_OUT, ProbeEndReason.NO_WORKER));

    // then both entries are audited, the end one too: the creator's command ended the probe (D76)
    final List<AuditLogResult> entries =
        Awaitility.await("the probe's audit entries are searchable")
            .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
            .ignoreExceptions()
            .until(
                () ->
                    admin
                        .newAuditLogSearchRequest()
                        .filter(
                            f ->
                                f.entityType(AuditLogEntityTypeEnum.PROBE)
                                    .entityDescription(probeId))
                        .send()
                        .join()
                        .items(),
                items -> items.size() == 2);
    assertThat(entries)
        .extracting(
            AuditLogResult::getOperationType, AuditLogResult::getActorId, AuditLogResult::getResult)
        .containsExactlyInAnyOrder(
            tuple(AuditLogOperationTypeEnum.CREATE, CREATOR, AuditLogResultEnum.SUCCESS),
            tuple(AuditLogOperationTypeEnum.CANCEL, CREATOR, AuditLogResultEnum.FAIL));
  }
}

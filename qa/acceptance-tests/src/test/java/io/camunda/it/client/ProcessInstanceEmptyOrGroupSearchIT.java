/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.client.api.search.enums.ProcessInstanceState.ACTIVE;
import static io.camunda.client.api.search.enums.ProcessInstanceState.COMPLETED;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.it.util.TestHelper.waitForProcessInstances;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.test.util.Strings;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies that an {@code $or} group without any filter criterion is ignored identically on every
 * secondary storage backend. RDBMS used to render invalid SQL for such a group (HTTP 500), while
 * Elasticsearch and OpenSearch already ignored it, except next to an unresolvable incident error
 * hash code, where they matched every instance.
 *
 * <p>Intentionally a plain {@code @MultiDbTest} (not {@code @CompatibilityTest}): older versions
 * still fail on RDBMS for an empty {@code $or} group.
 */
@MultiDbTest
public class ProcessInstanceEmptyOrGroupSearchIT {

  private static final String ACTIVE_PROCESS_ID = Strings.newRandomValidBpmnId();
  private static final String COMPLETED_PROCESS_ID = Strings.newRandomValidBpmnId();

  private static CamundaClient camundaClient;
  private static List<Long> activeInstanceKeys;
  private static long completedInstanceKey;

  @BeforeAll
  static void beforeAll() {
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(ACTIVE_PROCESS_ID)
            .startEvent()
            .userTask()
            .zeebeUserTask()
            .endEvent()
            .done(),
        ACTIVE_PROCESS_ID + ".bpmn");
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(COMPLETED_PROCESS_ID).startEvent().endEvent().done(),
        COMPLETED_PROCESS_ID + ".bpmn");

    activeInstanceKeys =
        List.of(
            startProcessInstance(camundaClient, ACTIVE_PROCESS_ID).getProcessInstanceKey(),
            startProcessInstance(camundaClient, ACTIVE_PROCESS_ID).getProcessInstanceKey());
    completedInstanceKey =
        startProcessInstance(camundaClient, COMPLETED_PROCESS_ID).getProcessInstanceKey();

    waitForProcessInstances(camundaClient, f -> f.processDefinitionId(ACTIVE_PROCESS_ID), 2);
    waitForProcessInstances(
        camundaClient, f -> f.processDefinitionId(COMPLETED_PROCESS_ID).state(COMPLETED), 1);
  }

  @Test
  void shouldIgnoreEmptyOrGroup() {
    // when
    final var result =
        camundaClient
            .newProcessInstanceSearchRequest()
            .filter(
                f ->
                    f.processDefinitionId(p -> p.in(ACTIVE_PROCESS_ID, COMPLETED_PROCESS_ID))
                        .orFilters(List.of(group -> {})))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(ProcessInstance::getProcessInstanceKey)
        .containsExactlyInAnyOrder(
            activeInstanceKeys.get(0), activeInstanceKeys.get(1), completedInstanceKey);
  }

  @Test
  void shouldIgnoreEmptyOrGroupNextToGroupWithCriterion() {
    // when
    final var result =
        camundaClient
            .newProcessInstanceSearchRequest()
            .filter(
                f ->
                    f.processDefinitionId(p -> p.in(ACTIVE_PROCESS_ID, COMPLETED_PROCESS_ID))
                        .orFilters(List.of(group -> {}, group -> group.state(ACTIVE))))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(ProcessInstance::getProcessInstanceKey)
        .containsExactlyInAnyOrderElementsOf(activeInstanceKeys);
  }

  @Test
  void shouldMatchNothingWhenEmptyOrGroupIsNextToUnresolvableIncidentErrorHashCode() {
    // given
    final int unknownIncidentErrorHashCode = 123_456_789;

    // when
    final var result =
        camundaClient
            .newProcessInstanceSearchRequest()
            .filter(
                f ->
                    f.processDefinitionId(p -> p.in(ACTIVE_PROCESS_ID, COMPLETED_PROCESS_ID))
                        .orFilters(
                            List.of(
                                group -> {},
                                group ->
                                    group.incidentErrorHashCode(unknownIncidentErrorHashCode))))
            .send()
            .join();

    // then
    assertThat(result.items()).isEmpty();
  }
}

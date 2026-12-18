/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.cases;

import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.CaseStage;
import io.camunda.zeebe.model.bpmn.builder.SubProcessBuilder;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.awaitility.Awaitility;

final class CaseTestHelper {

  private CaseTestHelper() {}

  static Consumer<SubProcessBuilder> stageWithJob(
      final String name, final String taskId, final String jobType) {
    return stage ->
        stage
            .name(name)
            .zeebeStage()
            .embeddedSubProcess()
            .startEvent()
            .serviceTask(taskId, t -> t.zeebeJobType(jobType))
            .endEvent();
  }

  static long startCase(final CamundaClient client, final String processId, final String title) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(Map.of("caseTitle", title))
        .execute()
        .getProcessInstanceKey();
  }

  static long startCase(
      final CamundaClient client,
      final String processId,
      final String title,
      final String businessId) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .businessId(businessId)
        .variables(Map.of("caseTitle", title))
        .execute()
        .getProcessInstanceKey();
  }

  static Case awaitCase(
      final CamundaClient client, final long processInstanceKey, final Consumer<Case> assertion) {
    final AtomicReference<Case> found = new AtomicReference<>();
    Awaitility.await("case of process instance " + processInstanceKey + " matches expectation")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  client
                      .newCaseSearchRequest()
                      .filter(f -> f.processInstanceKey(processInstanceKey))
                      .send()
                      .join()
                      .items();
              assertThat(items).singleElement().satisfies(assertion);
              found.set(items.getFirst());
            });
    return found.get();
  }

  static void assertGetMatchesSearch(final CamundaClient client, final Case searched) {
    assertThat(client.newCaseGetRequest(searched.getCaseKey()).execute())
        .usingRecursiveComparison()
        .ignoringCollectionOrder()
        .isEqualTo(searched);
  }

  static CaseStage stage(final Case aCase, final String elementId) {
    return aCase.getStages().stream()
        .filter(stage -> elementId.equals(stage.getElementId()))
        .findFirst()
        .orElseThrow(
            () -> new AssertionError("no stage " + elementId + " in " + aCase.getStages()));
  }

  static void completeJob(final CamundaClient client, final String jobType) {
    completeJob(client, jobType, Map.of());
  }

  static void completeJob(
      final CamundaClient client, final String jobType, final Map<String, Object> variables) {
    final Set<Long> completed = new HashSet<>();
    Awaitility.await("one job of type " + jobType + " is activated and completed")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              client
                  .newActivateJobsCommand()
                  .jobType(jobType)
                  .maxJobsToActivate(1)
                  .workerName("test")
                  .timeout(Duration.ofSeconds(10))
                  .send()
                  .join()
                  .getJobs()
                  .forEach(
                      job -> {
                        client.newCompleteCommand(job.getKey()).variables(variables).send().join();
                        completed.add(job.getKey());
                      });
              assertThat(completed).hasSize(1);
            });
  }
}

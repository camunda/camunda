/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.JobKind;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Job;
import io.camunda.client.api.worker.CallActivityStubs;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * A stubbed call activity is active without a child process instance and waits on a job instead.
 * Verifies that the exporters and the search API represent that state, so Operate can show it.
 */
@MultiDbTest
public class CallActivityStubSearchIT {

  private static CamundaClient client;

  @Test
  void shouldExposeStubbedCallActivityThroughSearch() {
    // given - the called process is never deployed, so only the stub can complete the activity
    final String suffix = UUID.randomUUID().toString();
    final String parentProcessId = "parent-stub-" + suffix;
    final String childProcessId = "child-stub-" + suffix;
    deployProcessAndWaitForIt(
        client,
        Bpmn.createExecutableProcess(parentProcessId)
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(childProcessId))
            .endEvent()
            .done(),
        parentProcessId + ".bpmn");

    // when
    final long processInstanceKey =
        client
            .newCreateInstanceCommand()
            .useRest()
            .bpmnProcessId(parentProcessId)
            .latestVersion()
            .stubCallActivities(childProcessId)
            .send()
            .join()
            .getProcessInstanceKey();

    // then - the call activity is active and waits on a stub job, without a called instance
    final ElementInstance callActivity =
        awaitCallActivity(processInstanceKey, ElementInstanceState.ACTIVE);
    final Job job = awaitStubJob(callActivity.getElementInstanceKey());
    assertThat(job.getType()).isEqualTo(CallActivityStubs.jobType(childProcessId));
    assertThat(
            client
                .newProcessInstanceSearchRequest()
                .filter(f -> f.parentElementInstanceKey(callActivity.getElementInstanceKey()))
                .send()
                .join()
                .items())
        .describedAs("no called process instance exists for a stubbed call activity")
        .isEmpty();

    // when - the stub job is completed
    client.newCompleteCommand(job.getJobKey()).send().join();

    // then - the call activity and the process instance complete
    awaitCallActivity(processInstanceKey, ElementInstanceState.COMPLETED);
    Awaitility.await("process instance is completed in the search index")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        client
                            .newProcessInstanceGetRequest(processInstanceKey)
                            .send()
                            .join()
                            .getState())
                    .isEqualTo(ProcessInstanceState.COMPLETED));
  }

  private static ElementInstance awaitCallActivity(
      final long processInstanceKey, final ElementInstanceState state) {
    final AtomicReference<ElementInstance> callActivity = new AtomicReference<>();
    Awaitility.await("call activity is " + state + " in the search index")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  client
                      .newElementInstanceSearchRequest()
                      .filter(
                          f ->
                              f.processInstanceKey(processInstanceKey)
                                  .elementId("call")
                                  .state(state))
                      .send()
                      .join()
                      .items();
              assertThat(items).hasSize(1);
              callActivity.set(items.getFirst());
            });
    return callActivity.get();
  }

  private static Job awaitStubJob(final long elementInstanceKey) {
    final AtomicReference<Job> job = new AtomicReference<>();
    Awaitility.await("stub job is in the search index")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  client
                      .newJobSearchRequest()
                      .filter(
                          f ->
                              f.elementInstanceKey(elementInstanceKey)
                                  .kind(JobKind.CALL_ACTIVITY_STUB))
                      .send()
                      .join()
                      .items();
              assertThat(items).hasSize(1);
              job.set(items.getFirst());
            });
    return job.get();
  }
}

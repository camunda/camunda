/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.process.test.api;

import static io.camunda.process.test.api.CamundaAssert.assertThatProcessInstance;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.api.assertions.ProcessInstanceSelectors;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Verifies the data deletion mode {@link DataDeletionMode#CANCEL_PROCESS_INSTANCES}. */
class CamundaProcessTestCancelProcessInstancesIT {

  private static CamundaProcessTestLifecycle lifecycle;

  private final String parentProcessId = "parent-" + UUID.randomUUID();
  private final String childProcessId = "child-" + UUID.randomUUID();

  @BeforeAll
  static void startLifecycle() {
    lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(CamundaProcessTestRuntime.newBuilder().build())
            .dataDeletionMode(DataDeletionMode.CANCEL_PROCESS_INSTANCES)
            .build();
    lifecycle.start();
  }

  @AfterAll
  static void closeLifecycle() throws Exception {
    if (lifecycle != null) {
      lifecycle.close();
    }
  }

  @Test
  void shouldCancelActiveProcessInstancesOfTheTestCase() {
    // given: an instance that started before the test case
    final CamundaClient client = lifecycle.getContext().createClient();
    deployProcesses(client);

    final long instanceBeforeTestCase = startProcessInstance(client);
    awaitActiveProcessInstances(client, parentProcessId, 1);

    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // and: instances with a child instance that started during the test case
    final long firstInstance = startProcessInstance(client);
    final long secondInstance = startProcessInstance(client);
    assertThatProcessInstance(ProcessInstanceSelectors.byKey(firstInstance)).isActive();
    assertThatProcessInstance(ProcessInstanceSelectors.byKey(secondInstance)).isActive();
    awaitActiveProcessInstances(client, childProcessId, 3);

    // when
    testCase.end(CoverageTestIdentifier.of("suite", "Suite", "cancel-instances", null), false);

    // then: the instances of the test case and their children are cancelled
    // (the test case closed the client, so use a new one)
    final CamundaClient newClient = lifecycle.getContext().createClient();
    awaitActiveProcessInstances(newClient, parentProcessId, 1);
    awaitActiveProcessInstances(newClient, childProcessId, 1);

    // and: the instance that started before the test case is still active
    assertThat(
            newClient
                .newProcessInstanceSearchRequest()
                .filter(
                    filter ->
                        filter
                            .processInstanceKey(instanceBeforeTestCase)
                            .state(ProcessInstanceState.ACTIVE))
                .send()
                .join()
                .items())
        .hasSize(1);
  }

  private void deployProcesses(final CamundaClient client) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .userTask("task")
                .zeebeUserTask()
                .endEvent()
                .done(),
            childProcessId + ".bpmn")
        .addProcessModel(
            Bpmn.createExecutableProcess(parentProcessId)
                .startEvent()
                .callActivity("call", call -> call.zeebeProcessId(childProcessId))
                .endEvent()
                .done(),
            parentProcessId + ".bpmn")
        .send()
        .join();
  }

  private long startProcessInstance(final CamundaClient client) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(parentProcessId)
        .latestVersion()
        .send()
        .join()
        .getProcessInstanceKey();
  }

  private static void awaitActiveProcessInstances(
      final CamundaClient client, final String processId, final long expectedCount) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(
                        client
                            .newProcessInstanceSearchRequest()
                            .filter(
                                filter ->
                                    filter
                                        .processDefinitionId(processId)
                                        .state(ProcessInstanceState.ACTIVE))
                            .send()
                            .join()
                            .page()
                            .totalItems())
                    .isEqualTo(expectedCount));
  }
}

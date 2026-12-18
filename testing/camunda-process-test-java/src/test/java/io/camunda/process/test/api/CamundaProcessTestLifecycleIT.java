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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.TextNode;
import io.camunda.client.CamundaClient;
import io.camunda.process.test.api.assertions.ProcessInstanceSelectors;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.testresult.ElementInstanceResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the test lifecycle manually, without the JUnit extension or the Spring listener, like a
 * custom integration for another test framework. Only the public API is used.
 */
class CamundaProcessTestLifecycleIT {

  private static CamundaProcessTestLifecycle lifecycle;
  private static CoverageCollector coverageCollector;

  // unique per test, because the coverage collector is shared by the tests
  private final String suiteId = "suite-" + UUID.randomUUID();
  private final String processId = "lifecycle-" + UUID.randomUUID();

  @BeforeAll
  static void startLifecycle() {
    final CamundaProcessTestRuntime runtime = CamundaProcessTestRuntime.newBuilder().build();
    coverageCollector = CoverageCollector.newBuilder().build();

    lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(runtime)
            .coverageCollector(coverageCollector)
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
  void shouldRunTestCaseWithStandardSteps() {
    // given
    final TestCaseLifecycle testCase = lifecycle.newTestCase();

    // when: the assertions work between begin and end
    testCase.begin();
    final long processInstanceKey = deployAndStartProcess();

    assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey)).isCompleted();

    testCase.end(CoverageTestIdentifier.of(suiteId, "Suite", "standard-steps", null), false);

    // then: the coverage is collected
    assertThat(coverageCollector.getAggregatedReport().getSuites())
        .filteredOn(suite -> suite.getId().equals(suiteId))
        .singleElement()
        .satisfies(
            suite ->
                assertThat(suite.getRuns())
                    .singleElement()
                    .satisfies(run -> assertThat(run.getName()).isEqualTo("standard-steps")));

    // and: the assertions are reset
    assertThatThrownBy(
            () -> assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey)))
        .isInstanceOf(IllegalStateException.class);

    // and: the data is deleted
    try (final CamundaClient client = lifecycle.getContext().createClient()) {
      Awaitility.await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () ->
                  assertThat(client.newProcessInstanceSearchRequest().send().join().items())
                      .isEmpty());
    }
  }

  @Test
  void shouldKeepDataIfDeleteDataIsSkipped() {
    // given: an integration that deploys its resources once, so it doesn't want to delete them
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();
    final long processInstanceKey = deployAndStartProcess();
    assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey)).isCompleted();

    // when: the steps run one by one, without deleting the data
    testCase.cleanup();
    testCase.resetClock();

    // then
    try (final CamundaClient client = lifecycle.getContext().createClient()) {
      assertThat(
              client
                  .newProcessInstanceSearchRequest()
                  .filter(filter -> filter.processInstanceKey(processInstanceKey))
                  .send()
                  .join()
                  .items())
          .hasSize(1);
    } finally {
      testCase.deleteData();
    }
  }

  @Test
  void shouldCollectTestResult() {
    // given
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    final CamundaClient client = lifecycle.getContext().createClient();
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("review")
                .zeebeUserTask()
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    final long processInstanceKey =
        client
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .variable("orderId", "order-1")
            .send()
            .join()
            .getProcessInstanceKey();

    // when / then: the data is exported asynchronously
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final ProcessTestResult result = testCase.collectTestResult();

              assertThat(result.getProcessInstanceTestResults())
                  .singleElement()
                  .satisfies(
                      instance -> {
                        assertThat(instance.getProcessInstanceKey())
                            .isEqualTo(String.valueOf(processInstanceKey));
                        assertThat(instance.getVariables())
                            .containsEntry("orderId", TextNode.valueOf("order-1"));
                        assertThat(instance.getActiveElementInstances())
                            .extracting(ElementInstanceResult::getElementId)
                            .contains("review");
                        assertThat(instance.getActiveIncidents()).isEmpty();
                      });
            });

    testCase.end(CoverageTestIdentifier.of(suiteId, "Suite", "collect-test-result", null), false);
  }

  private long deployAndStartProcess() {
    final CamundaClient client = lifecycle.getContext().createClient();

    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId).startEvent().endEvent().done(),
            processId + ".bpmn")
        .send()
        .join();

    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .send()
        .join()
        .getProcessInstanceKey();
  }
}

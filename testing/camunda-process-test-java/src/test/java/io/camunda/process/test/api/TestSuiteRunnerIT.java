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

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseFileSuiteResult;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCases;
import io.camunda.process.test.api.testCases.TestSuiteRunResult;
import io.camunda.process.test.api.testCases.TestSuiteRunner;
import io.camunda.process.test.api.testresult.ElementInstanceResult;
import io.camunda.process.test.impl.testCases.TestCasesReader;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs suites of JSON test cases like a custom integration for another test framework. Only the
 * public API is used.
 */
class TestSuiteRunnerIT {

  private static final String PROCESS_ID = "suite-runner-process";
  private static final String JOB_TYPE = "suite-runner-job";

  private static final ObjectMapper OBJECT_MAPPER =
      new ObjectMapper()
          .registerModules(new Jdk8Module(), new JavaTimeModule())
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);

  private static CamundaProcessTestLifecycle lifecycle;

  @BeforeAll
  static void startLifecycle() {
    lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(CamundaProcessTestRuntime.newBuilder().build())
            // keep the deployed process for all test cases, they don't see each other's data
            .dataDeletionMode(DataDeletionMode.NONE)
            .assertionTimeout(Duration.ofSeconds(2))
            .coverageCollector(CoverageCollector.newBuilder().build())
            .build();
    lifecycle.start();

    try (final CamundaClient client = lifecycle.getContext().createClient()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess(PROCESS_ID)
                  .startEvent("start")
                  .serviceTask("task", task -> task.zeebeJobType(JOB_TYPE))
                  .name("Task")
                  .endEvent("end")
                  .done(),
              "suite-runner-process.bpmn")
          .send()
          .join();
    }
  }

  @AfterAll
  static void closeLifecycle() throws Exception {
    // the assertion timeout is a global setting
    CamundaAssert.setAssertionTimeout(CamundaAssert.DEFAULT_ASSERTION_TIMEOUT);
    if (lifecycle != null) {
      lifecycle.close();
    }
  }

  @Test
  void shouldRunSuiteOfTestCaseFiles() throws Exception {
    // given
    final TestSuiteRunner suiteRunner = lifecycle.newTestSuiteRunner();
    final List<TestCaseFile> testCaseFiles = new ArrayList<>();
    testCaseFiles.addAll(readTestCaseFiles("invoice-test-cases.json"));
    testCaseFiles.addAll(readTestCaseFiles("other-test-cases.json"));

    // when
    final OffsetDateTime before = OffsetDateTime.now();
    final TestSuiteRunResult result = suiteRunner.execute(testCaseFiles);

    // then: the summary
    assertThat(result.getSummary().getTotalCount()).isEqualTo(3);
    assertThat(result.getSummary().getPassedCount()).isEqualTo(2);
    assertThat(result.getSummary().getFailedCount()).isEqualTo(1);
    assertThat(result.getSummary().getStartDate()).isAfterOrEqualTo(before);
    assertThat(result.getSummary().getDuration())
        .isGreaterThanOrEqualTo(
            result.getTestCaseResults().stream()
                .map(TestCaseFileResult::getDuration)
                .reduce(Duration.ZERO, Duration::plus));

    // and: the results are in the order of the test cases
    assertThat(result.getTestCaseResults())
        .extracting(
            TestCaseFileResult::getFileName,
            TestCaseFileResult::getName,
            TestCaseFileResult::getStatus)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "invoice-test-cases.json", "Passing test case", TestCaseRunStatus.PASSED),
            org.assertj.core.groups.Tuple.tuple(
                "invoice-test-cases.json", "Failing test case", TestCaseRunStatus.FAILED),
            org.assertj.core.groups.Tuple.tuple(
                "other-test-cases.json",
                "Passing test case in another file",
                TestCaseRunStatus.PASSED));

    // and: the passed test case has completed its process instance
    final TestCaseFileSuiteResult passed = result.getTestCaseResults().get(0);
    assertThat(passed.getFailure()).isEmpty();
    assertThat(passed.getProcessInstanceResults())
        .singleElement()
        .satisfies(
            processInstance -> {
              assertThat(processInstance.getProcessDefinitionId()).isEqualTo(PROCESS_ID);
              assertThat(processInstance.getProcessDefinitionVersion()).isEqualTo(1);
              assertThat(processInstance.getState()).isEqualTo(ProcessInstanceState.COMPLETED);
              assertThat(processInstance.getVariables()).containsEntry("orderId", "order-1");
              assertThat(processInstance.getActiveElementInstances()).isEmpty();
            });
    assertThat(passed.getCoverage()).isPresent();
    assertThat(passed.getCoverage().get().getProcessCoverages())
        .singleElement()
        .satisfies(
            coverage -> {
              assertThat(coverage.getProcessDefinitionId()).isEqualTo(PROCESS_ID);
              assertThat(coverage.getCompletedElements()).contains("start", "task", "end");
            });

    // and: the failed test case shows the failure and what the process instance waits for
    final TestCaseFileSuiteResult failed = result.getTestCaseResults().get(1);
    assertThat(failed.getFailure())
        .hasValueSatisfying(
            failure -> {
              assertThat(failure.getInstructionIndex()).isEqualTo(1);
              assertThat(failure.getInstruction().getType()).isEqualTo("ASSERT_PROCESS_INSTANCE");
              assertThat(failure.getMessage()).contains(PROCESS_ID);
            });
    assertThat(failed.getProcessInstanceResults())
        .singleElement()
        .satisfies(
            processInstance -> {
              assertThat(processInstance.getState()).isEqualTo(ProcessInstanceState.ACTIVE);
              assertThat(processInstance.getActiveElementInstances())
                  .extracting(ElementInstanceResult::getElementId)
                  .containsExactly("task");
            });
    assertThat(failed.getCoverage()).isPresent();
    assertThat(failed.getCoverage().get().getProcessCoverages())
        .singleElement()
        .satisfies(
            coverage ->
                assertThat(coverage.getCompletedElements())
                    .contains("start")
                    .doesNotContain("end"));

    // and: the overall coverage contains the coverage of all test cases
    assertThat(result.getCoverage().get().getProcessCoverages())
        .singleElement()
        .satisfies(
            coverage ->
                assertThat(coverage.getCompletedElements()).contains("start", "task", "end"));

    // and: the report is serializable
    final String json = OBJECT_MAPPER.writeValueAsString(result);
    assertThat(OBJECT_MAPPER.readValue(json, TestSuiteRunResult.class)).isEqualTo(result);
  }

  @Test
  void shouldReportOnlyCoverageOfTheSuiteRun() throws Exception {
    // given
    final TestSuiteRunner suiteRunner = lifecycle.newTestSuiteRunner();
    final List<TestCaseFile> passingTestCase =
        readTestCaseFiles("other-test-cases.json").subList(0, 1);
    final List<TestCaseFile> failingTestCase =
        readTestCaseFiles("invoice-test-cases.json").subList(1, 2);

    // when
    final TestSuiteRunResult passingRun = suiteRunner.execute(passingTestCase);
    final TestSuiteRunResult failingRun = suiteRunner.execute(failingTestCase);

    // then: the second run doesn't contain the coverage of the first run
    assertThat(passingRun.getCoverage().get().getProcessCoverages())
        .singleElement()
        .satisfies(coverage -> assertThat(coverage.getCompletedElements()).contains("end"));

    assertThat(failingRun.getTestCaseResults())
        .singleElement()
        .satisfies(
            testCaseResult ->
                assertThat(testCaseResult.getStatus()).isEqualTo(TestCaseRunStatus.FAILED));
    assertThat(failingRun.getCoverage().get().getProcessCoverages())
        .singleElement()
        .satisfies(
            coverage ->
                assertThat(coverage.getCompletedElements())
                    .contains("start")
                    .doesNotContain("end"));
  }

  @Test
  void shouldReturnEmptyReportForEmptySuite() {
    // when
    final TestSuiteRunResult result =
        lifecycle.newTestSuiteRunner().execute(Collections.emptyList());

    // then
    assertThat(result.getSummary().getTotalCount()).isZero();
    assertThat(result.getTestCaseResults()).isEmpty();
    assertThat(result.getCoverage()).isEmpty();
  }

  private static List<TestCaseFile> readTestCaseFiles(final String fileName) throws IOException {
    try (final InputStream stream =
        TestSuiteRunnerIT.class.getResourceAsStream("/testSuiteRunnerIT/" + fileName)) {
      final TestCases testCases = new TestCasesReader().read(stream);
      final List<TestCaseFile> testCaseFiles = new ArrayList<>();
      testCases
          .getTestCases()
          .forEach(testCase -> testCaseFiles.add(TestCaseFile.of(fileName, testCase)));
      return testCaseFiles;
    }
  }
}

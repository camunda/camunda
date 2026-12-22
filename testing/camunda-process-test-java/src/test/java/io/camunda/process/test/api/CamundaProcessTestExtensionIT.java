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

import static io.camunda.process.test.api.CamundaAssert.assertThatDecision;
import static io.camunda.process.test.api.CamundaAssert.assertThatIncident;
import static io.camunda.process.test.api.CamundaAssert.assertThatProcessInstance;
import static io.camunda.process.test.api.CamundaAssert.assertThatUserTask;
import static io.camunda.process.test.api.assertions.ElementSelectors.byId;
import static io.camunda.process.test.api.assertions.ElementSelectors.byName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.DocumentReferenceResponse;
import io.camunda.client.api.response.EvaluateDecisionResponse;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.response.DecisionRequirements;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.process.test.api.assertions.DecisionSelectors;
import io.camunda.process.test.api.assertions.ElementSelectors;
import io.camunda.process.test.api.assertions.IncidentSelector;
import io.camunda.process.test.api.assertions.IncidentSelectors;
import io.camunda.process.test.api.assertions.ProcessInstanceSelectors;
import io.camunda.process.test.api.assertions.UserTaskSelectors;
import io.camunda.process.test.api.assertions.VariableSelectors;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.coverage.model.CoverageReport;
import io.camunda.process.test.api.coverage.model.CoverageRunReport;
import io.camunda.process.test.api.coverage.model.ProcessCoverage;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.judge.MultimodalChatModelAdapter;
import io.camunda.process.test.api.judge.ResolvedDocument;
import io.camunda.process.test.api.mock.JobWorkerMockBuilder.JobWorkerMock;
import io.camunda.process.test.api.mock.VariablesTable;
import io.camunda.process.test.api.testCases.ImmutableProcessDefinitionSelector;
import io.camunda.process.test.api.testCases.ImmutableTestCase;
import io.camunda.process.test.api.testCases.TestCase;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseInstruction;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.api.testCases.TestCaseSource;
import io.camunda.process.test.api.testCases.instructions.ImmutableCreateProcessInstanceInstruction;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;

@CamundaProcessTest
public class CamundaProcessTestExtensionIT {

  // to be injected
  private CamundaClient client;
  private CamundaProcessTestContext processTestContext;
  private TestCaseRunner testCaseRunner;

  private long deployProcessModel(final BpmnModelInstance processModel) {
    return client
        .newDeployResourceCommand()
        .addProcessModel(processModel, "testProcess.bpmn")
        .send()
        .join()
        .getProcesses()
        .get(0)
        .getProcessDefinitionKey();
  }

  @Nested
  class ProcessInstanceTests {

    @Test
    void shouldAssertProcessInstance() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .name("start")
              .zeebeOutputExpression("\"active\"", "status")
              .userTask()
              .name("task")
              .endEvent()
              .name("end")
              .zeebeOutputExpression("\"ok\"", "result")
              .done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      // when
      final ProcessInstanceEvent processInstance =
          client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

      // then
      CamundaAssert.assertThatProcessInstance(processInstance)
          .isActive()
          .hasActiveElements(byName("task"));
    }

    @Test
    void shouldAssertUserTask() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithUserTask());
      client.newCreateInstanceCommand().processDefinitionKey(processDefinitionKey).send().join();

      // then
      assertThatUserTask(UserTaskSelectors.byElementId("user-task-1")).isCreated();
    }

    @Test
    void shouldAssertDecision() {
      // given
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/decision-table-unique.dmn")
          .send()
          .join();

      final long processDefinitionKey = deployProcessModel(processModelWithBusinessRuleTask());

      client
          .newCreateInstanceCommand()
          .processDefinitionKey(processDefinitionKey)
          .variable("lightsaber_color", "blue")
          .send()
          .join();

      // then
      final Map<String, Object> expectedOutput = new HashMap<>();
      expectedOutput.put("jedi_or_sith", "jedi");
      expectedOutput.put("force_user", "Mace");

      assertThatDecision(DecisionSelectors.byName("Jedi or Sith"))
          .isEvaluated()
          .hasOutput(expectedOutput);
    }

    private BpmnModelInstance processModelWithUserTask() {
      return Bpmn.createExecutableProcess("test-process-with-user-task")
          .startEvent("start-1")
          .userTask("user-task-1")
          .name("user-task")
          .zeebeUserTask()
          .boundaryEvent("error-boundary-event")
          .error("bpmn-error")
          .endEvent("error-end")
          .moveToActivity("user-task-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance processModelWithBusinessRuleTask() {
      return Bpmn.createExecutableProcess("test-process")
          .startEvent("start-1")
          .businessRuleTask("business-rule-1")
          .zeebeCalledDecisionId("jedi_or_sith")
          .zeebeResultVariable("jedi_or_sith")
          .userTask("user-task-1")
          .endEvent("success-end")
          .done();
    }
  }

  @Nested
  class CustomAssertionTests {

    @Test
    void shouldQueryAndAssertProcessInstance() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .name("start")
              .userTask()
              .name("task")
              .endEvent()
              .name("end")
              .done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      // when
      final ProcessInstanceEvent processInstance =
          client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

      // then
      Awaitility.await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () ->
                  assertThat(client.newProcessInstanceSearchRequest().send().join().items())
                      .hasSize(1)
                      .extracting(ProcessInstance::getProcessInstanceKey)
                      .contains(processInstance.getProcessInstanceKey()));
    }

    @Test
    void shouldQueryAndAssertUserTask() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .name("start")
              .userTask(
                  "task",
                  userTask -> userTask.zeebeUserTask().zeebeAssignee("me").zeebeTaskPriority("60"))
              .name("task")
              .endEvent()
              .name("end")
              .done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      // when
      final ProcessInstanceEvent processInstance =
          client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

      // then
      CamundaAssert.assertThatProcessInstance(processInstance)
          .isActive()
          .hasActiveElements(byName("task"));

      Awaitility.await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () ->
                  client
                      .newUserTaskSearchRequest()
                      .filter(
                          filter ->
                              filter
                                  .processInstanceKey(processInstance.getProcessInstanceKey())
                                  .state(UserTaskState.CREATED))
                      .send()
                      .join()
                      .items(),
              userTasks -> {
                assertThat(userTasks).isNotEmpty();

                final UserTask userTask = userTasks.get(0);
                assertThat(userTask)
                    .returns("task", UserTask::getName)
                    .returns("me", UserTask::getAssignee)
                    .returns(60, UserTask::getPriority);

                // when: complete the user task
                client.newCompleteUserTaskCommand(userTask.getUserTaskKey()).send().join();
              });

      // then: verify that the user task and the process instance are completed
      CamundaAssert.assertThatProcessInstance(processInstance)
          .hasCompletedElements(byName("task"))
          .isCompleted();
    }
  }

  @Nested
  class CoverageTests {

    @Test
    void shouldCoverProcess(final TestInfo testInfo) {
      // given
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();
      final BpmnModelInstance simpleGatewayProcess = simpleGatewayProcess();

      // when: run 1 - takes default flow (no gatewayAnswer variable)
      client
          .newDeployResourceCommand()
          .addProcessModel(simpleGatewayProcess, "test-with-simple-gateway.bpmn")
          .send()
          .join();
      final ProcessInstanceEvent processInstance1 =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("test-with-simple-gateway")
              .latestVersion()
              .send()
              .join();
      CamundaAssert.assertThat(processInstance1).isCompleted();

      // when: run 2 - takes yes flow
      final ProcessInstanceEvent processInstance2 =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("test-with-simple-gateway")
              .latestVersion()
              .variable("gatewayAnswer", "yes")
              .send()
              .join();
      CamundaAssert.assertThat(processInstance2).isCompleted();

      final String testName = testInfo.getDisplayName();
      final CoverageRunReport coverageRunReport =
          collectCoverageRunReport(coverageCollector, testName);

      // then
      assertThat(coverageRunReport.getProcessCoverages()).hasSize(2);
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getCompletedElements)
          .containsExactly(
              Arrays.asList("StartEvent", "GatewayEvent", "NoEvent", "EndEvent"),
              Arrays.asList("StartEvent", "GatewayEvent", "YesEvent", "EndEvent"));
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getTakenSequenceFlows)
          .containsExactly(
              Arrays.asList("FlowGateway", "FlowGatewayDefault", "FlowNoEnd"),
              Arrays.asList("FlowGateway", "FlowGatewayYes", "FlowYesEnd"));
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getCoverage)
          .containsExactly(0.7, 0.7);
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getProcessDefinitionId)
          .containsExactly("test-with-simple-gateway", "test-with-simple-gateway");
    }

    @Test
    void shouldCoverDecision(final TestInfo testInfo) {
      // given
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();

      // when
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/simple-decision-table.dmn")
          .send()
          .join();

      final EvaluateDecisionResponse decisionResponse =
          client
              .newEvaluateDecisionCommand()
              .decisionId("simple_decision")
              .variable("yes_or_no", "yes")
              .send()
              .join();

      assertThatDecision(decisionResponse).isEvaluated();

      final String testName = testInfo.getDisplayName();
      final CoverageRunReport coverageRunReport =
          collectCoverageRunReport(coverageCollector, testName);

      // then
      assertThat(coverageRunReport.getDecisionCoverages()).hasSize(1);
      assertThat(coverageRunReport.getDecisionCoverages())
          .first()
          .satisfies(
              dc -> {
                assertThat(dc.getDecisionDefinitionId()).isEqualTo("simple_decision");
                assertThat(dc.getMatchedRuleIds()).containsExactly("DecisionRule_0ikukos");
                assertThat(dc.getMatchedRuleIndices()).containsExactly(1);
                assertThat(dc.getCoverage()).isEqualTo(0.5);
              });
    }

    /**
     * A mocked child process is a stub that the test framework deploys in place of the real child
     * process. It is not part of what the test covers, so it has no place in the report - the
     * coverage it reports is the coverage of the stub, not of the process it stands in for.
     */
    @Test
    void shouldNotCoverMockedChildProcess(final TestInfo testInfo) {
      // given: a process that calls a child process, and a mock standing in for that child
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();
      final BpmnModelInstance parentProcess =
          Bpmn.createExecutableProcess("test-with-mocked-child")
              .startEvent("StartEvent")
              .sequenceFlowId("FlowToChild")
              .callActivity("CallChild", c -> c.zeebeProcessId("mocked-child-process"))
              .sequenceFlowId("FlowToEnd")
              .endEvent("EndEvent")
              .done();

      processTestContext.mockChildProcess("mocked-child-process");
      client
          .newDeployResourceCommand()
          .addProcessModel(parentProcess, "test-with-mocked-child.bpmn")
          .send()
          .join();

      // when
      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("test-with-mocked-child")
              .latestVersion()
              .send()
              .join();
      CamundaAssert.assertThat(processInstance).isCompleted();

      final CoverageRunReport coverageRunReport =
          collectCoverageRunReport(coverageCollector, testInfo.getDisplayName());

      // then: only the process under test is covered
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getProcessDefinitionId)
          .containsExactly("test-with-mocked-child");
    }

    /**
     * The reported scenario: one suite covers a process end to end, a second suite mocks that same
     * process id as a child. Each suite collects only what it ran - as it would with its own
     * runtime - so the mock has to leave no trace in the aggregated report. Otherwise that report
     * holds two models for the one process id, renders the stub in place of the real diagram, and
     * counts the stub's elements on top of the ones the test actually covered.
     */
    @Test
    void shouldNotExceed100PercentWhenProcessIsAlsoMockedElsewhere() {
      // given: a suite that covers the process end to end
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();
      final Instant processUnderTestSuiteStart = processTestContext.getCurrentTime();
      final BpmnModelInstance processUnderTest =
          Bpmn.createExecutableProcess("tested-and-mocked-process")
              .startEvent("StartEvent")
              .sequenceFlowId("FlowToTask")
              .task("Task_Inside_Tested_Process")
              .sequenceFlowId("FlowToEnd")
              .endEvent("EndEvent")
              .done();
      client
          .newDeployResourceCommand()
          .addProcessModel(processUnderTest, "tested-and-mocked-process.bpmn")
          .send()
          .join();
      final ProcessInstanceEvent testedInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("tested-and-mocked-process")
              .latestVersion()
              .send()
              .join();
      CamundaAssert.assertThat(testedInstance).isCompleted();
      final CoverageReport processUnderTestReport =
          collectSuiteCoverage(
              coverageCollector, ProcessUnderTestSuite.class, processUnderTestSuiteStart);

      // when: a second suite mocks that very process as a child
      final Instant mockingSuiteStart = processTestContext.getCurrentTime();
      final BpmnModelInstance callerProcess =
          Bpmn.createExecutableProcess("test-calling-the-mocked-process")
              .startEvent("StartEvent")
              .callActivity("CallChild", c -> c.zeebeProcessId("tested-and-mocked-process"))
              .endEvent("EndEvent")
              .done();
      processTestContext.mockChildProcess("tested-and-mocked-process");
      client
          .newDeployResourceCommand()
          .addProcessModel(callerProcess, "test-calling-the-mocked-process.bpmn")
          .send()
          .join();
      final ProcessInstanceEvent callerInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("test-calling-the-mocked-process")
              .latestVersion()
              .send()
              .join();
      CamundaAssert.assertThat(callerInstance).isCompleted();
      final CoverageReport mockingReport =
          collectSuiteCoverage(coverageCollector, MockingSuite.class, mockingSuiteStart);

      // then: the suite under test describes the process by the model it covered, in full
      assertThat(processUnderTestReport.getProcessModels())
          .filteredOn(model -> "tested-and-mocked-process".equals(model.getProcessDefinitionId()))
          .singleElement()
          .satisfies(model -> assertThat(model.getXml()).contains("Task_Inside_Tested_Process"));
      assertThat(processUnderTestReport.getProcessCoverages())
          .filteredOn(
              coverage -> "tested-and-mocked-process".equals(coverage.getProcessDefinitionId()))
          .singleElement()
          .satisfies(coverage -> assertThat(coverage.getCoverage()).isEqualTo(1.0));

      // and: the mocking suite contributes neither a stub model nor coverage for it, so
      // aggregating the two can neither swap the diagram nor push coverage past 100%
      assertThat(mockingReport.getProcessModels())
          .noneMatch(model -> "tested-and-mocked-process".equals(model.getProcessDefinitionId()));
      assertThat(mockingReport.getProcessCoverages())
          .noneMatch(
              coverage -> "tested-and-mocked-process".equals(coverage.getProcessDefinitionId()));
    }

    /**
     * The decision counterpart of {@link #shouldNotCoverMockedChildProcess(TestInfo)}: a mocked DMN
     * decision is a stub that the test framework deploys in place of the real decision, so the
     * report has nothing to say about it either.
     *
     * <p>Nothing has to be filtered for this to hold today - a mocked decision is deployed as a
     * literal expression, and coverage only looks at decision tables. This pins the behaviour so
     * that a change to either side has to keep mocks out of the report deliberately.
     */
    @Test
    void shouldNotCoverMockedDmnDecision(final TestInfo testInfo) {
      // given: a process that calls a decision, and a mock standing in for that decision
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();
      final BpmnModelInstance processCallingDecision =
          Bpmn.createExecutableProcess("test-with-mocked-decision")
              .startEvent("StartEvent")
              .sequenceFlowId("FlowToDecision")
              .businessRuleTask(
                  "CallDecision",
                  task ->
                      task.zeebeCalledDecisionId("mocked-decision").zeebeResultVariable("result"))
              .sequenceFlowId("FlowToEnd")
              .endEvent("EndEvent")
              .done();

      processTestContext.mockDmnDecision("mocked-decision", "mocked-output");
      client
          .newDeployResourceCommand()
          .addProcessModel(processCallingDecision, "test-with-mocked-decision.bpmn")
          .send()
          .join();

      // when
      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("test-with-mocked-decision")
              .latestVersion()
              .send()
              .join();
      CamundaAssert.assertThat(processInstance).isCompleted();

      final CoverageRunReport coverageRunReport =
          collectCoverageRunReport(coverageCollector, testInfo.getDisplayName());

      // then: the process under test is covered, the mocked decision is not
      assertThat(coverageRunReport.getProcessCoverages())
          .extracting(ProcessCoverage::getProcessDefinitionId)
          .containsExactly("test-with-mocked-decision");
      assertThat(coverageRunReport.getDecisionCoverages()).isEmpty();
    }

    /**
     * The decision counterpart of {@link
     * #shouldNotExceed100PercentWhenProcessIsAlsoMockedElsewhere()}: one suite covers a decision
     * end to end, a second suite mocks that same decision id. The mock has to leave no trace in the
     * aggregated report, or that report holds two models for the one decision id and reports the
     * stub's rules - of which it has none - as the decision's own.
     */
    @Test
    void shouldNotReportMockedDecisionWhenDecisionIsAlsoTestedElsewhere() {
      // given: a suite that covers the decision end to end
      final CoverageCollector coverageCollector = CoverageCollector.newBuilder().build();
      final Instant decisionUnderTestSuiteStart = processTestContext.getCurrentTime();
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/tested-and-mocked-decision.dmn")
          .send()
          .join();
      for (final String input : Arrays.asList("yes", "no")) {
        assertThatDecision(
                client
                    .newEvaluateDecisionCommand()
                    .decisionId("tested-and-mocked-decision")
                    .variable("yes_or_no", input)
                    .send()
                    .join())
            .isEvaluated();
      }
      final CoverageReport decisionUnderTestReport =
          collectSuiteCoverage(
              coverageCollector, DecisionUnderTestSuite.class, decisionUnderTestSuiteStart);

      // when: a second suite mocks that very decision
      final Instant mockingSuiteStart = processTestContext.getCurrentTime();
      processTestContext.mockDmnDecision("tested-and-mocked-decision", ":|");
      assertThatDecision(
              client
                  .newEvaluateDecisionCommand()
                  .decisionId("tested-and-mocked-decision")
                  .send()
                  .join())
          .isEvaluated();
      final CoverageReport mockingReport =
          collectSuiteCoverage(coverageCollector, DecisionMockingSuite.class, mockingSuiteStart);

      // then: the suite under test describes the decision by the table it covered, in full
      assertThat(decisionUnderTestReport.getDecisionModels())
          .filteredOn(model -> "tested-and-mocked-decision".equals(model.getDecisionDefinitionId()))
          .singleElement()
          .satisfies(model -> assertThat(model.getTotalRuleCount()).isEqualTo(2));
      assertThat(decisionUnderTestReport.getDecisionCoverages())
          .filteredOn(
              coverage -> "tested-and-mocked-decision".equals(coverage.getDecisionDefinitionId()))
          .singleElement()
          .satisfies(coverage -> assertThat(coverage.getCoverage()).isEqualTo(1.0));

      // and: the mocking suite contributes neither a stub model nor coverage for it, so
      // aggregating the two can neither swap the decision table nor distort its coverage
      assertThat(mockingReport.getDecisionModels())
          .noneMatch(model -> "tested-and-mocked-decision".equals(model.getDecisionDefinitionId()));
      assertThat(mockingReport.getDecisionCoverages())
          .noneMatch(
              coverage -> "tested-and-mocked-decision".equals(coverage.getDecisionDefinitionId()));
    }

    private CoverageReport collectSuiteCoverage(
        final CoverageCollector coverageCollector,
        final Class<?> suite,
        final Instant suiteStartTime) {
      return coverageCollector.collectTestRunCoverage(
          CoverageTestIdentifier.of(suite, "run", null), client, suiteStartTime);
    }

    private BpmnModelInstance simpleGatewayProcess() {
      return Bpmn.createExecutableProcess("test-with-simple-gateway")
          .startEvent("StartEvent")
          .sequenceFlowId("FlowGateway")
          .exclusiveGateway("GatewayEvent")
          .sequenceFlowId("FlowGatewayYes")
          .conditionExpression("= gatewayAnswer = \"yes\"")
          .task("YesEvent")
          .sequenceFlowId("FlowYesEnd")
          .endEvent("EndEvent")
          .moveToLastExclusiveGateway()
          .defaultFlow()
          .sequenceFlowId("FlowGatewayDefault")
          .task("NoEvent")
          .sequenceFlowId("FlowNoEnd")
          .connectTo("EndEvent")
          .done();
    }

    private CoverageRunReport collectCoverageRunReport(
        final CoverageCollector coverageCollector, final String testName) {
      final CoverageReport coverageReport =
          coverageCollector.collectTestRunCoverage(
              CoverageTestIdentifier.of(CamundaProcessTestExtensionIT.class, testName, null),
              client,
              null);
      return coverageReport.getSuites().stream()
          .flatMap(report -> report.getRuns().stream())
          .filter(run -> run.getName().equals(testName))
          .findFirst()
          .orElseThrow(() -> new AssertionError("No run report found for " + testName));
    }
  }

  @Nested
  class JsonTests {

    @ParameterizedTest
    @TestCaseSource
    void shouldPass(final TestCase testCase, final String filename) {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process")
              .startEvent("start")
              .name("Start")
              .serviceTask("task", task -> task.zeebeJobType("test"))
              .name("Task")
              .endEvent("end")
              .name("End")
              .done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      // when
      testCaseRunner.run(testCase);

      // then
      CamundaAssert.assertThatProcessInstance(ProcessInstanceSelectors.byProcessId("process"))
          .isCreated();
    }

    @Test
    void shouldReturnResultOfPassedTestCase() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process").startEvent().endEvent().done();
      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      final TestCase testCase =
          ImmutableTestCase.builder()
              .name("passing test case")
              .addInstructions(createProcessInstanceInstruction("process"))
              .build();

      // when
      final TestCaseFileResult result =
          testCaseRunner.execute(TestCaseFile.of("test-cases.json", testCase));

      // then
      assertThat(result.getFileName()).isEqualTo("test-cases.json");
      assertThat(result.getName()).isEqualTo(testCase.getName());
      assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.PASSED);
      assertThat(result.getDuration()).isPositive();
      assertThat(result.getFailure()).isEmpty();
    }

    @Test
    void shouldReturnResultOfFailedTestCase() {
      // given
      final TestCaseInstruction failingInstruction =
          createProcessInstanceInstruction("not-deployed-process");
      final TestCase testCase =
          ImmutableTestCase.builder()
              .name("failing test case")
              .addInstructions(failingInstruction)
              .build();

      // when
      final TestCaseFileResult result =
          testCaseRunner.execute(TestCaseFile.of("test-cases.json", testCase));

      // then
      assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.FAILED);
      assertThat(result.getName()).isEqualTo(testCase.getName());
      assertThat(result.getDuration()).isPositive();
      assertThat(result.getFailure())
          .hasValueSatisfying(
              failure -> {
                assertThat(failure.getInstruction()).isEqualTo(failingInstruction);
                assertThat(failure.getInstructionIndex()).isZero();
                assertThat(failure.getMessage()).contains("not-deployed-process");
              });
    }

    private TestCaseInstruction createProcessInstanceInstruction(final String processId) {
      return ImmutableCreateProcessInstanceInstruction.builder()
          .processDefinitionSelector(
              ImmutableProcessDefinitionSelector.builder().processDefinitionId(processId).build())
          .build();
    }
  }

  @Nested
  class TimerEventTests {

    private final Duration timerDuration = Duration.ofHours(1);

    @BeforeEach
    void deployProcess() {
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process")
              .startEvent("start")
              .intermediateCatchEvent("timer", e -> e.timerWithDuration(timerDuration.toString()))
              .endEvent("end")
              .done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();
    }

    @Test
    void shouldIncreaseTimeAndTriggerTimerEvent() {
      // given
      final ProcessInstanceEvent processInstance =
          client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

      // when
      CamundaAssert.assertThatProcessInstance(processInstance).hasActiveElements(byId("timer"));

      processTestContext.increaseTime(timerDuration);

      // then
      CamundaAssert.assertThatProcessInstance(processInstance)
          .isCompleted()
          .hasCompletedElements(byId("timer"));
    }

    @Test
    void shouldSetTimeAndTriggerTimerEvent() {
      // given
      final ProcessInstanceEvent processInstance =
          client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

      // when
      CamundaAssert.assertThatProcessInstance(processInstance).hasActiveElements(byId("timer"));

      final Instant currentTime = processTestContext.getCurrentTime();
      processTestContext.setTime(currentTime.plus(timerDuration));

      // then
      CamundaAssert.assertThatProcessInstance(processInstance)
          .isCompleted()
          .hasCompletedElements(byId("timer"));
    }
  }

  @Nested
  class VariableTests {

    @Test
    void shouldAssertTruncatedVariable() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("process").startEvent().endEvent().done();

      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      final Map<String, Object> variables = new HashMap<>();
      variables.put("small", "smallValue");
      variables.put("large", createLargeStringValue());

      // when
      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .variables(variables)
              .send()
              .join();

      // then
      CamundaAssert.assertThatProcessInstance(processInstance).hasVariables(variables);

      assertThat(
              client.newVariableSearchRequest().filter(f -> f.name("large")).execute().singleItem())
          .describedAs("Ensure that the variable is large enough to be truncated")
          .satisfies(variable -> assertThat(variable.isTruncated()).isTrue());
    }

    @Test
    void shouldMatchVariableWithNameAndValueContainsSelector() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithVariables());
      final Map<String, Object> variables = new HashMap<>();
      variables.put("order_id", "order-123");
      variables.put("other", "value");
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .variables(variables)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent)
          .hasVariable(VariableSelectors.byName("order_id"), "order-123")
          .hasVariable(VariableSelectors.byValueContains("order"), "order-123")
          .hasVariable(
              VariableSelectors.byName("order_id").and(VariableSelectors.byValueContains("order")),
              "order-123");
    }

    @Test
    void shouldUpdateVariables() {
      // given
      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .userTask("task")
              .zeebeUserTask()
              .endEvent()
              .done());

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .variable("a", "init")
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Map<String, Object> updatedVariables = new HashMap<>();
      updatedVariables.put("global", "updated");
      updatedVariables.put("b", "new");

      processTestContext.updateVariables(
          ProcessInstanceSelectors.byKey(processInstanceKey), updatedVariables);

      // then
      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasVariables(updatedVariables);
    }

    @Test
    void shouldUpdateLocalVariables() {
      // given
      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .userTask("task")
              .zeebeUserTask()
              .zeebeInputExpression("init", "local")
              .endEvent()
              .done());

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .variable("global", "init")
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Map<String, Object> updatedVariables = new HashMap<>();
      updatedVariables.put("global", "updated");
      updatedVariables.put("local", "updated");
      updatedVariables.put("other", "new");

      processTestContext.updateLocalVariables(
          ProcessInstanceSelectors.byKey(processInstanceKey),
          ElementSelectors.byId("task"),
          updatedVariables);

      // then
      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasVariable("global", "updated")
          .hasVariable("other", "new")
          .hasLocalVariable(ElementSelectors.byId("task"), "local", "updated");
    }

    @Test
    void shouldAssertVariableSatisfiesExpression() {
      // given
      final Map<String, Object> helmet = new HashMap<>();
      helmet.put("name", "Helmet");
      helmet.put("quantity", 1);
      final Map<String, Object> flag = new HashMap<>();
      flag.put("name", "Flag");
      flag.put("quantity", 1);
      final Map<String, Object> oxygenTank = new HashMap<>();
      oxygenTank.put("name", "Oxygen tank");
      oxygenTank.put("quantity", 3);
      final Map<String, Object> order = new HashMap<>();
      order.put("status", "approved");
      order.put("items", Arrays.asList(helmet, flag, oxygenTank));

      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .userTask("review")
              .zeebeUserTask()
              .endEvent()
              .done());

      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .variable("order", order)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstance)
          .hasVariableSatisfiesExpression(
              VariableSelectors.byName("order"),
              "order.status = \"approved\" and count(order.items) = 3 and "
                  + "order.items[name = \"Helmet\"][1].quantity = 1");
    }

    @Test
    void shouldAssertLocalVariableSatisfiesExpression() {
      // given
      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .userTask("review")
              .zeebeUserTask()
              .zeebeInputExpression("order.status", "localStatus")
              .endEvent()
              .done());

      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .variable("order", Collections.singletonMap("status", "approved"))
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstance)
          .hasLocalVariableSatisfiesExpression(
              ElementSelectors.byId("review"),
              VariableSelectors.byName("localStatus"),
              "localStatus = \"approved\"");
    }

    private BpmnModelInstance processModelWithVariables() {
      return Bpmn.createExecutableProcess("test-process-variables")
          .startEvent()
          .endEvent("success-end")
          .done();
    }

    private String createLargeStringValue() {
      final int sizeBytes = 100 * 1024; // 100 KB
      final char[] chars = new char[sizeBytes];
      java.util.Arrays.fill(chars, 'x');
      return new String(chars);
    }
  }

  @Nested
  class MessageEventTests {

    @Test
    public void shouldAssertMessageSubscription() {
      // given
      final BpmnModelInstance process =
          Bpmn.createExecutableProcess("MoonExplorationProcess")
              .startEvent("start")
              .intermediateCatchEvent(
                  "message",
                  e ->
                      e.message(
                          m -> m.name("AstronautReady").zeebeCorrelationKeyExpression("astronaut")))
              .endEvent("end")
              .done();

      client
          .newDeployResourceCommand()
          .addProcessModel(process, "MoonExplorationProcess.bpmn")
          .send()
          .join();

      // when
      final ProcessInstanceEvent processInstance =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("MoonExplorationProcess")
              .latestVersion()
              .variable("astronaut", "Zee")
              .send()
              .join();

      CamundaAssert.assertThatProcessInstance(processInstance)
          .isWaitingForMessage("AstronautReady")
          .isWaitingForMessage("AstronautReady", "Zee")
          .isNotWaitingForMessage("AstronautReady", "Cam")
          .isNotWaitingForMessage("ProximityAlarm");

      client
          .newCorrelateMessageCommand()
          .messageName("AstronautReady")
          .correlationKey("Zee")
          .send()
          .join();

      // then
      CamundaAssert.assertThatProcessInstance(processInstance)
          .hasCorrelatedMessage("AstronautReady")
          .hasCorrelatedMessage("AstronautReady", "Zee");
    }
  }

  @Nested
  class DeploymentAnnotationTests {

    @TestDeployment(
        resources = {
          "camundaProcessTestExtensionIT/hello-world.bpmn",
          "camundaProcessTestExtensionIT/greeting.dmn"
        })
    @Test
    void shouldDeployResources() {
      // then
      Awaitility.await("Wait until deployment resources are available (eventually)")
          .untilAsserted(
              () -> {
                assertThat(client.newProcessDefinitionSearchRequest().send().join().items())
                    .extracting(ProcessDefinition::getResourceName)
                    .describedAs("Expect the BPMN process to be deployed")
                    .contains("camundaProcessTestExtensionIT/hello-world.bpmn");

                assertThat(client.newDecisionRequirementsSearchRequest().send().join().items())
                    .extracting(DecisionRequirements::getResourceName)
                    .describedAs("Expect the DMN decision to be deployed")
                    .contains("camundaProcessTestExtensionIT/greeting.dmn");
              });
    }
  }

  @Nested
  class JobCompletionTests {

    @Test
    void shouldCompleteJobWithVariableMapper() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithServiceTask());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .variables(Collections.singletonMap("id", 1))
              .send()
              .join();

      // when
      processTestContext.completeJob(
          "test",
          inputVars -> {
            final int id = ((Number) inputVars.get("id")).intValue();
            return Collections.singletonMap("user", id == 1 ? "Alice" : "Bob");
          });

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariable("user", "Alice");
    }

    @Test
    void shouldCompleteJobWithVariables() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithServiceTask());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);

      // when
      processTestContext.completeJob("test", variables);

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("success-end");
      assertThatProcessInstance(processInstanceEvent).hasVariables(variables);
    }

    @Test
    void shouldCompleteJobWithExampleData() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithExampleData());

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      processTestContext.completeJobWithExampleData("email");

      // then
      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("send_status", 200);

      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);
    }

    @Test
    void shouldCompleteMultipleJobsBySameJobType() {
      // given: a multi-instance service task with a collection of two items
      final String jobType = "test-job";

      final long processDefinitionKey =
          deployProcessModel(
              Bpmn.createExecutableProcess("process")
                  .startEvent()
                  .serviceTask("service-task-1")
                  .zeebeJobType(jobType)
                  .multiInstance()
                  .zeebeInputCollectionExpression("[1,2]")
                  .done());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // when: complete both jobs
      processTestContext.completeJob(jobType);
      processTestContext.completeJob(jobType);

      // then: both jobs are completed (3 elements = 2 service tasks + multi-instance body)
      assertThatProcessInstance(processInstanceEvent)
          .isCompleted()
          .hasCompletedElement("service-task-1", 3);
    }

    @Test
    void shouldThrowBpmnErrorFromJobWithVariables() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithServiceTask());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);

      // when
      processTestContext.throwBpmnErrorFromJob("test", "bpmn-error", variables);

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("error-end");

      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("error_code", 123);
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);
    }

    private BpmnModelInstance processModelWithServiceTask() {
      return Bpmn.createExecutableProcess("test-process-with-service-task")
          .startEvent("start-1")
          .serviceTask("service-task-1")
          .zeebeJobType("test")
          .boundaryEvent("error-boundary-event")
          .error("bpmn-error")
          .zeebeOutputExpression("abc", "error_code")
          .endEvent("error-end")
          .moveToActivity("service-task-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance processModelWithExampleData() {
      return Bpmn.createExecutableProcess("process")
          .startEvent()
          .serviceTask(
              "send-email",
              t ->
                  t.zeebeJobType("email")
                      .zeebeProperty("camundaModeler:exampleOutputJson", "{\"send_status\": 200}"))
          .endEvent()
          .done();
    }
  }

  @Nested
  class UserTaskCompletionTests {

    @Test
    void shouldCompleteUserTaskWithVariableMapper() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithUserTask());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .variables(Collections.singletonMap("id", 2))
              .send()
              .join();

      // when
      processTestContext.completeUserTask(
          "user-task-1",
          inputVars -> {
            final int id = ((Number) inputVars.get("id")).intValue();
            return Collections.singletonMap("user", id == 1 ? "Alice" : "Bob");
          });

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariable("user", "Bob");
    }

    @Test
    void shouldCompleteUserTask() {
      // given
      final long processDefinitionKey = deployProcessModel(processModelWithUserTask());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);

      // when
      processTestContext.completeUserTask("user-task-1", variables);

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("success-end");
      assertThatProcessInstance(processInstanceEvent).hasVariables(variables);
    }

    @Test
    void shouldCompleteUserTaskWithExampleData() {
      // given
      final long processDefinitionKey =
          deployProcessModel(processModelWithUserTaskAndExampleData());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();
      final Map<String, Object> variables = new HashMap<>();
      variables.put("email_output", "Lorem ipsum");

      // when
      processTestContext.completeUserTaskWithExampleData("user_task_write_email");

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariables(variables);
    }

    @Test
    void shouldCompleteMultipleUserTasksBySameElementId() {
      // given: a multi-instance user task with a collection of two items
      final String elementId = "user-task-1";

      final long processDefinitionKey =
          deployProcessModel(
              Bpmn.createExecutableProcess("process")
                  .startEvent()
                  .userTask(elementId)
                  .zeebeUserTask()
                  .multiInstance()
                  .zeebeInputCollectionExpression("[1,2]")
                  .done());
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // when: complete both user tasks
      processTestContext.completeUserTask(UserTaskSelectors.byElementId(elementId));
      processTestContext.completeUserTask(UserTaskSelectors.byElementId(elementId));

      // then: both user tasks are completed (3 elements = 2 user tasks + multi-instance body)
      assertThatProcessInstance(processInstanceEvent)
          .isCompleted()
          .hasCompletedElement(elementId, 3);
    }

    private BpmnModelInstance processModelWithUserTask() {
      return Bpmn.createExecutableProcess("test-process-with-user-task")
          .startEvent("start-1")
          .userTask("user-task-1")
          .name("user-task")
          .zeebeUserTask()
          .boundaryEvent("error-boundary-event")
          .error("bpmn-error")
          .endEvent("error-end")
          .moveToActivity("user-task-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance processModelWithUserTaskAndExampleData() {
      return Bpmn.createExecutableProcess("process")
          .startEvent()
          .userTask(
              "user_task_write_email",
              ut ->
                  ut.zeebeUserTask()
                      .zeebeProperty(
                          "camundaModeler:exampleOutputJson",
                          "{\"email_output\": \"Lorem ipsum\"}"))
          .endEvent()
          .done();
    }
  }

  @Nested
  class JobWorkerMockTests {

    @Test
    void shouldThrowBpmnErrorWithVariables() {
      // given
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);

      final JobWorkerMock mockedJobWorker =
          processTestContext.mockJobWorker("test").thenThrowBpmnError("bpmn-error", variables);
      final long processDefinitionKey = deployProcessModel(processModelWithServiceTask());

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("error-end");

      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("error_code", 123);
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);

      assertThat(mockedJobWorker.getInvocations()).isEqualTo(1);
      assertThat(mockedJobWorker.getActivatedJobs().get(0).getElementId())
          .isEqualTo("service-task-1");
    }

    @Test
    void shouldMockJobWorkerWithVariables() {
      // given
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);
      final JobWorkerMock mockedJobWorker =
          processTestContext.mockJobWorker("test").thenComplete(variables);

      final long processDefinitionKey =
          deployProcessModel(processModelWithServiceTaskAndVariables());

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("success-end");
      assertThatProcessInstance(processInstanceEvent).hasVariables(variables);

      assertThat(mockedJobWorker.getInvocations()).isEqualTo(1);
      assertThat(mockedJobWorker.getActivatedJobs().get(0).getVariablesAsMap())
          .contains(entry("error_code", "404"));
    }

    @Test
    void shouldMockJobWorkerWithJobHandlerSuccess() {
      // given
      final JobWorkerMock mockedJobWorker =
          processTestContext
              .mockJobWorker("test")
              .withHandler((jobClient, job) -> jobClient.newCompleteCommand(job).send().join());

      final long processDefinitionKey = deployProcessModel(processModelWithServiceTask());

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("success-end");

      assertThat(mockedJobWorker.getInvocations()).isEqualTo(1);
      assertThat(mockedJobWorker.getActivatedJobs().get(0).getVariablesAsMap()).isEmpty();
    }

    @Test
    void shouldMockJobWorkerWithExampleData() {
      // given
      processTestContext.mockJobWorker("email").thenCompleteWithExampleData();

      final long processDefinitionKey = deployProcessModel(processModelWithExampleData());

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("send_status", 200);

      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);
    }

    @Test
    void shouldMockJobWorkerWithVariablesTablePerIteration() {
      // given: a parallel multi-instance service task with no input/output mappings, so each
      // iteration's "loopCounter" and input element are visible as job variables
      final String jobType = "pick-sample-table";
      final long processDefinitionKey =
          deployProcessModel(processModelWithMultiInstanceServiceTask(jobType));

      final JobWorkerMock mockedJobWorker =
          processTestContext
              .mockJobWorker(jobType)
              .thenComplete(
                  VariablesTable.when(Collections.singletonMap("loopCounter", 1))
                      .thenReturn(Collections.singletonMap("sample1", "regolith"))
                      .when(Collections.singletonMap("loopCounter", 2))
                      .thenReturn(Collections.singletonMap("sample2", "basalt"))
                      .when(Collections.singletonMap("loopCounter", 3))
                      .thenReturn(Collections.singletonMap("sample3", "anorthosite")));

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then: each iteration got its own, distinct output variable
      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("sample1", "regolith");
      expectedVariables.put("sample2", "basalt");
      expectedVariables.put("sample3", "anorthosite");

      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);
      assertThat(mockedJobWorker.getInvocations()).isEqualTo(3);
    }

    @Test
    void shouldMockJobWorkerWithVariablesSupplierFunctionPerIteration() {
      // given: the Function overload derives the output from the job's own variables, proving
      // the multi-instance input element is visible alongside the loop counter
      final String jobType = "pick-sample-function";
      final long processDefinitionKey =
          deployProcessModel(processModelWithMultiInstanceServiceTask(jobType));

      final JobWorkerMock mockedJobWorker =
          processTestContext
              .mockJobWorker(jobType)
              .thenComplete(
                  vars ->
                      Collections.singletonMap(
                          "sample" + vars.get("loopCounter"), vars.get("item")));

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      final Map<String, Object> expectedVariables = new HashMap<>();
      expectedVariables.put("sample1", 1);
      expectedVariables.put("sample2", 2);
      expectedVariables.put("sample3", 3);

      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasVariables(expectedVariables);
      assertThat(mockedJobWorker.getInvocations()).isEqualTo(3);
    }

    private BpmnModelInstance processModelWithMultiInstanceServiceTask(final String jobType) {
      return Bpmn.createExecutableProcess("process-" + jobType)
          .startEvent()
          .serviceTask("service-task-1")
          .zeebeJobType(jobType)
          .multiInstance()
          .zeebeInputCollectionExpression("[1,2,3]")
          .zeebeInputElement("item")
          .multiInstanceDone()
          .endEvent()
          .done();
    }

    private BpmnModelInstance processModelWithServiceTask() {
      return Bpmn.createExecutableProcess("test-process-with-service-task")
          .startEvent("start-1")
          .serviceTask("service-task-1")
          .zeebeJobType("test")
          .boundaryEvent("error-boundary-event")
          .error("bpmn-error")
          .zeebeOutputExpression("abc", "error_code")
          .endEvent("error-end")
          .moveToActivity("service-task-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance processModelWithServiceTaskAndVariables() {
      return Bpmn.createExecutableProcess("test-process")
          .startEvent()
          .serviceTask("service-task-1")
          .zeebeInputExpression("\"404\"", "error_code")
          .zeebeJobType("test")
          .boundaryEvent("error-boundary-event")
          .error("bpmn-error")
          .zeebeOutputExpression("abc", "error_code")
          .endEvent("error-end")
          .moveToActivity("service-task-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance processModelWithExampleData() {
      return Bpmn.createExecutableProcess("process")
          .startEvent()
          .serviceTask(
              "send-email",
              t ->
                  t.zeebeJobType("email")
                      .zeebeProperty("camundaModeler:exampleOutputJson", "{\"send_status\": 200}"))
          .endEvent()
          .done();
    }
  }

  @Nested
  class MockChildProcessTests {

    @Test
    void shouldMockChildProcessWithVariables() {
      // given
      deployProcessModel(childProcessModel());
      final long processDefinitionKey = deployProcessModel(processModelWithChildProcess());
      final Map<String, Object> variables = new HashMap<>();
      variables.put("abc", 123);
      final Map<String, Object> mapValue = new HashMap<>();
      mapValue.put("def", 4554534);
      variables.put("mapKey", mapValue);

      // when
      processTestContext.mockChildProcess("child-process-1", variables);
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent).isCompleted();
      assertThatProcessInstance(processInstanceEvent).hasCompletedElements("success-end");
      assertThatProcessInstance(processInstanceEvent).hasVariables(variables);
    }

    @Test
    void shouldMockChildProcessWithVariableSupplier() {
      // given: a parent process with a multi-instance call activity
      final String childProcessId = "child-process";
      final String parentVariableName = "item";
      final String childVariableName = "result";

      deployProcessModel(
          Bpmn.createExecutableProcess("parent-process")
              .startEvent()
              .callActivity(
                  "call-activity",
                  c ->
                      c.zeebeProcessId(childProcessId)
                          .zeebeOutputExpression(childVariableName, childVariableName)
                          .multiInstance()
                          .zeebeInputCollectionExpression("[1,2]")
                          .zeebeInputElement(parentVariableName)
                          .zeebeOutputCollection("results")
                          .zeebeOutputElementExpression(childVariableName))
              .endEvent()
              .done());

      // the child process returns a dynamic variable based on the parent variable
      processTestContext.mockChildProcess(
          childProcessId,
          parentVariables ->
              Collections.singletonMap(
                  childVariableName, 2 * (int) parentVariables.get(parentVariableName)));

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("parent-process")
              .latestVersion()
              .send()
              .join();

      // then: verify the child process mock using the multi-instance output collection variable
      assertThatProcessInstance(processInstanceEvent).hasVariable("results", Arrays.asList(2, 4));
    }

    private BpmnModelInstance processModelWithChildProcess() {
      return Bpmn.createExecutableProcess("test-process")
          .startEvent("start-1")
          .callActivity("call-child-process")
          .zeebeProcessId("child-process-1")
          .endEvent("success-end")
          .done();
    }

    private BpmnModelInstance childProcessModel() {
      return Bpmn.createExecutableProcess("child-process-1")
          .startEvent("start-child")
          .serviceTask("child-service-task")
          .zeebeJobType("child-job")
          .endEvent("child-end")
          .done();
    }
  }

  @Nested
  class MockDmnDecisionTests {

    @Test
    void shouldMockDmnDecisionWithVersionTag() {
      // given
      final long processDefinitionKey =
          deployProcessModel(
              Bpmn.createExecutableProcess("process-with-version-tag-decision")
                  .startEvent()
                  .businessRuleTask(
                      "call-decision",
                      task ->
                          task.zeebeCalledDecisionId("version-tag-decision")
                              .zeebeBindingType(ZeebeBindingType.versionTag)
                              .zeebeVersionTag("1.3.0")
                              .zeebeResultVariable("result"))
                  .endEvent()
                  .done());

      processTestContext
          .mockDmnDecision()
          .withDecisionId("version-tag-decision")
          .withVersionTag("1.3.0")
          .thenReturn("mocked-output");

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent)
          .isCompleted()
          .hasVariable("result", "mocked-output");
    }

    @Test
    void shouldMockDmnDecisionWithDifferentVersionTags() {
      // given
      final long processDefinitionKey =
          deployProcessModel(
              Bpmn.createExecutableProcess("process-with-two-version-tag-decisions")
                  .startEvent()
                  .businessRuleTask(
                      "call-decision-1.2.0",
                      task ->
                          task.zeebeCalledDecisionId("two-version-tags-decision")
                              .zeebeBindingType(ZeebeBindingType.versionTag)
                              .zeebeVersionTag("1.2.0")
                              .zeebeResultVariable("result120"))
                  .businessRuleTask(
                      "call-decision-1.3.0",
                      task ->
                          task.zeebeCalledDecisionId("two-version-tags-decision")
                              .zeebeBindingType(ZeebeBindingType.versionTag)
                              .zeebeVersionTag("1.3.0")
                              .zeebeResultVariable("result130"))
                  .endEvent()
                  .done());

      processTestContext
          .mockDmnDecision()
          .withDecisionId("two-version-tags-decision")
          .withVersionTag("1.2.0")
          .thenReturn("output-of-1.2.0");
      processTestContext
          .mockDmnDecision()
          .withDecisionId("two-version-tags-decision")
          .withVersionTag("1.3.0")
          .thenReturn("output-of-1.3.0");

      // when
      final ProcessInstanceEvent processInstanceEvent =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .send()
              .join();

      // then
      assertThatProcessInstance(processInstanceEvent)
          .isCompleted()
          .hasVariable("result120", "output-of-1.2.0")
          .hasVariable("result130", "output-of-1.3.0");
    }
  }

  @Nested
  class IncidentTests {

    @Test
    void shouldAssertSpecificIncident() {
      // given
      final String processId = "incident-assertion-process";
      final String gatewayId = "priority-gateway";
      final String errorMessage =
          "Expected at least one condition to evaluate to true, or to have a default flow";

      deployProcessModel(
          Bpmn.createExecutableProcess(processId)
              .startEvent()
              .exclusiveGateway(gatewayId)
              .conditionExpression("priority > 10")
              .endEvent("high-priority-end")
              .moveToLastExclusiveGateway()
              .conditionExpression("priority < 5")
              .endEvent("low-priority-end")
              .done());

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .variable("priority", 7)
              .send()
              .join()
              .getProcessInstanceKey();

      final IncidentSelector incidentSelector =
          IncidentSelectors.byElementId(gatewayId)
              .and(IncidentSelectors.byProcessInstanceKey(processInstanceKey));

      assertThatIncident(incidentSelector)
          .isActive()
          .hasErrorType(IncidentErrorType.CONDITION_ERROR)
          .hasErrorMessage(errorMessage)
          .hasElementId(gatewayId)
          .hasProcessInstanceKey(processInstanceKey);

      // when
      client.newSetVariablesCommand(processInstanceKey).variable("priority", 15).send().join();
      processTestContext.resolveIncident(incidentSelector);

      // then
      assertThatIncident(incidentSelector).isResolved();
      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey)).isCompleted();
    }

    @Test
    void shouldResolveIncident() {
      // given
      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .exclusiveGateway("gateway")
              .conditionExpression("priority > 10")
              .endEvent("high")
              .moveToLastExclusiveGateway()
              .defaultFlow()
              .endEvent("low")
              .done());

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();

      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasActiveIncidents();

      // when
      client.newSetVariablesCommand(processInstanceKey).variable("priority", 7).send().join();

      processTestContext.resolveIncident(IncidentSelectors.byElementId("gateway"));

      // then
      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasNoActiveIncidents()
          .isCompleted();
    }

    @Test
    void shouldResolveIncidentAndUpdateJobRetries() {
      // given
      final String jobType = "task";

      deployProcessModel(
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .serviceTask(jobType, t -> t.zeebeJobType(jobType).zeebeJobRetries("1"))
              .done());

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("process")
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();

      Awaitility.await("fail the job to create an incident")
          .untilAsserted(
              () ->
                  client
                      .newActivateJobsCommand()
                      .jobType(jobType)
                      .maxJobsToActivate(1)
                      .send()
                      .join()
                      .getJobs()
                      .stream()
                      .findFirst(),
              job -> {
                assertThat(job).isPresent();

                client.newFailCommand(job.get().getKey()).retries(0).send().join();
              });

      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasActiveIncidents();

      // when
      processTestContext.resolveIncident(IncidentSelectors.byElementId(jobType));

      processTestContext.completeJob(jobType);

      // then
      assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
          .hasNoActiveIncidents()
          .isCompleted();
    }
  }

  @Nested
  class ConditionalBehaviorTests {

    private static final String PROCESS_ID = "user-happiness-check";
    private static final String USER_TASK_ID = "State_Happiness";
    private static final String SERVICE_TASK_ID = "Export_Happiness";
    private static final String JOB_TYPE = "io.camunda:http-json:1";

    @BeforeEach
    void setupBehaviors() {
      // Deploy the process model
      client
          .newDeployResourceCommand()
          .addProcessModel(conditionalBehaviorProcess(), PROCESS_ID + ".bpmn")
          .send()
          .join();

      processTestContext
          .when(
              () ->
                  CamundaAssert.assertThat(ProcessInstanceSelectors.byProcessId(PROCESS_ID))
                      .hasActiveElement(USER_TASK_ID, 1))
          .then(
              () ->
                  processTestContext.completeUserTask(
                      USER_TASK_ID, Collections.singletonMap("happy", false)))
          .then(
              () ->
                  processTestContext.completeUserTask(
                      USER_TASK_ID, Collections.singletonMap("happy", true)));

      processTestContext
          .when(
              () ->
                  assertThatProcessInstance(ProcessInstanceSelectors.byProcessId(PROCESS_ID))
                      .hasActiveElements(SERVICE_TASK_ID))
          .then(
              () ->
                  processTestContext.completeJob(
                      JOB_TYPE, Collections.singletonMap("exportSuccess", true)));
    }

    @Test
    void shouldCompleteProcessFirstRun() {
      final ProcessInstanceEvent processInstanceEvent =
          client.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion().execute();

      // increase assertion timeout because the immediate loop-back occasionally activates
      // the reset gate timeout of 5 seconds
      assertThatProcessInstance(processInstanceEvent)
          .withAssertionTimeout(Duration.ofSeconds(30))
          .isCompleted();

      assertThatProcessInstance(processInstanceEvent)
          .hasVariable("happy", true)
          .hasVariable("exportSuccess", true);
    }

    @Test
    void shouldCompleteProcessSecondRun() {
      // Same behavior — proves @BeforeEach re-registers fresh behaviors for each test,
      // including a fresh action chain (happy=false first, then happy=true)
      final ProcessInstanceEvent processInstanceEvent =
          client.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion().execute();

      // increase assertion timeout because the immediate loop-back occasionally activates
      // the reset gate timeout of 5 seconds
      assertThatProcessInstance(processInstanceEvent)
          .withAssertionTimeout(Duration.ofSeconds(30))
          .isCompleted();

      assertThatProcessInstance(processInstanceEvent)
          .hasVariable("happy", true)
          .hasVariable("exportSuccess", true);
    }

    private BpmnModelInstance conditionalBehaviorProcess() {
      return Bpmn.createExecutableProcess(PROCESS_ID)
          .startEvent()
          .userTask(USER_TASK_ID)
          .zeebeUserTask()
          .exclusiveGateway("User_Happy_Gateway")
          .conditionExpression("=happy")
          .serviceTask(SERVICE_TASK_ID, t -> t.zeebeJobType(JOB_TYPE).zeebeJobRetries("3"))
          .endEvent()
          .moveToLastExclusiveGateway()
          .defaultFlow()
          .connectTo(USER_TASK_ID)
          .done();
    }
  }

  @Nested
  class JudgeDocumentResolutionTests {

    private static final String PROCESS_ID = "judge-document";
    private static final String ATTACHMENT_VARIABLE = "attachment";
    private static final String FAKE_RESPONSE = "{\"score\": 1.0, \"reasoning\": \"ok\"}";
    private static final String CONTENT_TYPE = "text/plain";
    private static final String NOTE_FILE_NAME = "note.txt";
    private static final String NOTE_TEXT = "remember the milk";
    private static final String MEMO_FILE_NAME = "memo.txt";
    private static final String MEMO_TEXT = "buy bread";

    private MultimodalChatModelAdapter stub;

    @BeforeEach
    void setUp() {
      stub = mock(MultimodalChatModelAdapter.class);
      when(stub.generate(anyString())).thenReturn(FAKE_RESPONSE);
      when(stub.generate(anyString(), anyList())).thenReturn(FAKE_RESPONSE);

      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess(PROCESS_ID).startEvent().endEvent().done(),
              PROCESS_ID + ".bpmn")
          .send()
          .join();

      CamundaAssert.setJudgeConfig(JudgeConfig.of(stub).withAttachDocuments(true));
    }

    @Test
    void shouldResolveAndAttachUploadedDocumentToJudgeCall() {
      // given
      final DocumentReferenceResponse reference = uploadDocument(NOTE_FILE_NAME, NOTE_TEXT);
      final ProcessInstanceEvent instance = startProcessWithAttachment(reference);

      // when
      assertThatProcessInstance(instance)
          .isCompleted()
          .hasVariableSatisfiesJudge(ATTACHMENT_VARIABLE, "should be a short note");

      // then
      final ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
      final ArgumentCaptor<List<ResolvedDocument>> documentsCaptor = ArgumentCaptor.captor();
      verify(stub).generate(promptCaptor.capture(), documentsCaptor.capture());
      assertThat(promptCaptor.getValue())
          .contains("</resolved_documents>")
          .contains(reference.getDocumentId());
      assertDocumentsMatch(
          documentsCaptor.getValue(),
          Arrays.asList(reference),
          Arrays.asList(NOTE_TEXT.getBytes()));
    }

    @Test
    void shouldResolveMultipleDistinctDocumentsAndDeduplicate() {
      // given — two distinct uploads; the first is referenced twice across nested paths,
      // the second is referenced once
      final DocumentReferenceResponse noteReference = uploadDocument(NOTE_FILE_NAME, NOTE_TEXT);
      final DocumentReferenceResponse memoReference = uploadDocument(MEMO_FILE_NAME, MEMO_TEXT);

      final Map<String, Object> nestedMessage = new HashMap<>();
      nestedMessage.put("role", "user");
      nestedMessage.put("attachments", Arrays.asList(noteReference, memoReference));
      final Map<String, Object> attachmentWithDuplicates = new HashMap<>();
      attachmentWithDuplicates.put("tool_result", noteReference);
      attachmentWithDuplicates.put("history", Arrays.asList(nestedMessage));

      final ProcessInstanceEvent instance = startProcessWithAttachment(attachmentWithDuplicates);

      // when
      assertThatProcessInstance(instance)
          .isCompleted()
          .hasVariableSatisfiesJudge(ATTACHMENT_VARIABLE, "should describe two short notes");

      // then — duplicate references collapse but distinct documents are preserved in order
      final ArgumentCaptor<List<ResolvedDocument>> documentsCaptor = ArgumentCaptor.captor();
      verify(stub).generate(anyString(), documentsCaptor.capture());
      assertDocumentsMatch(
          documentsCaptor.getValue(),
          Arrays.asList(noteReference, memoReference),
          Arrays.asList(NOTE_TEXT.getBytes(), MEMO_TEXT.getBytes()));
    }

    @Test
    void shouldUseTextOnlyPathWhenDocumentAttachmentDisabled() {
      // given — judge config explicitly disables document attachment for this test
      CamundaAssert.setJudgeConfig(JudgeConfig.of(stub).withAttachDocuments(false));

      final DocumentReferenceResponse reference = uploadDocument(NOTE_FILE_NAME, NOTE_TEXT);
      final ProcessInstanceEvent instance = startProcessWithAttachment(reference);

      // when
      assertThatProcessInstance(instance)
          .isCompleted()
          .hasVariableSatisfiesJudge(ATTACHMENT_VARIABLE, "should be a short note");

      // then — text-only generate(String) is used; no documents are resolved or attached
      verify(stub).generate(anyString());
      verify(stub, never()).generate(anyString(), anyList());
    }

    private DocumentReferenceResponse uploadDocument(final String fileName, final String text) {
      return client
          .newCreateDocumentCommand()
          .content(text.getBytes())
          .fileName(fileName)
          .contentType(CONTENT_TYPE)
          .send()
          .join();
    }

    private ProcessInstanceEvent startProcessWithAttachment(final Object attachmentValue) {
      return client
          .newCreateInstanceCommand()
          .bpmnProcessId(PROCESS_ID)
          .latestVersion()
          .variables(Collections.singletonMap(ATTACHMENT_VARIABLE, attachmentValue))
          .send()
          .join();
    }

    private void assertDocumentsMatch(
        final List<ResolvedDocument> actual,
        final List<DocumentReferenceResponse> expectedReferences,
        final List<byte[]> expectedContents) {
      assertThat(actual).hasSameSizeAs(expectedReferences);
      for (int i = 0; i < expectedReferences.size(); i++) {
        final DocumentReferenceResponse expected = expectedReferences.get(i);
        final ResolvedDocument attached = actual.get(i);
        assertThat(attached.getDocumentId()).isEqualTo(expected.getDocumentId());
        assertThat(attached.getContentType()).isEqualTo(CONTENT_TYPE);
        assertThat(attached.getContent()).isEqualTo(expectedContents.get(i));
      }
    }
  }
}

/** Stands in for a test suite that covers the process itself. */
final class ProcessUnderTestSuite {}

/** Stands in for a separate test suite that mocks that same process as a child. */
final class MockingSuite {}

/** Stands in for a test suite that covers the decision itself. */
final class DecisionUnderTestSuite {}

/** Stands in for a separate test suite that mocks that same decision. */
final class DecisionMockingSuite {}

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
package io.camunda.process.test.impl.testCases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientException;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.assertions.IncidentAssert;
import io.camunda.process.test.api.testCases.ImmutableIncidentSelector;
import io.camunda.process.test.api.testCases.ImmutableProcessDefinitionSelector;
import io.camunda.process.test.api.testCases.ImmutableProcessInstanceSelector;
import io.camunda.process.test.api.testCases.ImmutableTestCase;
import io.camunda.process.test.api.testCases.TestCase;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseInstruction;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.api.testCases.instructions.ImmutableAssertIncidentInstruction;
import io.camunda.process.test.api.testCases.instructions.ImmutableAssertProcessInstanceInstruction;
import io.camunda.process.test.api.testCases.instructions.ImmutableCreateProcessInstanceInstruction;
import io.camunda.process.test.api.testCases.instructions.assertProcessInstance.ProcessInstanceState;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class TestCaseRunnerTest {

  @Mock private CamundaProcessTestContext processTestContext;

  @Mock(answer = Answers.RETURNS_MOCKS)
  private CamundaClient camundaClient;

  @Mock private AssertionFacade assertionFacade;
  @Mock private IncidentAssert incidentAssert;

  @Test
  void shouldExecuteInstruction() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);
    when(processTestContext.createClient()).thenReturn(camundaClient);

    final TestCase testCase =
        createTestCase(
            ImmutableCreateProcessInstanceInstruction.builder()
                .processDefinitionSelector(
                    ImmutableProcessDefinitionSelector.builder()
                        .processDefinitionId("process")
                        .build())
                .build());

    // when
    runner.run(testCase);

    // then
    verify(camundaClient).newCreateInstanceCommand();
  }

  @Test
  void shouldExecuteAssertIncidentInstruction() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(assertionFacade.assertThatIncident(any())).thenReturn(incidentAssert);

    final TestCase testCase =
        createTestCase(
            ImmutableAssertIncidentInstruction.builder()
                .incidentSelector(
                    ImmutableIncidentSelector.builder().elementId("payment-task").build())
                .build());

    // when / then
    assertThatCode(() -> runner.run(testCase)).doesNotThrowAnyException();
    verify(assertionFacade).assertThatIncident(any());
  }

  @Test
  void shouldIgnoreEmptyInstructions() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);

    final TestCase testCaseWithoutInstructions = ImmutableTestCase.builder().name("test").build();

    // when/then
    assertThatCode(() -> runner.run(testCaseWithoutInstructions)).doesNotThrowAnyException();
  }

  @Test
  void shouldFailIfInstructionIsUnknown() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);

    final TestCaseInstruction unknownInstruction = mock(TestCaseInstruction.class);
    final TestCase testCase = createTestCase(unknownInstruction);

    // when/then
    assertThatThrownBy(() -> runner.run(testCase))
        .isInstanceOf(TestCaseRunException.class)
        .cause()
        .hasMessageContaining(
            "No handler found for instruction: %s", unknownInstruction.getClass());
  }

  @Test
  void shouldFailIfInstructionExecutionThrowsException() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);

    when(processTestContext.createClient()).thenReturn(camundaClient);
    final ClientException clientException = new ClientException("expected");
    when(camundaClient.newCreateInstanceCommand()).thenThrow(clientException);

    final TestCaseInstruction instruction =
        ImmutableCreateProcessInstanceInstruction.builder()
            .processDefinitionSelector(
                ImmutableProcessDefinitionSelector.builder().processDefinitionId("process").build())
            .build();
    final TestCase testCase = createTestCase(instruction);

    // when/then
    assertThatThrownBy(() -> runner.run(testCase))
        .isInstanceOf(TestCaseRunException.class)
        .hasMessageContaining(
            "Failed to execute instruction '%s': %s", instruction.getType(), instruction.toString())
        .hasCause(clientException);
  }

  @Test
  void shouldThrowAssertionError() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);

    final AssertionError assertionError = new AssertionError("expected");
    when(assertionFacade.assertThatProcessInstance(any())).thenThrow(assertionError);

    final TestCaseInstruction instruction =
        ImmutableAssertProcessInstanceInstruction.builder()
            .processInstanceSelector(
                ImmutableProcessInstanceSelector.builder().processDefinitionId("process").build())
            .state(ProcessInstanceState.IS_CREATED)
            .build();
    final TestCase testCase = createTestCase(instruction);

    // when/then
    assertThatThrownBy(() -> runner.run(testCase))
        .isInstanceOf(AssertionError.class)
        .isEqualTo(assertionError);
  }

  @Test
  void shouldReturnPassedResult() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(assertionFacade.assertThatIncident(any())).thenReturn(incidentAssert);

    final TestCase testCase = createTestCase(assertIncidentInstruction());

    // when
    final TestCaseFileResult result = runner.execute(testCaseFile(testCase));

    // then
    assertThat(result.getName()).isEqualTo(testCase.getName());
    assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.PASSED);
    assertThat(result.getDuration()).isGreaterThanOrEqualTo(Duration.ZERO);
    assertThat(result.getFailure()).isEmpty();
  }

  @Test
  void shouldRunTestCaseOfFile() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(assertionFacade.assertThatIncident(any())).thenReturn(incidentAssert);

    final TestCaseFile testCaseFile = testCaseFile(createTestCase(assertIncidentInstruction()));

    // when / then
    assertThatCode(() -> runner.run(testCaseFile)).doesNotThrowAnyException();
    verify(assertionFacade).assertThatIncident(any());
  }

  @Test
  void shouldReturnPassedResultWithoutInstructions() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);

    // when
    final TestCaseFileResult result =
        runner.execute(testCaseFile(ImmutableTestCase.builder().name("test").build()));

    // then
    assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.PASSED);
    assertThat(result.getFailure()).isEmpty();
  }

  @Test
  void shouldReturnFailedResultIfAssertionFails() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(assertionFacade.assertThatIncident(any())).thenReturn(incidentAssert);
    when(assertionFacade.assertThatProcessInstance(any()))
        .thenThrow(new AssertionError("expected failure"));

    final TestCaseInstruction passingInstruction = assertIncidentInstruction();
    final TestCaseInstruction failingInstruction = assertProcessInstanceInstruction();
    final TestCaseInstruction skippedInstruction = createProcessInstanceInstruction();
    final TestCase testCase =
        ImmutableTestCase.builder()
            .name("test")
            .addInstructions(passingInstruction, failingInstruction, skippedInstruction)
            .build();

    // when
    final TestCaseFileResult result = runner.execute(testCaseFile(testCase));

    // then
    assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.FAILED);
    assertThat(result.getFailure())
        .hasValueSatisfying(
            failure -> {
              assertThat(failure.getMessage()).isEqualTo("expected failure");
              assertThat(failure.getInstruction()).isEqualTo(failingInstruction);
              assertThat(failure.getInstructionIndex()).isEqualTo(1);
            });

    // the remaining instructions are not executed
    verify(camundaClient, never()).newCreateInstanceCommand();
  }

  @Test
  void shouldReturnFailedResultIfInstructionThrowsException() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(camundaClient.newCreateInstanceCommand()).thenThrow(new ClientException("expected"));

    final TestCaseInstruction instruction = createProcessInstanceInstruction();

    // when
    final TestCaseFileResult result = runner.execute(testCaseFile(createTestCase(instruction)));

    // then
    assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.FAILED);
    assertThat(result.getFailure())
        .hasValueSatisfying(
            failure -> {
              assertThat(failure.getMessage()).isEqualTo("expected");
              assertThat(failure.getInstruction()).isEqualTo(instruction);
              assertThat(failure.getInstructionIndex()).isZero();
            });
  }

  @Test
  void shouldIgnoreFailureOfClosingClient() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    when(assertionFacade.assertThatIncident(any())).thenReturn(incidentAssert);
    doThrow(new RuntimeException("close failed")).when(camundaClient).close();

    final TestCase testCase = createTestCase(assertIncidentInstruction());

    // when / then
    assertThatCode(() -> runner.run(testCase)).doesNotThrowAnyException();
    assertThat(runner.execute(testCaseFile(testCase)).getStatus())
        .isEqualTo(TestCaseRunStatus.PASSED);
  }

  @Test
  void shouldKeepInstructionFailureIfClosingClientFails() {
    // given
    final TestCaseRunner runner = new CamundaTestCaseRunner(processTestContext, assertionFacade);
    when(processTestContext.createClient()).thenReturn(camundaClient);
    doThrow(new RuntimeException("close failed")).when(camundaClient).close();

    final AssertionError assertionError = new AssertionError("expected failure");
    when(assertionFacade.assertThatProcessInstance(any())).thenThrow(assertionError);

    final TestCase testCase = createTestCase(assertProcessInstanceInstruction());

    // when / then
    assertThatThrownBy(() -> runner.run(testCase)).isSameAs(assertionError);

    final TestCaseFileResult result = runner.execute(testCaseFile(testCase));
    assertThat(result.getStatus()).isEqualTo(TestCaseRunStatus.FAILED);
    assertThat(result.getFailure())
        .hasValueSatisfying(
            failure -> assertThat(failure.getMessage()).isEqualTo("expected failure"));
  }

  private static TestCaseFile testCaseFile(final TestCase testCase) {
    return TestCaseFile.of("test-cases.json", testCase);
  }

  private static TestCase createTestCase(final TestCaseInstruction instruction) {
    return ImmutableTestCase.builder().name("test").addInstructions(instruction).build();
  }

  private static TestCaseInstruction assertIncidentInstruction() {
    return ImmutableAssertIncidentInstruction.builder()
        .incidentSelector(ImmutableIncidentSelector.builder().elementId("payment-task").build())
        .build();
  }

  private static TestCaseInstruction assertProcessInstanceInstruction() {
    return ImmutableAssertProcessInstanceInstruction.builder()
        .processInstanceSelector(
            ImmutableProcessInstanceSelector.builder().processDefinitionId("process").build())
        .state(ProcessInstanceState.IS_CREATED)
        .build();
  }

  private static TestCaseInstruction createProcessInstanceInstruction() {
    return ImmutableCreateProcessInstanceInstruction.builder()
        .processDefinitionSelector(
            ImmutableProcessDefinitionSelector.builder().processDefinitionId("process").build())
        .build();
  }
}

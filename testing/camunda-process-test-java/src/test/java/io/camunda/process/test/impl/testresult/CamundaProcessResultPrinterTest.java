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
package io.camunda.process.test.impl.testresult;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.api.testresult.ImmutableElementInstanceResult;
import io.camunda.process.test.api.testresult.ImmutableIncidentResult;
import io.camunda.process.test.api.testresult.ImmutableMessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ImmutableProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ImmutableProcessTestResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

public class CamundaProcessResultPrinterTest {

  @Test
  void shouldPrintEmptyResult() {
    // given
    final ProcessTestResult emptyTestResult = ImmutableProcessTestResult.builder().build();

    // when
    final String output = print(emptyTestResult);

    // then
    assertThat(output)
        .isEqualTo(
            "Process test results:\n"
                + "=====================\n"
                + "\n\n"
                + "=====================\n");
  }

  @Test
  void shouldPrintProcessInstances() {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(newProcessInstance(1L, "process-a").build())
            .addProcessInstanceTestResults(
                newProcessInstance(2L, "process-b").state(ProcessInstanceState.COMPLETED).build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    assertThat(output)
        .isEqualTo(
            "Process test results:\n"
                + "=====================\n"
                + "\n"
                + "Process instance: 1 [process-id: 'process-a', state: active]\n"
                + "\n"
                + "Active elements:\n"
                + "<None>\n"
                + "\n"
                + "Variables:\n"
                + "<None>\n"
                + "\n"
                + "Active incidents:\n"
                + "<None>\n"
                + "\n"
                + "Active message subscriptions:\n"
                + "<None>\n"
                + "---------------------\n"
                + "\n"
                + "Process instance: 2 [process-id: 'process-b', state: completed]\n"
                + "\n"
                + "Active elements:\n"
                + "<None>\n"
                + "\n"
                + "Variables:\n"
                + "<None>\n"
                + "\n"
                + "Active incidents:\n"
                + "<None>\n"
                + "\n"
                + "Active message subscriptions:\n"
                + "<None>\n"
                + "=====================\n");
  }

  @Test
  void shouldPrintProcessInstanceVariables() {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a").putVariables("var-1", "1").build())
            .addProcessInstanceTestResults(
                newProcessInstance(2L, "process-b").putVariables("var-2", "\"two\"").build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    assertThat(output)
        .containsSubsequence(
            "Process instance: 1 [process-id: 'process-a', state: active]\n",
            "Variables:\n",
            "- 'var-1': 1\n",
            "Process instance: 2 [process-id: 'process-b', state: active]\n",
            "Variables:\n",
            "- 'var-2': \"two\"\n");
  }

  @Test
  void shouldPrintActiveIncidents() {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a")
                    .addActiveIncidents(
                        newIncident("task-a", IncidentErrorType.JOB_NO_RETRIES, "No retries left."),
                        newIncident(
                            "task-b",
                            IncidentErrorType.EXTRACT_VALUE_ERROR,
                            "Failed to evaluate expression."))
                    .build())
            .addProcessInstanceTestResults(
                newProcessInstance(2L, "process-b")
                    .addActiveIncidents(
                        newIncident(
                            "task-c",
                            IncidentErrorType.UNHANDLED_ERROR_EVENT,
                            "No error catch event found."))
                    .build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    assertThat(output)
        .containsSubsequence(
            "Process instance: 1 [process-id: 'process-a', state: active]\n",
            "Active incidents:\n",
            "- 'task-a' [type: JOB_NO_RETRIES] \"No retries left.\"\n",
            "- 'task-b' [type: EXTRACT_VALUE_ERROR] \"Failed to evaluate expression.\"\n",
            "Process instance: 2 [process-id: 'process-b', state: active]\n",
            "Active incidents:\n",
            "- 'task-c' [type: UNHANDLED_ERROR_EVENT] \"No error catch event found.\"\n");
  }

  @Test
  void shouldPrintActiveElementInstances() {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a")
                    .addActiveElementInstances(
                        newElementInstance("A", "element_A"), newElementInstance("B", "element_B"))
                    .build())
            .addProcessInstanceTestResults(
                newProcessInstance(2L, "process-b")
                    .addActiveElementInstances(
                        newElementInstance("C", "element_C"), newElementInstance("D", null))
                    .build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    assertThat(output)
        .containsSubsequence(
            "Process instance: 1 [process-id: 'process-a', state: active]\n",
            "Active elements:\n",
            "- 'A' [name: 'element_A']\n",
            "- 'B' [name: 'element_B']\n",
            "Process instance: 2 [process-id: 'process-b', state: active]\n",
            "Active elements:\n",
            "- 'C' [name: 'element_C']\n",
            "- 'D' [name: '']\n");
  }

  @Test
  void shouldPrintActiveMessageSubscriptions() {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a")
                    .addActiveMessageSubscriptions(
                        newMessageSubscription("task-a", "message-a", "key-a"),
                        newMessageSubscription("task-b", "message-b", "key-b"))
                    .build())
            .addProcessInstanceTestResults(
                newProcessInstance(2L, "process-b")
                    .addActiveMessageSubscriptions(
                        newMessageSubscription("task-c", "message-c", "key-c"))
                    .build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    assertThat(output)
        .containsSubsequence(
            "Process instance: 1 [process-id: 'process-a', state: active]\n",
            "Active message subscriptions:\n",
            "- 'task-a' [message-name: 'message-a', correlation-key: 'key-a']\n",
            "- 'task-b' [message-name: 'message-b', correlation-key: 'key-b']\n",
            "Process instance: 2 [process-id: 'process-b', state: active]\n",
            "Active message subscriptions:\n",
            "- 'task-c' [message-name: 'message-c', correlation-key: 'key-c']\n");
  }

  @Test
  void shouldAbbreviateBigVariableValue() {
    // given
    final String bigVariableValue = StringUtils.repeat("x", 1000);
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a").putVariables("var", bigVariableValue).build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    final String expectedVariableValue = StringUtils.abbreviate(bigVariableValue, 500);
    assertThat(output).containsSequence("Variables:\n", "- 'var': " + expectedVariableValue);
  }

  @Test
  void shouldAbbreviateBigIncidentMessage() {
    // given
    final String bigIncidentMessage = StringUtils.repeat("x", 1000);
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(
                newProcessInstance(1L, "process-a")
                    .addActiveIncidents(
                        newIncident("task-a", IncidentErrorType.JOB_NO_RETRIES, bigIncidentMessage))
                    .build())
            .build();

    // when
    final String output = print(processTestResult);

    // then
    final String expectedIncidentMessage = StringUtils.abbreviate(bigIncidentMessage, 500);
    assertThat(output)
        .containsSequence(
            "Active incidents:\n",
            "- 'task-a' [type: JOB_NO_RETRIES] \"" + expectedIncidentMessage);
  }

  private static String print(final ProcessTestResult processTestResult) {
    final StringBuilder outputBuilder = new StringBuilder();
    new CamundaProcessTestResultPrinter(outputBuilder::append).print(processTestResult);
    return outputBuilder.toString();
  }

  private static ImmutableProcessInstanceTestResult.Builder newProcessInstance(
      final long processInstanceKey, final String processId) {
    return ImmutableProcessInstanceTestResult.builder()
        .processDefinitionId(processId)
        .processDefinitionVersion(1)
        .processInstanceKey(String.valueOf(processInstanceKey))
        .state(ProcessInstanceState.ACTIVE);
  }

  private static ImmutableIncidentResult newIncident(
      final String elementId, final IncidentErrorType errorType, final String errorMessage) {
    return ImmutableIncidentResult.builder()
        .elementId(elementId)
        .errorType(errorType)
        .errorMessage(Optional.ofNullable(errorMessage))
        .build();
  }

  private static ImmutableElementInstanceResult newElementInstance(
      final String elementId, final String elementName) {
    return ImmutableElementInstanceResult.builder()
        .elementId(elementId)
        .elementName(Optional.ofNullable(elementName))
        .build();
  }

  private static ImmutableMessageSubscriptionResult newMessageSubscription(
      final String elementId, final String messageName, final String correlationKey) {
    return ImmutableMessageSubscriptionResult.builder()
        .elementId(elementId)
        .messageName(messageName)
        .correlationKey(Optional.ofNullable(correlationKey))
        .build();
  }
}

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.filter.VariableFilter;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.process.test.api.CamundaAssert;
import io.camunda.process.test.api.testresult.ElementInstanceResult;
import io.camunda.process.test.api.testresult.IncidentResult;
import io.camunda.process.test.api.testresult.MessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.assertions.util.CamundaAssertJsonMapper;
import io.camunda.process.test.utils.ElementInstanceBuilder;
import io.camunda.process.test.utils.IncidentBuilder;
import io.camunda.process.test.utils.MessageSubscriptionBuilder;
import io.camunda.process.test.utils.ProcessInstanceBuilder;
import io.camunda.process.test.utils.VariableBuilder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class CamundaProcessResultCollectorTest {

  private static final ProcessInstance PROCESS_INSTANCE_1 =
      ProcessInstanceBuilder.newActiveProcessInstance(1L)
          .setProcessDefinitionId("process-a")
          .setProcessDefinitionVersion(1)
          .build();

  private static final ProcessInstance PROCESS_INSTANCE_2 =
      ProcessInstanceBuilder.newActiveProcessInstance(2L)
          .setProcessDefinitionId("process-b")
          .setProcessDefinitionVersion(2)
          .build();

  @Mock private CamundaDataSource camundaDataSource;

  @Mock(answer = Answers.RETURNS_SELF)
  private VariableFilter variableFilter;

  @Captor private ArgumentCaptor<Consumer<VariableFilter>> variableFilterCaptor;

  private CamundaProcessTestResultCollector resultCollector;

  @BeforeEach
  void configureMocks() {
    resultCollector =
        new CamundaProcessTestResultCollector(
            camundaDataSource, new CamundaAssertJsonMapper(CamundaAssert.DEFAULT_JSON_MAPPER));
  }

  @Test
  void shouldReturnEmptyResult() {
    // given
    when(camundaDataSource.findProcessInstances()).thenReturn(Collections.emptyList());

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result).isNotNull();
    assertThat(result.getProcessInstanceTestResults()).isEmpty();
  }

  @Test
  void shouldReturnUnmodifiableResult() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Collections.singletonList(PROCESS_INSTANCE_1));
    when(camundaDataSource.findVariables(any()))
        .thenReturn(Collections.singletonList(VariableBuilder.newVariable("var-1", "1").build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults()).hasSize(1);
    assertThatThrownBy(() -> result.getProcessInstanceTestResults().clear())
        .isInstanceOf(UnsupportedOperationException.class);

    final ProcessInstanceTestResult instanceResult = result.getProcessInstanceTestResults().get(0);
    assertThatThrownBy(() -> instanceResult.getVariables().put("new", "value"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> instanceResult.getActiveIncidents().add(null))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> instanceResult.getActiveElementInstances().add(null))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> instanceResult.getActiveMessageSubscriptions().add(null))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void shouldReturnProcessInstances() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Arrays.asList(PROCESS_INSTANCE_1, PROCESS_INSTANCE_2));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults())
        .hasSize(2)
        .extracting(
            ProcessInstanceTestResult::getProcessInstanceKey,
            ProcessInstanceTestResult::getProcessDefinitionId,
            ProcessInstanceTestResult::getProcessDefinitionVersion,
            ProcessInstanceTestResult::getState)
        .containsExactly(
            tuple("1", "process-a", 1, ProcessInstanceState.ACTIVE),
            tuple("2", "process-b", 2, ProcessInstanceState.ACTIVE));

    assertThat(result.getProcessInstanceTestResults())
        .allMatch(processInstanceResult -> processInstanceResult.getVariables().isEmpty())
        .allMatch(processInstanceResult -> processInstanceResult.getActiveIncidents().isEmpty());
  }

  @Test
  void shouldReturnProcessInstanceVariables() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Collections.singletonList(PROCESS_INSTANCE_1));

    when(camundaDataSource.findVariables(variableFilterCaptor.capture()))
        .thenReturn(
            Arrays.asList(
                VariableBuilder.newVariable("var-1", "1").build(),
                VariableBuilder.newVariable("var-2", "2").build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults()).hasSize(1);

    assertThat(result.getProcessInstanceTestResults().get(0).getVariables())
        .hasSize(2)
        .containsEntry("var-1", 1)
        .containsEntry("var-2", 2);

    // assert that it collects only global variables
    variableFilterCaptor.getValue().accept(variableFilter);
    verify(variableFilter).processInstanceKey(PROCESS_INSTANCE_1.getProcessInstanceKey());
    verify(variableFilter).scopeKey(PROCESS_INSTANCE_1.getProcessInstanceKey());
  }

  @Test
  void shouldKeepJsonEncodedVariablesForPrinting() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Collections.singletonList(PROCESS_INSTANCE_1));

    when(camundaDataSource.findVariables(any()))
        .thenReturn(
            Arrays.asList(
                VariableBuilder.newVariable("var-1", "{\"a\": 1}").build(),
                VariableBuilder.newVariable("var-2", "\"two\"").build()));

    // when
    final ProcessTestResult result = resultCollector.collectWithJsonVariables();

    // then
    assertThat(result.getProcessInstanceTestResults().get(0).getVariables())
        .hasSize(2)
        .containsEntry("var-1", "{\"a\": 1}")
        .containsEntry("var-2", "\"two\"");
  }

  @Test
  void shouldReadNestedVariablesAsJsonValues() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Collections.singletonList(PROCESS_INSTANCE_1));

    when(camundaDataSource.findVariables(any()))
        .thenReturn(
            Arrays.asList(
                VariableBuilder.newVariable("order", "{\"id\":\"o-1\",\"items\":[1,2]}").build(),
                VariableBuilder.newVariable("approved", "true").build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    final Map<String, Object> expectedOrder = new HashMap<>();
    expectedOrder.put("id", "o-1");
    expectedOrder.put("items", Arrays.asList(1, 2));

    assertThat(result.getProcessInstanceTestResults().get(0).getVariables())
        .containsEntry("order", expectedOrder)
        .containsEntry("approved", true);
  }

  @Test
  void shouldPassIfProcessInstanceVariablesContainsNullValues() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Collections.singletonList(PROCESS_INSTANCE_1));

    when(camundaDataSource.findVariables(any()))
        .thenReturn(
            Arrays.asList(
                VariableBuilder.newVariable("var-1", "1").build(),
                VariableBuilder.newVariable("var-2", null).build(),
                VariableBuilder.newVariable("var-3", null).build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults().get(0).getVariables())
        .hasSize(3)
        .containsEntry("var-1", 1)
        .containsEntry("var-2", null)
        .containsEntry("var-3", null);
  }

  @Test
  void shouldReturnActiveIncidents() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Arrays.asList(PROCESS_INSTANCE_1, PROCESS_INSTANCE_2));

    final ElementInstance elementInstance1 =
        ElementInstanceBuilder.newActiveElementInstance(
                "A", PROCESS_INSTANCE_1.getProcessInstanceKey())
            .setIncident(true)
            .setIncidentKey(10L)
            .build();

    final ElementInstance elementInstance2 =
        ElementInstanceBuilder.newActiveElementInstance(
                "B", PROCESS_INSTANCE_1.getProcessInstanceKey())
            .setIncident(true)
            .setIncidentKey(11L)
            .build();

    final ElementInstance elementInstance3 =
        ElementInstanceBuilder.newActiveElementInstance(
                "C", PROCESS_INSTANCE_2.getProcessInstanceKey())
            .setIncident(true)
            .setIncidentKey(12L)
            .build();

    final ElementInstance elementInstance4 =
        ElementInstanceBuilder.newActiveElementInstance(
                "D", PROCESS_INSTANCE_2.getProcessInstanceKey())
            .setIncident(false)
            .build();

    when(camundaDataSource.findElementInstances(any()))
        .thenReturn(Arrays.asList(elementInstance1, elementInstance2))
        .thenReturn(Arrays.asList(elementInstance3, elementInstance4));

    when(camundaDataSource.findIncidents(any()))
        .thenReturn(
            Arrays.asList(
                IncidentBuilder.newActiveIncident(
                        IncidentErrorType.JOB_NO_RETRIES, "No retries left.")
                    .setElementId("A")
                    .build(),
                IncidentBuilder.newActiveIncident(
                        IncidentErrorType.EXTRACT_VALUE_ERROR, "Failed to evaluate expression.")
                    .setElementId("B")
                    .build()))
        .thenReturn(
            Collections.singletonList(
                IncidentBuilder.newActiveIncident(
                        IncidentErrorType.UNHANDLED_ERROR_EVENT, "No error catch event found.")
                    .setElementId("C")
                    .build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults()).hasSize(2);

    assertThat(result.getProcessInstanceTestResults().get(0).getActiveIncidents())
        .hasSize(2)
        .extracting(
            IncidentResult::getErrorType,
            IncidentResult::getErrorMessage,
            IncidentResult::getElementId)
        .contains(
            tuple(IncidentErrorType.JOB_NO_RETRIES, Optional.of("No retries left."), "A"),
            tuple(
                IncidentErrorType.EXTRACT_VALUE_ERROR,
                Optional.of("Failed to evaluate expression."),
                "B"));

    assertThat(result.getProcessInstanceTestResults().get(1).getActiveIncidents())
        .hasSize(1)
        .extracting(
            IncidentResult::getErrorType,
            IncidentResult::getErrorMessage,
            IncidentResult::getElementId)
        .contains(
            tuple(
                IncidentErrorType.UNHANDLED_ERROR_EVENT,
                Optional.of("No error catch event found."),
                "C"));
  }

  @Test
  void shouldReturnActiveElementInstances() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Arrays.asList(PROCESS_INSTANCE_1, PROCESS_INSTANCE_2));

    when(camundaDataSource.findElementInstances(any()))
        .thenReturn(
            Arrays.asList(
                ElementInstanceBuilder.newActiveElementInstance(
                        "A", PROCESS_INSTANCE_1.getProcessInstanceKey())
                    .build(),
                ElementInstanceBuilder.newActiveElementInstance(
                        "B", PROCESS_INSTANCE_1.getProcessInstanceKey())
                    .build()))
        .thenReturn(
            Arrays.asList(
                ElementInstanceBuilder.newActiveElementInstance(
                        "C", PROCESS_INSTANCE_2.getProcessInstanceKey())
                    .build(),
                ElementInstanceBuilder.newActiveElementInstance(
                        "D", PROCESS_INSTANCE_2.getProcessInstanceKey())
                    .build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults()).hasSize(2);

    assertThat(result.getProcessInstanceTestResults().get(0).getActiveElementInstances())
        .hasSize(2)
        .extracting(ElementInstanceResult::getElementId, ElementInstanceResult::getElementName)
        .contains(tuple("A", Optional.of("element_A")), tuple("B", Optional.of("element_B")));

    assertThat(result.getProcessInstanceTestResults().get(1).getActiveElementInstances())
        .hasSize(2)
        .extracting(ElementInstanceResult::getElementId, ElementInstanceResult::getElementName)
        .contains(tuple("C", Optional.of("element_C")), tuple("D", Optional.of("element_D")));
  }

  @Test
  void shouldReturnActiveMessageSubscriptions() {
    // given
    when(camundaDataSource.findProcessInstances())
        .thenReturn(Arrays.asList(PROCESS_INSTANCE_1, PROCESS_INSTANCE_2));

    when(camundaDataSource.findMessageSubscriptions(any()))
        .thenReturn(
            Arrays.asList(
                MessageSubscriptionBuilder.newActiveMessageSubscription("message-a", "key-a")
                    .setElementId("element-a")
                    .build(),
                MessageSubscriptionBuilder.newActiveMessageSubscription("message-b", "key-b")
                    .setElementId("element-b")
                    .build()))
        .thenReturn(
            Collections.singletonList(
                MessageSubscriptionBuilder.newActiveMessageSubscription("message-c", "key-c")
                    .setElementId("element-c")
                    .build()));

    // when
    final ProcessTestResult result = resultCollector.collect();

    // then
    assertThat(result.getProcessInstanceTestResults()).hasSize(2);

    assertThat(result.getProcessInstanceTestResults().get(0).getActiveMessageSubscriptions())
        .hasSize(2)
        .extracting(
            MessageSubscriptionResult::getMessageName,
            MessageSubscriptionResult::getCorrelationKey,
            MessageSubscriptionResult::getElementId)
        .contains(
            tuple("message-a", Optional.of("key-a"), "element-a"),
            tuple("message-b", Optional.of("key-b"), "element-b"));

    assertThat(result.getProcessInstanceTestResults().get(1).getActiveMessageSubscriptions())
        .hasSize(1)
        .extracting(
            MessageSubscriptionResult::getMessageName,
            MessageSubscriptionResult::getCorrelationKey,
            MessageSubscriptionResult::getElementId)
        .contains(tuple("message-c", Optional.of("key-c"), "element-c"));
  }
}

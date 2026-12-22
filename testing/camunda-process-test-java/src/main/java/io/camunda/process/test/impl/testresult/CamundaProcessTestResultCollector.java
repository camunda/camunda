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

import io.camunda.client.api.search.enums.ElementInstanceState;
import io.camunda.client.api.search.enums.IncidentState;
import io.camunda.client.api.search.enums.MessageSubscriptionState;
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.MessageSubscription;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.process.test.api.testresult.ElementInstanceResult;
import io.camunda.process.test.api.testresult.ImmutableElementInstanceResult;
import io.camunda.process.test.api.testresult.ImmutableIncidentResult;
import io.camunda.process.test.api.testresult.ImmutableMessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ImmutableProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ImmutableProcessTestResult;
import io.camunda.process.test.api.testresult.IncidentResult;
import io.camunda.process.test.api.testresult.MessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.assertions.util.CamundaAssertJsonMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

public class CamundaProcessTestResultCollector {

  private final CamundaDataSource dataSource;
  private final CamundaAssertJsonMapper jsonMapper;

  public CamundaProcessTestResultCollector(
      final CamundaDataSource dataSource, final CamundaAssertJsonMapper jsonMapper) {
    this.dataSource = dataSource;
    this.jsonMapper = jsonMapper;
  }

  /**
   * Collects the result. The variable values are JSON values, as read by the JSON mapper.
   *
   * @return the process test result
   */
  public ProcessTestResult collect() {
    return collect(jsonMapper::readJson);
  }

  /**
   * Collects the result like {@link #collect()}, but keeps the variable values as JSON-encoded
   * strings. Use it to print the result, so that the values don't need to be read and written
   * again.
   *
   * @return the process test result with JSON-encoded variable values
   */
  public ProcessTestResult collectWithJsonVariables() {
    return collect(value -> value);
  }

  private ProcessTestResult collect(final Function<String, Object> variableMapper) {
    final List<ProcessInstanceTestResult> processInstanceResults =
        dataSource.findProcessInstances().stream()
            .map(processInstance -> collectProcessInstanceResult(processInstance, variableMapper))
            .collect(Collectors.toList());

    return ImmutableProcessTestResult.builder()
        .processInstanceTestResults(processInstanceResults)
        .build();
  }

  private ProcessInstanceTestResult collectProcessInstanceResult(
      final ProcessInstance processInstance, final Function<String, Object> variableMapper) {
    final long processInstanceKey = processInstance.getProcessInstanceKey();

    return ImmutableProcessInstanceTestResult.builder()
        .processDefinitionId(processInstance.getProcessDefinitionId())
        .processDefinitionVersion(processInstance.getProcessDefinitionVersion())
        .processInstanceKey(String.valueOf(processInstanceKey))
        .state(processInstance.getState())
        .variables(collectVariables(processInstanceKey, variableMapper))
        .activeIncidents(collectActiveIncidents(processInstanceKey))
        .activeElementInstances(collectActiveElementInstances(processInstanceKey))
        .activeMessageSubscriptions(collectActiveMessageSubscriptions(processInstanceKey))
        .build();
  }

  private Map<String, Object> collectVariables(
      final long processInstanceKey, final Function<String, Object> variableMapper) {
    return dataSource
        // Collect global process instance variables (i.e. no local variables)
        .findVariables(
            filter -> filter.processInstanceKey(processInstanceKey).scopeKey(processInstanceKey))
        .stream()
        // We're deliberately switching from the Collectors.toMap collector to a custom
        // implementation because it's allowed to have Camunda Variables with null values
        // However, the toMap collector does not allow null values and would throw an exception.
        // See this Stack Overflow issue for more context: https://stackoverflow.com/a/24634007
        .collect(
            HashMap::new,
            (m, v) -> m.put(v.getName(), variableMapper.apply(v.getValue())),
            HashMap::putAll);
  }

  private List<IncidentResult> collectActiveIncidents(final long processInstanceKey) {
    return dataSource
        .findIncidents(
            filter -> filter.processInstanceKey(processInstanceKey).state(IncidentState.ACTIVE))
        .stream()
        .map(CamundaProcessTestResultCollector::toIncidentResult)
        .collect(Collectors.toList());
  }

  private static IncidentResult toIncidentResult(final Incident incident) {
    return ImmutableIncidentResult.builder()
        .elementId(incident.getElementId())
        .errorType(incident.getErrorType())
        .errorMessage(Optional.ofNullable(incident.getErrorMessage()))
        .build();
  }

  private List<ElementInstanceResult> collectActiveElementInstances(final long processInstanceKey) {
    return dataSource
        .findElementInstances(
            filter ->
                filter.processInstanceKey(processInstanceKey).state(ElementInstanceState.ACTIVE))
        .stream()
        .map(CamundaProcessTestResultCollector::toElementInstanceResult)
        .collect(Collectors.toList());
  }

  private static ElementInstanceResult toElementInstanceResult(
      final ElementInstance elementInstance) {
    return ImmutableElementInstanceResult.builder()
        .elementId(elementInstance.getElementId())
        .elementName(Optional.ofNullable(elementInstance.getElementName()))
        .build();
  }

  private List<MessageSubscriptionResult> collectActiveMessageSubscriptions(
      final long processInstanceKey) {
    return dataSource
        .findMessageSubscriptions(
            filter ->
                filter
                    .processInstanceKey(processInstanceKey)
                    .messageSubscriptionState(MessageSubscriptionState.CREATED))
        .stream()
        .map(CamundaProcessTestResultCollector::toMessageSubscriptionResult)
        .collect(Collectors.toList());
  }

  private static MessageSubscriptionResult toMessageSubscriptionResult(
      final MessageSubscription subscription) {
    return ImmutableMessageSubscriptionResult.builder()
        .elementId(subscription.getElementId())
        .messageName(subscription.getMessageName())
        .correlationKey(Optional.ofNullable(subscription.getCorrelationKey()))
        .build();
  }
}

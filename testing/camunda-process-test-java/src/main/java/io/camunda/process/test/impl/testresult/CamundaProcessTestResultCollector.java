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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class CamundaProcessTestResultCollector {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private final CamundaDataSource dataSource;

  public CamundaProcessTestResultCollector(final CamundaDataSource dataSource) {
    this.dataSource = dataSource;
  }

  public ProcessTestResult collect() {
    final List<ProcessInstanceTestResult> processInstanceResults =
        dataSource.findProcessInstances().stream()
            .map(this::collectProcessInstanceResult)
            .collect(Collectors.toList());

    return ImmutableProcessTestResult.builder()
        .processInstanceTestResults(processInstanceResults)
        .build();
  }

  private ProcessInstanceTestResult collectProcessInstanceResult(
      final ProcessInstance processInstance) {
    final long processInstanceKey = processInstance.getProcessInstanceKey();

    return ImmutableProcessInstanceTestResult.builder()
        .processDefinitionId(processInstance.getProcessDefinitionId())
        .processDefinitionVersion(processInstance.getProcessDefinitionVersion())
        .processInstanceKey(String.valueOf(processInstanceKey))
        .state(processInstance.getState().name())
        .variables(collectVariables(processInstanceKey))
        .activeIncidents(collectActiveIncidents(processInstanceKey))
        .activeElementInstances(collectActiveElementInstances(processInstanceKey))
        .activeMessageSubscriptions(collectActiveMessageSubscriptions(processInstanceKey))
        .build();
  }

  private Map<String, JsonNode> collectVariables(final long processInstanceKey) {
    return dataSource
        // Collect global process instance variables (i.e. no local variables)
        .findVariables(
            filter -> filter.processInstanceKey(processInstanceKey).scopeKey(processInstanceKey))
        .stream()
        .collect(
            HashMap::new, (m, v) -> m.put(v.getName(), toJsonValue(v.getValue())), HashMap::putAll);
  }

  private static JsonNode toJsonValue(final String jsonEncodedValue) {
    if (jsonEncodedValue == null) {
      return NullNode.getInstance();
    }
    try {
      return OBJECT_MAPPER.readTree(jsonEncodedValue);
    } catch (final JsonProcessingException e) {
      // the value should always be valid JSON, but the result is for analyzing a failure
      return TextNode.valueOf(jsonEncodedValue);
    }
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
        .errorType(incident.getErrorType().name())
        .errorMessage(incident.getErrorMessage())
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
        .elementName(elementInstance.getElementName())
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
        .correlationKey(subscription.getCorrelationKey())
        .build();
  }
}

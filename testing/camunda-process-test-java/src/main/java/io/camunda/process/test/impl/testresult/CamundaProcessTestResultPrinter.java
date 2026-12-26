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

import io.camunda.process.test.api.testresult.ElementInstanceResult;
import io.camunda.process.test.api.testresult.IncidentResult;
import io.camunda.process.test.api.testresult.MessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

public class CamundaProcessTestResultPrinter {

  private static final String NO_ENTRIES = "<None>";
  private static final int MAX_VALUE_LENGTH = 500;

  private final Consumer<String> printStream;

  public CamundaProcessTestResultPrinter(final Consumer<String> printStream) {
    this.printStream = printStream;
  }

  /**
   * Prints the result. The variable values are printed as they are, so the result should contain
   * JSON-encoded values, see {@link CamundaProcessTestResultCollector#collectWithJsonVariables()}.
   *
   * @param result the result to print
   */
  public void print(final ProcessTestResult result) {
    final String formattedResult = formatResult(result);
    printStream.accept(formattedResult);
  }

  private String formatResult(final ProcessTestResult result) {
    return "Process test results:\n"
        + "=====================\n\n"
        + formatProcessInstances(result.getProcessInstanceTestResults())
        + "\n"
        + "=====================\n";
  }

  private static String formatProcessInstances(
      final List<ProcessInstanceTestResult> processInstanceResults) {
    return processInstanceResults.stream()
        .map(CamundaProcessTestResultPrinter::formatProcessInstance)
        .collect(Collectors.joining("\n---------------------\n\n"));
  }

  private static String formatProcessInstance(final ProcessInstanceTestResult result) {
    final String formattedProcessInstance =
        String.format(
            "Process instance: %s [process-id: '%s', state: %s]",
            result.getProcessInstanceKey(),
            result.getProcessDefinitionId(),
            result.getState().name().toLowerCase());

    return formattedProcessInstance
        + "\n\n"
        + "Active elements:\n"
        + formatElementInstances(result.getActiveElementInstances())
        + "\n\n"
        + "Variables:\n"
        + formatVariables(result.getVariables())
        + "\n\n"
        + "Active incidents:\n"
        + formatIncidents(result.getActiveIncidents())
        + "\n\n"
        + "Active message subscriptions:\n"
        + formatMessageSubscriptions(result.getActiveMessageSubscriptions());
  }

  private static String formatVariables(final Map<String, Object> variables) {
    if (variables.isEmpty()) {
      return NO_ENTRIES;
    } else {
      return variables.entrySet().stream()
          .map(variable -> formatVariable(variable.getKey(), String.valueOf(variable.getValue())))
          .collect(Collectors.joining("\n"));
    }
  }

  private static String formatVariable(final String key, final String value) {
    return String.format("- '%s': %s", key, abbreviate(value));
  }

  private static String abbreviate(final String value) {
    return StringUtils.abbreviate(value, MAX_VALUE_LENGTH);
  }

  private static String formatIncidents(final List<IncidentResult> incidents) {
    if (incidents.isEmpty()) {
      return NO_ENTRIES;
    } else {
      return incidents.stream()
          .map(CamundaProcessTestResultPrinter::formatIncident)
          .collect(Collectors.joining("\n"));
    }
  }

  private static String formatIncident(final IncidentResult incident) {
    return String.format(
        "- '%s' [type: %s] \"%s\"",
        incident.getElementId(),
        incident.getErrorType(),
        abbreviate(incident.getErrorMessage().orElse(null)));
  }

  private static String formatElementInstances(final List<ElementInstanceResult> elementInstances) {
    if (elementInstances.isEmpty()) {
      return NO_ENTRIES;
    } else {
      return elementInstances.stream()
          .map(CamundaProcessTestResultPrinter::formatElementInstance)
          .collect(Collectors.joining("\n"));
    }
  }

  private static String formatElementInstance(final ElementInstanceResult elementInstance) {
    final String name = elementInstance.getElementName().orElse("");
    return String.format("- '%s' [name: '%s']", elementInstance.getElementId(), name);
  }

  private static String formatMessageSubscriptions(
      final List<MessageSubscriptionResult> messageSubscriptions) {
    if (messageSubscriptions.isEmpty()) {
      return NO_ENTRIES;
    } else {
      return messageSubscriptions.stream()
          .map(CamundaProcessTestResultPrinter::formatMessageSubscription)
          .collect(Collectors.joining("\n"));
    }
  }

  private static String formatMessageSubscription(final MessageSubscriptionResult subscription) {
    return String.format(
        "- '%s' [message-name: '%s', correlation-key: '%s']",
        subscription.getElementId(),
        subscription.getMessageName(),
        subscription.getCorrelationKey().orElse(null));
  }
}

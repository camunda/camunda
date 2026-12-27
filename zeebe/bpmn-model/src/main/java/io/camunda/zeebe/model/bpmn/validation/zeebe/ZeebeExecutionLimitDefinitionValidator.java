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
package io.camunda.zeebe.model.bpmn.validation.zeebe;

import io.camunda.zeebe.model.bpmn.impl.ZeebeConstants;
import io.camunda.zeebe.model.bpmn.instance.ExtensionElements;
import io.camunda.zeebe.model.bpmn.instance.FlowNode;
import io.camunda.zeebe.model.bpmn.instance.Process;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import org.camunda.bpm.model.xml.instance.ModelElementInstance;
import org.camunda.bpm.model.xml.validation.ModelElementValidator;
import org.camunda.bpm.model.xml.validation.ValidationResultCollector;

public final class ZeebeExecutionLimitDefinitionValidator
    implements ModelElementValidator<ZeebeExecutionLimitDefinition> {

  @Override
  public Class<ZeebeExecutionLimitDefinition> getElementType() {
    return ZeebeExecutionLimitDefinition.class;
  }

  @Override
  public void validate(
      final ZeebeExecutionLimitDefinition element, final ValidationResultCollector results) {
    final ModelElementInstance parent = element.getParentElement();
    final ModelElementInstance owner =
        parent instanceof ExtensionElements ? parent.getParentElement() : null;
    if (owner instanceof FlowNode || owner instanceof Process) {
      validateAttribute(
          ZeebeConstants.ATTRIBUTE_MAX_ACTIVATIONS, element.getMaxActivations(), results);
      validateAttribute(
          ZeebeConstants.ATTRIBUTE_RETRY_ACTIVATIONS, element.getRetryActivations(), results);
    }
  }

  private static void validateAttribute(
      final String attribute, final String value, final ValidationResultCollector results) {
    if (value != null && !isNonNegativeInteger(value)) {
      results.addError(
          0,
          String.format(
              "Expected '%s' to be a non-negative integer from 0 to %d, but got '%s'.",
              attribute, Integer.MAX_VALUE, value));
    }
  }

  private static boolean isNonNegativeInteger(final String value) {
    try {
      return Integer.parseInt(value) >= 0;
    } catch (final NumberFormatException ignored) {
      return false;
    }
  }
}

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
package io.camunda.zeebe.model.bpmn.validation;

import static io.camunda.zeebe.model.bpmn.validation.ExpectedValidationResult.expect;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ZeebeExecutionLimitDefinitionValidationTest {

  @Test
  void shouldAcceptOptionalNonNegativeIntegersOnProcessAndFlowNode() {
    // given
    final BpmnModelInstance model =
        readModel(
            "<zeebe:executionLimitDefinition maxActivations=\"2147483647\"/>",
            "<zeebe:executionLimitDefinition maxActivations=\"0\" retryActivations=\"0\"/>");

    // when / then
    ProcessValidationUtil.assertThatProcessIsValid(model);
  }

  @ParameterizedTest
  @CsvSource({
    "maxActivations, -1",
    "maxActivations, 2147483648",
    "maxActivations, ''",
    "retryActivations, 1.5",
    "retryActivations, =retries"
  })
  void shouldRejectInvalidActivationLimit(final String attribute, final String value) {
    // given
    final BpmnModelInstance model =
        readModel("", "<zeebe:executionLimitDefinition " + attribute + "=\"" + value + "\"/>");

    // when / then
    ProcessValidationUtil.assertThatProcessHasViolations(
        model,
        expect(
            ZeebeExecutionLimitDefinition.class,
            "Expected '" + attribute + "' to be a non-negative integer"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"order", "start"})
  void shouldRejectDuplicateDefinitions(final String elementId) {
    // given
    final String definition = "<zeebe:executionLimitDefinition maxActivations=\"3\"/>";
    final String duplicated = definition + definition;
    final BpmnModelInstance model =
        "order".equals(elementId) ? readModel(duplicated, "") : readModel("", duplicated);

    // when / then
    ProcessValidationUtil.assertThatProcessHasViolations(
        model, expect(elementId, "Must have exactly one 'zeebe:executionLimitDefinition'"));
  }

  private static BpmnModelInstance readModel(
      final String processExtension, final String nodeExtension) {
    final String xml =
        "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" "
            + "xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\" "
            + "targetNamespace=\"http://example.org\">"
            + "<bpmn:process id=\"order\" isExecutable=\"true\">"
            + "<bpmn:extensionElements>"
            + processExtension
            + "</bpmn:extensionElements>"
            + "<bpmn:startEvent id=\"start\">"
            + "<bpmn:extensionElements>"
            + nodeExtension
            + "</bpmn:extensionElements>"
            + "</bpmn:startEvent>"
            + "<bpmn:sequenceFlow id=\"flow\" sourceRef=\"start\" targetRef=\"end\"/>"
            + "<bpmn:endEvent id=\"end\"/>"
            + "</bpmn:process>"
            + "</bpmn:definitions>";
    return Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }
}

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
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.UserTask;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeDisplayNameDefinition;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.camunda.bpm.model.xml.impl.util.ReflectUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class ZeebeDisplayNameDefinitionValidationTest {

  private static final String RESOURCE_PREFIX =
      "io/camunda/zeebe/model/bpmn/validation/ZeebeDisplayNameDefinitionValidationTest.";

  @Test
  void shouldReadTheDefinitionFromXml() {
    // given
    final BpmnModelInstance process =
        Bpmn.readModelFromStream(ReflectUtil.getResourceAsStream(RESOURCE_PREFIX + "parsed.bpmn"));

    // when
    final UserTask task = process.getModelElementById("task");

    // then
    assertThat(task.getSingleExtensionElement(ZeebeDisplayNameDefinition.class))
        .extracting(ZeebeDisplayNameDefinition::getDisplayName)
        .isEqualTo("= \"Review \" + orderId");
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldBeValidWithLiteralAndExpression() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .userTask("literal", t -> t.zeebeUserTask().zeebeDisplayName("Review order"))
            .userTask("expression", t -> t.zeebeUserTask().zeebeDisplayNameExpression("orderId"))
            .endEvent()
            .done();

    // when / then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @ParameterizedTest
  @MethodSource("emptyDisplayNames")
  void shouldBeValidWithAnEmptyOrBlankDisplayNameInXml(
      final String definition, final String expectedDisplayName) {
    // given
    final String xml =
        "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
            + " xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\""
            + " targetNamespace=\"http://bpmn.io/schema/bpmn\">"
            + "<bpmn:process id=\"process\" isExecutable=\"true\">"
            + "<bpmn:startEvent id=\"start\"/>"
            + "<bpmn:userTask id=\"task\"><bpmn:extensionElements>"
            + "<zeebe:userTask/>"
            + definition
            + "</bpmn:extensionElements></bpmn:userTask>"
            + "</bpmn:process></bpmn:definitions>";

    // when
    final BpmnModelInstance process =
        Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

    // then
    final UserTask task = process.getModelElementById("task");
    assertThat(task.getSingleExtensionElement(ZeebeDisplayNameDefinition.class).getDisplayName())
        .isEqualTo(expectedDisplayName);
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  static Stream<Arguments> emptyDisplayNames() {
    // an empty attribute is read as absent, a blank one is kept as is
    return Stream.of(
        Arguments.of("<zeebe:displayNameDefinition displayName=\"\"/>", null),
        Arguments.of("<zeebe:displayNameDefinition displayName=\" \"/>", " "),
        Arguments.of("<zeebe:displayNameDefinition/>", null));
  }

  @Test
  void shouldRejectDuplicatedDisplayNameDefinitionOnUserTask() {
    // given
    final BpmnModelInstance process =
        Bpmn.readModelFromStream(
            ReflectUtil.getResourceAsStream(RESOURCE_PREFIX + "duplicatedUserTask.bpmn"));

    // when / then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process, expect(UserTask.class, "Must have exactly one 'zeebe:displayNameDefinition'"));
  }
}

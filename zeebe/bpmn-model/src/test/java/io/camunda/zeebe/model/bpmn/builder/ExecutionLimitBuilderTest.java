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
package io.camunda.zeebe.model.bpmn.builder;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.BaseElement;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ExecutionLimitBuilderTest {

  @Test
  void shouldRoundTripExecutionLimitsOnProcessAndFlowNode() {
    // given
    final BpmnModelInstance instance =
        Bpmn.createExecutableProcess("process")
            .zeebeMaxActivations(40)
            .zeebeRetryActivations(5)
            .startEvent()
            .serviceTask(
                "task",
                task -> task.zeebeJobType("type").zeebeMaxActivations(20).zeebeRetryActivations(3))
            .endEvent()
            .done();

    // when
    final BpmnModelInstance parsed =
        Bpmn.readModelFromStream(
            new ByteArrayInputStream(
                Bpmn.convertToString(instance).getBytes(StandardCharsets.UTF_8)));

    // then
    assertThatExecutionLimit(parsed.getModelElementById("process"), "40", "5");
    assertThatExecutionLimit(parsed.getModelElementById("task"), "20", "3");
  }

  private static void assertThatExecutionLimit(
      final BaseElement element, final String max, final String retry) {
    assertThat(
            element
                .getExtensionElements()
                .getChildElementsByType(ZeebeExecutionLimitDefinition.class))
        .singleElement()
        .satisfies(
            limit -> {
              assertThat(limit.getMaxActivations()).isEqualTo(max);
              assertThat(limit.getRetryActivations()).isEqualTo(retry);
            });
  }
}

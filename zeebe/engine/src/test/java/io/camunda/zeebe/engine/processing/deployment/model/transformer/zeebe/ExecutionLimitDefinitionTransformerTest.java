/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer.zeebe;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.el.ExpressionLanguageFactory;
import io.camunda.zeebe.el.ExpressionLanguageMetrics;
import io.camunda.zeebe.engine.processing.bpmn.clock.ZeebeFeelEngineClock;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutionLimit;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.BpmnTransformer;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.InstantSource;
import org.junit.jupiter.api.Test;

class ExecutionLimitDefinitionTransformerTest {

  private final BpmnTransformer transformer =
      new BpmnTransformer(
          ExpressionLanguageFactory.createExpressionLanguage(
              new ZeebeFeelEngineClock(InstantSource.system()), ExpressionLanguageMetrics.noop()));

  @Test
  void shouldInheritAndOverrideProcessLimitsPerAttribute() {
    // given
    final var model =
        Bpmn.createExecutableProcess()
            .zeebeMaxActivations(20)
            .zeebeRetryActivations(4)
            .startEvent()
            .manualTask("maxOverride")
            .zeebeMaxActivations(10)
            .manualTask("retryOverride")
            .zeebeRetryActivations(2)
            .endEvent("inheritBoth")
            .done();

    // when
    final var process = transformer.transformDefinitions(model).getFirst();

    // then
    assertThat(process.getElementById("maxOverride", ExecutableFlowNode.class).getExecutionLimit())
        .isEqualTo(new ExecutionLimit(10, 4));
    assertThat(
            process.getElementById("retryOverride", ExecutableFlowNode.class).getExecutionLimit())
        .isEqualTo(new ExecutionLimit(20, 2));
    assertThat(process.getElementById("inheritBoth", ExecutableFlowNode.class).getExecutionLimit())
        .isEqualTo(new ExecutionLimit(20, 4));
  }

  @Test
  void shouldNotInheritFromEnclosingSubProcess() {
    // given
    final var model =
        Bpmn.createExecutableProcess()
            .startEvent()
            .subProcess(
                "scope",
                subprocess ->
                    subprocess
                        .zeebeMaxActivations(10)
                        .embeddedSubProcess()
                        .startEvent()
                        .manualTask("inner")
                        .endEvent())
            .endEvent()
            .done();

    // when
    final var process = transformer.transformDefinitions(model).getFirst();

    // then
    assertThat(process.getElementById("scope", ExecutableFlowNode.class).getExecutionLimit())
        .isEqualTo(new ExecutionLimit(10, null));
    assertThat(process.getElementById("inner", ExecutableFlowNode.class).getExecutionLimit())
        .isEqualTo(ExecutionLimit.UNSET);
  }

  @Test
  void shouldReadTheLimitOfAMultiInstanceActivity() {
    // given
    final var model =
        Bpmn.createExecutableProcess()
            .startEvent()
            .manualTask("repeated")
            .zeebeMaxActivations(5)
            .multiInstance(loop -> loop.zeebeInputCollectionExpression("[1, 2]"))
            .endEvent()
            .done();

    // when
    final var process = transformer.transformDefinitions(model).getFirst();

    // then
    final var body = process.getElementById("repeated", ExecutableMultiInstanceBody.class);
    assertThat(body.getInnerActivity().getExecutionLimit()).isEqualTo(new ExecutionLimit(5, null));
  }
}

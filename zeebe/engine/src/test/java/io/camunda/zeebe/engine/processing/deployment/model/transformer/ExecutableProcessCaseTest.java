/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.el.ExpressionLanguage;
import io.camunda.zeebe.el.ExpressionLanguageFactory;
import io.camunda.zeebe.engine.processing.bpmn.clock.ZeebeFeelEngineClock;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.BpmnTransformer;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import java.time.InstantSource;
import org.junit.jupiter.api.Test;

/**
 * Covers the case definition ({@link ExecutableProcess#getCaseDefinition()}) that the process
 * transformer reads from the {@code zeebe:case} marker and the top-level {@code zeebe:stage}
 * markers.
 */
class ExecutableProcessCaseTest {

  private static final String PROCESS_ID = "process";
  private static final String TITLE_VARIABLE = "loanTitle";

  private final ExpressionLanguage expressionLanguage =
      ExpressionLanguageFactory.createExpressionLanguage(
          new ZeebeFeelEngineClock(InstantSource.system()));
  private final BpmnTransformer transformer = new BpmnTransformer(expressionLanguage);

  @Test
  void shouldReadTitleExpression() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .endEvent()
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.isCase()).isTrue();
    assertThat(process.getCaseDefinition().title().getExpression()).isEqualTo(TITLE_VARIABLE);
    assertThat(process.getCaseDefinition().title().isStatic()).isTrue();
  }

  @Test
  void shouldReadFeelTitleExpression() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase("=\"Loan for \" + customer")
            .startEvent()
            .endEvent()
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().title().isStatic()).isFalse();
  }

  @Test
  void shouldReadTopLevelStagesInDocumentOrder() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    // the elements are created in this order, which is the document order of the model
    final var flow =
        processBuilder
            .startEvent()
            .subProcess(
                "a",
                stage -> stage.name("A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "plain",
                subProcess ->
                    subProcess.name("Plain").embeddedSubProcess().startEvent().endEvent());
    processBuilder.eventSubProcess(
        "b",
        stage -> stage.name("B").zeebeStage(true).startEvent().signal("stage-signal").endEvent());
    final BpmnModelInstance model =
        flow.adHocSubProcess(
                "c",
                stage -> {
                  stage.name("C");
                  stage.zeebeStage();
                  stage.task("inner");
                })
            .endEvent()
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(stage -> stage.elementId(), stage -> stage.name())
        .containsExactly(tuple("a", "A"), tuple("b", "B"), tuple("c", "C"));
  }

  @Test
  void shouldUseEmptyNameForUnnamedStage() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "unnamed",
                stage -> {
                  // the builder defaults the name of a sub-process to its id
                  stage.name(null);
                  stage.zeebeStage().embeddedSubProcess().startEvent().endEvent();
                })
            .endEvent()
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(stage -> stage.elementId(), stage -> stage.name())
        .containsExactly(tuple("unnamed", ""));
  }

  @Test
  void shouldMarkStagesOfCase() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess(
                "embedded",
                stage ->
                    stage
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .subProcess(
                            "nested", nested -> nested.embeddedSubProcess().startEvent().endEvent())
                        .endEvent())
            .subProcess(
                "plain", subProcess -> subProcess.embeddedSubProcess().startEvent().endEvent());
    processBuilder.eventSubProcess(
        "alternative",
        stage -> stage.zeebeStage(true).startEvent().signal("stage-signal").endEvent());
    final BpmnModelInstance model =
        flow.adHocSubProcess(
                "adHoc",
                stage -> {
                  stage.zeebeStage();
                  stage.task("inner");
                })
            .endEvent()
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getElementById("embedded").isStage()).isTrue();
    assertThat(process.getElementById("alternative").isStage()).isTrue();
    assertThat(process.getElementById("adHoc").isStage()).isTrue();
    assertThat(process.getElementById("plain").isStage()).isFalse();
    assertThat(process.getElementById("nested").isStage()).isFalse();
    assertThat(process.isStage()).isFalse();
  }

  private ExecutableProcess transform(final BpmnModelInstance model) {
    return transformer.transformDefinitions(model).getFirst();
  }
}

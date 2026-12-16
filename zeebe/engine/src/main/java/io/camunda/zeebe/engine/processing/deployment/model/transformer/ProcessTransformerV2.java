/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import io.camunda.zeebe.el.ExpressionLanguage;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCase;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCase.ExecutableStage;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.ModelElementTransformer;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.TransformContext;
import io.camunda.zeebe.model.bpmn.instance.Process;
import io.camunda.zeebe.model.bpmn.instance.SubProcess;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCase;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeStage;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class ProcessTransformerV2 implements ModelElementTransformer<Process> {

  private static final DirectBuffer EMPTY_BUFFER = new UnsafeBuffer();

  // v1 is frozen, so delegating to it keeps v2 in step with what v1 produces
  private final ProcessTransformer processTransformer = new ProcessTransformer();

  @Override
  public Class<Process> getType() {
    return Process.class;
  }

  @Override
  public void transform(final Process element, final TransformContext context) {
    processTransformer.transform(element, context);

    final ExecutableProcess process = context.getCurrentProcess();
    process.setName(
        Optional.ofNullable(element.getName()).map(BufferUtil::wrapString).orElse(EMPTY_BUFFER));
    transformCase(element, process, context.getExpressionLanguage());
  }

  /**
   * Reads the case marker and the stages from the model: the PROCESS slot runs before the child
   * elements are transformed, so there are no executable elements to look at yet.
   */
  private void transformCase(
      final Process element,
      final ExecutableProcess process,
      final ExpressionLanguage expressionLanguage) {
    Optional.ofNullable(element.getSingleExtensionElement(ZeebeCase.class))
        .ifPresent(
            zeebeCase ->
                process.setCaseDefinition(
                    new ExecutableCase(
                        expressionLanguage.parseExpression(zeebeCase.getTitle()),
                        stages(element))));
  }

  private static boolean isStage(final SubProcess subProcess) {
    return subProcess.getSingleExtensionElement(ZeebeStage.class) != null;
  }

  /**
   * The stages in document order, each with its place in the stage graph. The graph is built once
   * per case from the top-level flow, and the stage ids are known before the walk starts.
   */
  private List<ExecutableStage> stages(final Process element) {
    final List<SubProcess> stageElements =
        CaseStageGraph.directChildren(element).stream()
            .filter(SubProcess.class::isInstance)
            .map(SubProcess.class::cast)
            .filter(ProcessTransformerV2::isStage)
            .toList();
    final Set<String> stageIds =
        stageElements.stream().map(SubProcess::getId).collect(Collectors.toSet());
    final CaseStageGraph graph = new CaseStageGraph(stageIds);
    graph.indexTopLevelFlow(element);
    final List<String> startStageIds = graph.startStageIds();
    return stageElements.stream()
        .map(subProcess -> toExecutableStage(subProcess, graph, startStageIds))
        .toList();
  }

  /**
   * Builds the entry of one stage. The stage is a start stage only if it is not triggered by an
   * event and its id is in {@code startStageIds}. Its next stages come from the stage graph.
   */
  private static ExecutableStage toExecutableStage(
      final SubProcess subProcess, final CaseStageGraph graph, final List<String> startStageIds) {
    final String name = Objects.requireNonNullElse(subProcess.getName(), "");
    final boolean alternative =
        Objects.requireNonNull(subProcess.getSingleExtensionElement(ZeebeStage.class))
            .isAlternative();
    final boolean start =
        !subProcess.triggeredByEvent() && startStageIds.contains(subProcess.getId());
    return new ExecutableStage(
        subProcess.getId(), name, alternative, start, graph.nextStageIds(subProcess));
  }
}

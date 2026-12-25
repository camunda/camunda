/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.element;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;

import io.camunda.zeebe.el.Expression;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/** Executable* prefix in order to avoid confusion with model API classes. */
public class ExecutableProcess extends ExecutableFlowElementContainer {

  private final Map<DirectBuffer, AbstractFlowElement> flowElements = new HashMap<>();
  private Expression defaultJobPriority;
  private boolean agentic;
  private ExecutableCase caseDefinition;
  private final Set<DirectBuffer> stageIds = new HashSet<>();

  public ExecutableProcess(final String id) {
    super(id);
    addFlowElement(this);
  }

  public Expression getDefaultJobPriority() {
    return defaultJobPriority;
  }

  public void setDefaultJobPriority(final Expression defaultJobPriority) {
    this.defaultJobPriority = defaultJobPriority;
  }

  public void addFlowElement(final AbstractFlowElement element) {
    flowElements.put(element.getId(), element);
  }

  public AbstractFlowElement getElementById(final DirectBuffer id) {
    return flowElements.get(id);
  }

  public AbstractFlowElement getElementById(final String id) {
    return flowElements.get(wrapString(id));
  }

  /**
   * Retrieve the executable element by its id and expected type.
   *
   * <p>To retrieve the multi-instance activity element itself, the {@link
   * ExecutableMultiInstanceBody} class type should be passed as the expected type.
   *
   * <p>To retrieve the inner element of a multi-instance activity, the expected type should be the
   * element type of the inner activity.
   *
   * @param id the id of the element
   * @param expectedType the expected type of the element
   */
  public <T extends ExecutableFlowElement> T getElementById(
      final String id, final Class<T> expectedType) {
    return getElementById(wrapString(id), expectedType);
  }

  public <T extends ExecutableFlowElement> T getElementById(
      final DirectBuffer id, final Class<T> expectedClass) {

    final var elementType =
        ExecutableMultiInstanceBody.class.isAssignableFrom(expectedClass)
            ? BpmnElementType.MULTI_INSTANCE_BODY
            : BpmnElementType.UNSPECIFIED;

    return getElementById(id, elementType, expectedClass);
  }

  public <T extends ExecutableFlowElement> T getElementById(
      final DirectBuffer id, final BpmnElementType elementType, final Class<T> expectedClass) {

    var element = flowElements.get(id);
    if (element == null) {
      return null;
    }

    if (element instanceof ExecutableMultiInstanceBody
        && elementType != BpmnElementType.MULTI_INSTANCE_BODY) {
      // the multi-instance body and the inner activity have the same element id
      final var multiInstanceBody = (ExecutableMultiInstanceBody) element;
      element = multiInstanceBody.getInnerActivity();
    }

    if (element.getElementType() != elementType && elementType != BpmnElementType.UNSPECIFIED) {
      throw new RuntimeException(
          String.format(
              "Expected element with id '%s' to be of type '%s', but it is of type '%s'",
              bufferAsString(id), elementType, element.getElementType()));
    }

    if (expectedClass.isAssignableFrom(element.getClass())) {
      return (T) element;
    } else {
      throw new RuntimeException(
          String.format(
              "Expected element with id '%s' to be instance of class '%s', but it is an instance of '%s'",
              bufferAsString(id),
              expectedClass.getSimpleName(),
              element.getClass().getSimpleName()));
    }
  }

  public Collection<AbstractFlowElement> getFlowElements() {
    return flowElements.values();
  }

  /**
   * A process is agentic when it contains at least one agent-marked element: a {@code serviceTask}
   * or {@code adHocSubProcess} carrying an explicit {@code zeebe:agentDefinition} marker, anywhere
   * in its element tree.
   *
   * @return {@code true} if this process was detected at deploy time to be agentic.
   */
  public boolean isAgentic() {
    return agentic;
  }

  /** Marks this process as agentic, detected at deploy time from an agent-marked element. */
  public void markAgentic() {
    agentic = true;
  }

  /**
   * @return the case definition if this process is marked with {@code zeebe:case}, otherwise {@code
   *     null}
   */
  public @Nullable ExecutableCase getCaseDefinition() {
    return caseDefinition;
  }

  public void setCaseDefinition(final ExecutableCase caseDefinition) {
    this.caseDefinition = caseDefinition;
    stageIds.clear();
    if (caseDefinition != null) {
      caseDefinition.stages().forEach(stage -> stageIds.add(wrapString(stage.elementId())));
    }
  }

  /**
   * @return {@code true} if this process is a case and the element with the given id is one of its
   *     stages
   */
  public boolean isStage(final DirectBuffer elementId) {
    return stageIds.contains(elementId);
  }

  /**
   * @return {@code true} if this process is marked with {@code zeebe:case}; a root instance of it
   *     is a case
   */
  public boolean isCase() {
    return caseDefinition != null;
  }
}

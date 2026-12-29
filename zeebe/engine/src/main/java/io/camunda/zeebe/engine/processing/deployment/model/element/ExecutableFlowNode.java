/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.element;

import io.camunda.zeebe.el.Expression;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionListenerEventType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class ExecutableFlowNode extends AbstractFlowElement {

  private final List<ExecutableSequenceFlow> incoming = new ArrayList<>();
  private final List<ExecutableSequenceFlow> outgoing = new ArrayList<>();

  private Optional<InputMappings> inputMappings = Optional.empty();
  private Optional<OutputMappings> outputMappings = Optional.empty();
  private ExecutionLimit executionLimit = ExecutionLimit.UNSET;

  private final List<ExecutionListener> executionListeners = new ArrayList<>();

  public ExecutableFlowNode(final String id) {
    super(id);
  }

  public ExecutionLimit getExecutionLimit() {
    return executionLimit;
  }

  public void setExecutionLimit(final ExecutionLimit executionLimit) {
    this.executionLimit = executionLimit;
  }

  public List<ExecutableSequenceFlow> getOutgoing() {
    return outgoing;
  }

  public void addOutgoing(final ExecutableSequenceFlow flow) {
    outgoing.add(flow);
  }

  public List<ExecutableSequenceFlow> getIncoming() {
    return incoming;
  }

  public void addIncoming(final ExecutableSequenceFlow flow) {
    incoming.add(flow);
  }

  public Optional<InputMappings> getInputMappings() {
    return inputMappings;
  }

  public void setInputMappings(final InputMappings inputMappings) {
    this.inputMappings = Optional.of(inputMappings);
  }

  public Optional<OutputMappings> getOutputMappings() {
    return outputMappings;
  }

  public void setOutputMappings(final OutputMappings outputMappings) {
    this.outputMappings = Optional.of(outputMappings);
  }

  /**
   * Secret references detected in this flow node's input mappings, keyed by the JSON pointer (RFC
   * 6901) of the leaf each secret belongs to (e.g. {@code /tokens/token}). Empty when no input
   * mapping references a secret.
   */
  public Map<String, Set<SecretReference>> getSecretReferences() {
    return inputMappings.map(InputMappings::secretReferences).orElse(Map.of());
  }

  /**
   * Cluster-variable references detected in this flow node's input mappings, keyed by the JSON
   * pointer (RFC 6901) of the leaf each reference belongs to (e.g. {@code /tokens/token}). Empty
   * when no input mapping references a cluster variable.
   */
  public Map<String, Set<ClusterVariableReference>> getClusterVariableReferences() {
    return inputMappings.map(InputMappings::clusterVariableReferences).orElse(Map.of());
  }

  public List<ExecutionListener> getBeforeAllExecutionListeners() {
    return executionListeners.stream()
        .filter(el -> el.getEventType() == ZeebeExecutionListenerEventType.beforeAll)
        .toList();
  }

  public List<ExecutionListener> getStartExecutionListeners() {
    return executionListeners.stream()
        .filter(el -> el.getEventType() == ZeebeExecutionListenerEventType.start)
        .toList();
  }

  public List<ExecutionListener> getEndExecutionListeners() {
    return executionListeners.stream()
        .filter(el -> el.getEventType() == ZeebeExecutionListenerEventType.end)
        .toList();
  }

  public List<ExecutionListener> getCancelExecutionListeners() {
    return executionListeners.stream()
        .filter(el -> el.getEventType() == ZeebeExecutionListenerEventType.cancel)
        .toList();
  }

  public boolean hasCancelExecutionListeners() {
    return executionListeners.stream()
        .anyMatch(el -> el.getEventType() == ZeebeExecutionListenerEventType.cancel);
  }

  public boolean hasExecutionListeners() {
    return !executionListeners.isEmpty();
  }

  public void addExecutionListener(
      final ZeebeExecutionListenerEventType eventType,
      final Expression type,
      final Expression retries,
      final Map<String, String> taskHeaders) {
    final var listener = new ExecutionListener();
    listener.setEventType(eventType);

    final var jobWorkerProperties = new JobWorkerProperties();
    jobWorkerProperties.setType(type);
    jobWorkerProperties.setRetries(retries);
    jobWorkerProperties.setTaskHeaders(taskHeaders);
    listener.setJobWorkerProperties(jobWorkerProperties);
    executionListeners.add(listener);
  }

  public void addExecutionListener(final ExecutionListener listener) {
    executionListeners.add(listener);
  }

  /**
   * Removes all {@code beforeAll} execution listeners from this flow node and returns them. Used
   * during multi-instance body transformation to re-attach them to the body.
   */
  public List<ExecutionListener> removeBeforeAllExecutionListeners() {
    final List<ExecutionListener> removed = getBeforeAllExecutionListeners();
    executionListeners.removeAll(removed);
    return removed;
  }
}

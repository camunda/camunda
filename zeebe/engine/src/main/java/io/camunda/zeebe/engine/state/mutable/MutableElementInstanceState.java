/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.instance.AwaitProcessInstanceResultMetadata;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue.ProcessInstanceCreationRuntimeInstructionValue;
import java.util.List;
import java.util.function.Consumer;
import org.agrona.DirectBuffer;

public interface MutableElementInstanceState extends ElementInstanceState {

  ElementInstance newInstance(long key, ProcessInstanceRecord value, ProcessInstanceIntent state);

  ElementInstance newInstance(
      ElementInstance parent, long key, ProcessInstanceRecord value, ProcessInstanceIntent state);

  void removeInstance(long key);

  void createInstance(ElementInstance instance);

  void updateInstance(ElementInstance scopeInstance);

  /**
   * Applies the modifier to the stored instance and writes it back. The modifier must not call
   * {@link #getInstanceState(long)}, which would overwrite the instance it is modifying.
   */
  void updateInstance(long key, Consumer<ElementInstance> modifier);

  void setAwaitResultRequestMetadata(
      long processInstanceKey, AwaitProcessInstanceResultMetadata metadata);

  /**
   * Increments the number that counts how often the given sequence flow has been taken.
   *
   * <p>The number helps to determine if a parallel gateway can be activated or not. It should be
   * incremented when one of the incoming sequence flows is taken.
   *
   * @param flowScopeKey the key of the flow scope that contains the gateway
   * @param gatewayElementId the element id of the gateway that is the target of the sequence flow
   * @param sequenceFlowElementId the element id of the sequence flow that is taken
   */
  void incrementNumberOfTakenSequenceFlows(
      final long flowScopeKey,
      final DirectBuffer gatewayElementId,
      final DirectBuffer sequenceFlowElementId);

  /**
   * Decrements the numbers that counts how often a sequence flow of the given gateway has been
   * taken.
   *
   * <p>The number helps to determine if a parallel gateway can be activated or not. It should be
   * decremented when the gateway is activated.
   *
   * @param flowScopeKey the key of the flow scope that contains the gateway
   * @param gatewayElementId the element id of the gateway
   */
  void decrementNumberOfTakenSequenceFlows(
      final long flowScopeKey, final DirectBuffer gatewayElementId);

  /**
   * Decrements the numbers that counts how often a sequence flow of the given gateway has been
   * taken.
   *
   * @param flowScopeKey the key of the flow scope that contains the gateway
   * @param gatewayElementId the element id of the gateway that is the target of the sequence flow
   * @param sequenceFlowElementId the element id of the sequence flow that is taken
   */
  void decrementNumberOfTakenSequenceFlows(
      final long flowScopeKey,
      final DirectBuffer gatewayElementId,
      final DirectBuffer sequenceFlowElementId);

  /**
   * Inserts a new reference from process instance key to process definition key.
   *
   * <p>This makes it possible to query for all process instances of a specific process definition
   * using {@link ElementInstanceState#getProcessInstanceKeysByDefinitionKey(long)}.
   *
   * @param processInstanceKey the key of the process instance to insert the reference for
   * @param processDefinitionKey the key of the process definition to insert the reference for
   */
  void insertProcessInstanceKeyByDefinitionKey(long processInstanceKey, long processDefinitionKey);

  /**
   * Deletes the reference between process instance key and process definition key.
   *
   * <p>This makes it possible to query for all process instances of a specific process definition
   * using {@link ElementInstanceState#getProcessInstanceKeysByDefinitionKey(long)}.
   *
   * @param processInstanceKey the key of the process instance to delete the reference for
   * @param processDefinitionKey the key of the process definition to delete the reference for
   */
  void deleteProcessInstanceKeyByDefinitionKey(long processInstanceKey, long processDefinitionKey);

  /**
   * Stores runtime instructions for the process instance with the given key.
   *
   * <p>This method is used to store runtime instructions during the creation of a process instance,
   * when the instance does not yet exist in the state.
   *
   * <p>It stores only the type and the element id of each instruction, as released event appliers
   * did, so it must keep doing so. Use {@link #addRuntimeInstructionsWithProcessIds} to also store
   * the process ids of a {@code STUB_CALL_ACTIVITIES} instruction.
   *
   * @param processInstanceKey the key of the process instance to which the runtime instructions
   *     belong
   * @param runtimeInstructions the list of runtime instructions to add
   */
  void addRuntimeInstructions(
      long processInstanceKey,
      List<ProcessInstanceCreationRuntimeInstructionValue> runtimeInstructions);

  /**
   * Like {@link #addRuntimeInstructions}, and additionally stores the process ids of each
   * instruction.
   *
   * @param processInstanceKey the key of the process instance to which the runtime instructions
   *     belong
   * @param runtimeInstructions the list of runtime instructions to add
   */
  void addRuntimeInstructionsWithProcessIds(
      long processInstanceKey,
      List<ProcessInstanceCreationRuntimeInstructionValue> runtimeInstructions);

  /**
   * Removes all runtime instructions associated with the given process instance key.
   *
   * <p>This should be called when the process instance is removed from state to prevent stale
   * runtime instructions from being evaluated after the instance no longer exists.
   *
   * @param processInstanceKey the key of the process instance whose runtime instructions should be
   *     removed
   */
  void removeRuntimeInstructions(long processInstanceKey);

  /**
   * Inserts a mapping from business id to process instance key. This is used to enforce uniqueness
   * of business id per process definition (scoped by tenant, across versions).
   *
   * @param businessId the business id
   * @param processDefinitionId the process definition id
   * @param tenantId the tenant id
   * @param processInstanceKey the process instance key
   */
  void insertProcessInstanceKeyByBusinessId(
      String businessId, String processDefinitionId, String tenantId, long processInstanceKey);

  /**
   * Deletes the mapping from business id to process instance key. This is used to enforce
   * uniqueness of business id per process definition (scoped by tenant, across versions).
   *
   * @param businessId the business id
   * @param processDefinitionId the process definition id
   * @param tenantId the tenant id
   * @param processInstanceKey the process instance key
   */
  void deleteProcessInstanceKeyMappingByBusinessId(
      String businessId, String processDefinitionId, String tenantId, long processInstanceKey);

  /**
   * Increments the loop-detection activation counter for the given element within the given process
   * instance.
   *
   * @param processInstanceKey the key of the process instance
   * @param elementId the BPMN element id of the element being activated
   */
  void incrementElementActivationCounter(long processInstanceKey, DirectBuffer elementId);

  /**
   * Increments the loop-detection activation counter of the multi-instance body of the given
   * element within the given process instance.
   *
   * @param processInstanceKey the key of the process instance
   * @param elementId the BPMN element id of the multi-instance activity
   */
  void incrementMultiInstanceBodyActivationCounter(long processInstanceKey, DirectBuffer elementId);

  void recordEmptyMultiInstanceBodyBreach(long processInstanceKey, DirectBuffer elementId);

  void recordElementActivationBreach(long processInstanceKey, DirectBuffer elementId);

  /**
   * Deletes all element activation counters that belong to the given process instance. Called when
   * the process instance ends to avoid leaking state.
   *
   * @param processInstanceKey the key of the process instance whose counters should be removed
   */
  void deleteAllElementActivationCounters(long processInstanceKey);
}

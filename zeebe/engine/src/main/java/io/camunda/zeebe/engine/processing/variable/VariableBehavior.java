/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.variable;

import io.camunda.zeebe.engine.processing.Rejection;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnConditionalBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnConditionalBehavior.VariableEvent;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.VariableState;
import io.camunda.zeebe.engine.state.variable.DocumentEntry;
import io.camunda.zeebe.engine.state.variable.IndexedDocument;
import io.camunda.zeebe.engine.state.variable.VariableInstance;
import io.camunda.zeebe.engine.util.validation.NestingDepthValidator;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.util.Either;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

/**
 * A behavior which allows processors to mutate the variable state. Use this anywhere where you
 * would want to set a variable during processing.
 *
 * <p>Note that for {@link io.camunda.zeebe.engine.state.EventApplier}, you should just use the
 * mutable state directly.
 */
@NullMarked
public final class VariableBehavior {

  private static final long NO_STAMPED_SCOPE = -1L;

  private final VariableState variableState;
  private final ElementInstanceState elementInstanceState;

  /** The scope whose type {@link #variableRecord} carries; reset at the start of each call. */
  private long stampedScopeKey = NO_STAMPED_SCOPE;

  private final StateWriter stateWriter;
  private final BpmnConditionalBehavior conditionalBehavior;
  private final KeyGenerator keyGenerator;

  private final IndexedDocument indexedDocument = new IndexedDocument();
  private final VariableRecord variableRecord = new VariableRecord();
  private final VariableSourceRecord variableSourceRecord;

  public VariableBehavior(
      final VariableState variableState,
      final ElementInstanceState elementInstanceState,
      final StateWriter stateWriter,
      final BpmnConditionalBehavior conditionalBehavior,
      final KeyGenerator keyGenerator) {
    this.variableState = variableState;
    this.elementInstanceState = elementInstanceState;
    this.stateWriter = stateWriter;
    this.conditionalBehavior = conditionalBehavior;
    this.keyGenerator = keyGenerator;
    variableSourceRecord = VariableSourceRecord.none();
  }

  public VariableBehavior(
      final VariableState variableState,
      final ElementInstanceState elementInstanceState,
      final StateWriter stateWriter,
      final BpmnConditionalBehavior conditionalBehavior,
      final KeyGenerator keyGenerator,
      final VariableSourceRecord variableSourceRecord) {
    this.variableState = variableState;
    this.elementInstanceState = elementInstanceState;
    this.stateWriter = stateWriter;
    this.conditionalBehavior = conditionalBehavior;
    this.keyGenerator = keyGenerator;
    this.variableSourceRecord = variableSourceRecord;
  }

  public VariableBehavior withVariableSource(final VariableSourceRecord source) {
    return new VariableBehavior(
        variableState,
        elementInstanceState,
        stateWriter,
        conditionalBehavior,
        keyGenerator,
        source);
  }

  /**
   * Merges the given document directly on the given scope key.
   *
   * <p>If any variable from the document already exists on the current scope, a {@code
   * Variable.UPDATED} record is produced as a follow up event.
   *
   * <p>For all variables from the document which do not exist in the current scope, a {@code
   * Variable.CREATED} record is produced as a follow up event.
   *
   * @param scopeKey the scope key for each variable
   * @param processDefinitionKey the process key to be associated with each variable
   * @param processInstanceKey the process instance key to be associated with each variable
   * @param rootProcessInstanceKey the associated root process instance key
   * @param storageOrdinal the storage ordinal for the variable
   * @param bpmnProcessId the BPMN process ID to be associated with each variable
   * @param tenantId the tenant ID to be associated with each variable
   * @param document the document to merge
   */
  public void mergeLocalDocument(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document)
      throws VariableValidationException {
    mergeLocalDocument(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        document,
        variableSourceRecord);
  }

  /**
   * Merges the given document as in {@link #mergeLocalDocument(long, long, long, long, int,
   * DirectBuffer, String, DirectBuffer)}, but records the given source instead of the source of
   * this behavior.
   *
   * @param source the source of the written variables, read before this method returns
   */
  public void mergeLocalDocument(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document,
      final VariableSourceRecord source)
      throws VariableValidationException {
    validateBuffer(scopeKey, document);
    indexedDocument.index(document);
    if (indexedDocument.isEmpty()) {
      return;
    }
    stampedScopeKey = NO_STAMPED_SCOPE;
    variableRecord
        .setScopeKey(scopeKey)
        .setProcessDefinitionKey(processDefinitionKey)
        .setProcessInstanceKey(processInstanceKey)
        .setRootProcessInstanceKey(rootProcessInstanceKey)
        .setStorageOrdinal(storageOrdinal)
        .setBpmnProcessId(bpmnProcessId)
        .setTenantId(tenantId)
        .setSource(source);
    final List<VariableEvent> variableEvents = new ArrayList<>();
    for (final DocumentEntry entry : indexedDocument) {
      applyEntryToRecord(entry);
      final Optional<VariableEvent> variableEvent = setLocalVariable(variableRecord);
      variableEvent.ifPresent(variableEvents::add);
    }

    conditionalBehavior.evaluateConditionals(processInstanceKey, variableEvents);
  }

  /**
   * Merges the given document, propagating its changes from the bottom to the top of the scope
   * hierarchy.
   *
   * <p>Starting at the given {@code scopeKey}, it will overwrite any variables that exist in that
   * scope with the corresponding values from the given document. Variables that were not set
   * because they did not exist in the current scope are collected as a sub document, which will
   * then be merged with the parent scope, recursively, until there are no more. If we reach a scope
   * with no parent, then any remaining variables are created there.
   *
   * <p>If any variable from the document already exists on the current scope, it overrides the
   * variable and produces a {@code Variable.UPDATED} record as a follow up event. If the variable
   * value is the same, it does not produce an event and does not propagate the variable to the
   * parent scope.
   *
   * <p>For all variables from the document which do not exist in the current scope, a {@code
   * Variable.CREATED} record is produced as a follow up event.
   *
   * @param scopeKey the scope key for each variable
   * @param processDefinitionKey the process key to be associated with each variable
   * @param processInstanceKey the process instance key to be associated with each variable
   * @param rootProcessInstanceKey the root process instance key to be associated with each variable
   * @param storageOrdinal the storage ordinal for the variable
   * @param document the document to merge
   */
  public void mergeDocument(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document)
      throws VariableValidationException {
    mergeDocument(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        document,
        variableSourceRecord);
  }

  /**
   * Merges the given document as in {@link #mergeDocument(long, long, long, long, int,
   * DirectBuffer, String, DirectBuffer)}, but records the given source instead of the source of
   * this behavior.
   *
   * @param source the source of the written variables, read before this method returns
   */
  public void mergeDocument(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document,
      final VariableSourceRecord source)
      throws VariableValidationException {
    mergeDocument(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        document,
        source,
        false);
  }

  /**
   * Merges the given document as in {@link #mergeDocument(long, long, long, long, int,
   * DirectBuffer, String, DirectBuffer)}, but propagates variables with the same value as the given
   * scope to the parent scope.
   *
   * <p>This behavior is used for multi-instance activities and activities without output mappings,
   * to ensure that variables are propagated to the parent scope even if they have not changed. See
   * more details in <a href="https://github.com/camunda/camunda/issues/55491">#55491</a>.
   *
   * @see #mergeDocument(long, long, long, long, int, DirectBuffer, String, DirectBuffer)
   */
  public void mergeDocumentWithPropagationOfUnmodifiedVariable(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document)
      throws VariableValidationException {
    mergeDocumentWithPropagationOfUnmodifiedVariable(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        document,
        variableSourceRecord);
  }

  /**
   * Merges the given document as in {@link #mergeDocumentWithPropagationOfUnmodifiedVariable(long,
   * long, long, long, int, DirectBuffer, String, DirectBuffer)}, but records the given source
   * instead of the source of this behavior.
   *
   * @param source the source of the written variables, read before this method returns
   */
  public void mergeDocumentWithPropagationOfUnmodifiedVariable(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document,
      final VariableSourceRecord source)
      throws VariableValidationException {
    mergeDocument(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        document,
        source,
        true);
  }

  private void mergeDocument(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer document,
      final VariableSourceRecord source,
      final boolean propagateUnmodifiedVariableInScope)
      throws VariableValidationException {
    validateBuffer(scopeKey, document);
    indexedDocument.index(document);
    if (indexedDocument.isEmpty()) {
      return;
    }
    long currentScope = scopeKey;
    long parentScope;
    final List<VariableEvent> variableEvents = new ArrayList<>();

    stampedScopeKey = NO_STAMPED_SCOPE;
    variableRecord
        .setProcessDefinitionKey(processDefinitionKey)
        .setProcessInstanceKey(processInstanceKey)
        .setRootProcessInstanceKey(rootProcessInstanceKey)
        .setStorageOrdinal(storageOrdinal)
        .setBpmnProcessId(bpmnProcessId)
        .setTenantId(tenantId)
        .setSource(source);
    while ((parentScope = variableState.getParentScopeKey(currentScope)) > 0) {
      final Iterator<DocumentEntry> entryIterator = indexedDocument.iterator();

      variableRecord.setScopeKey(currentScope);
      while (entryIterator.hasNext()) {
        final DocumentEntry entry = entryIterator.next();
        final VariableInstance variableInstance =
            variableState.getVariableInstanceLocal(currentScope, entry.getName());

        if (variableInstance == null) {
          continue;
        }

        final boolean valueChanged = !variableInstance.getValue().equals(entry.getValue());
        if (valueChanged) {
          applyEntryToRecord(entry);
          stampScopeType(variableRecord);
          stateWriter.appendFollowUpEvent(
              variableInstance.getKey(), VariableIntent.UPDATED, variableRecord);
          variableEvents.add(
              new VariableEvent(currentScope, VariableIntent.UPDATED, variableRecord.getName()));
        }

        // The propagation stops at the first scope where the variable exists. But we have
        // exceptions for compatibility reasons with existing processes. If the scope is a
        // multi-instance activity or the element has no output mappings, we propagate an
        // unmodified variable to the parent scope. More details in
        // https://github.com/camunda/camunda/issues/55491.
        final boolean shouldPropagateToParent =
            !valueChanged && scopeKey == currentScope && propagateUnmodifiedVariableInScope;
        if (!shouldPropagateToParent) {
          // Remove the entry from the document to avoid propagating it to the parent scope.
          entryIterator.remove();
        }
      }

      currentScope = parentScope;
    }

    variableRecord.setScopeKey(currentScope);
    // For the remaining entries in the document, we create new variables in the parent scope
    for (final DocumentEntry entry : indexedDocument) {
      applyEntryToRecord(entry);
      final Optional<VariableEvent> variableEvent = setLocalVariable(variableRecord);
      variableEvent.ifPresent(variableEvents::add);
    }

    conditionalBehavior.evaluateConditionals(processInstanceKey, variableEvents);
  }

  /**
   * Publishes a follow up event to create or update the variable with name {@code name} on the
   * given scope with key {@code scopeKey}, with additional {@code processDefinitionKey} and {@code
   * processInstanceKey} context.
   *
   * <p>If the scope is the process instance itself, then {@code scopeKey} should be equal to {@code
   * processInstanceKey}.
   *
   * @param scopeKey the key of the scope on which to set the variable
   * @param processDefinitionKey the associated process key
   * @param processInstanceKey the associated process instance key
   * @param rootProcessInstanceKey the associated root process instance key
   * @param storageOrdinal the storage ordinal for the variable
   * @param name a buffer containing only the name of the variable
   * @param value a buffer containing the value of the variable as MessagePack
   * @param valueOffset the offset of the value in the {@code value} buffer
   * @param valueLength the length of the value in the {@code value} buffer
   */
  public void setLocalVariable(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer name,
      final DirectBuffer value,
      final int valueOffset,
      final int valueLength) {
    setLocalVariable(
        scopeKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        name,
        value,
        valueOffset,
        valueLength,
        variableSourceRecord);
  }

  /**
   * Sets the variable as in {@link #setLocalVariable(long, long, long, long, int, DirectBuffer,
   * String, DirectBuffer, DirectBuffer, int, int)}, but records the given source instead of the
   * source of this behavior.
   *
   * @param source the source of the written variable, read before this method returns
   */
  public void setLocalVariable(
      final long scopeKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int storageOrdinal,
      final DirectBuffer bpmnProcessId,
      final String tenantId,
      final DirectBuffer name,
      final DirectBuffer value,
      final int valueOffset,
      final int valueLength,
      final VariableSourceRecord source) {

    stampedScopeKey = NO_STAMPED_SCOPE;
    variableRecord
        .setScopeKey(scopeKey)
        .setProcessDefinitionKey(processDefinitionKey)
        .setProcessInstanceKey(processInstanceKey)
        .setRootProcessInstanceKey(rootProcessInstanceKey)
        .setStorageOrdinal(storageOrdinal)
        .setBpmnProcessId(bpmnProcessId)
        .setTenantId(tenantId)
        .setSource(source)
        .setName(name)
        .setValue(value, valueOffset, valueLength);

    final Optional<VariableEvent> variableEvent = setLocalVariable(variableRecord);
    final var variableEvents = variableEvent.map(List::of).orElseGet(List::of);

    conditionalBehavior.evaluateConditionals(processInstanceKey, variableEvents);
  }

  private Optional<VariableEvent> setLocalVariable(final VariableRecord record) {
    Optional<VariableEvent> event = Optional.empty();
    final VariableInstance variableInstance =
        variableState.getVariableInstanceLocal(record.getScopeKey(), record.getNameBuffer());
    if (variableInstance == null) {
      final long key = keyGenerator.nextKey();
      stampScopeType(record);
      stateWriter.appendFollowUpEvent(key, VariableIntent.CREATED, record);
      event =
          Optional.of(
              new VariableEvent(record.getScopeKey(), VariableIntent.CREATED, record.getName()));
    } else if (!variableInstance.getValue().equals(record.getValueBuffer())) {
      stampScopeType(record);
      stateWriter.appendFollowUpEvent(variableInstance.getKey(), VariableIntent.UPDATED, record);
      event =
          Optional.of(
              new VariableEvent(record.getScopeKey(), VariableIntent.UPDATED, record.getName()));
    }

    return event;
  }

  /**
   * Sets the BPMN element type of the record's scope just before a record is written, so scopes
   * that write no record cost no lookup. The type is looked up once per scope within one call.
   */
  private void stampScopeType(final VariableRecord record) {
    final long scopeKey = record.getScopeKey();
    if (scopeKey == stampedScopeKey) {
      return;
    }
    final BpmnElementType type = elementInstanceState.getInstanceBpmnElementType(scopeKey);
    record.setScopeBpmnElementType(type == null ? BpmnElementType.UNSPECIFIED : type);
    stampedScopeKey = scopeKey;
  }

  private void applyEntryToRecord(final DocumentEntry entry) {
    variableRecord.setName(entry.getName()).setValue(entry.getValue());
  }

  /**
   * Validates the given variable buffer. This is exposed for clients that need validation upfront
   * or are not using {@code mergeDocument}/{@code mergeLocalDocument}.
   *
   * @param variableBuffer buffer to validate
   * @return Either with Rejection if validation fails, or Void if validation succeeds
   */
  public Either<Rejection, Void> validateVariables(final DirectBuffer variableBuffer) {
    return NestingDepthValidator.validate(variableBuffer)
        .mapLeft(
            failure ->
                new Rejection(
                    RejectionType.INVALID_ARGUMENT,
                    "Failed to validate variables: " + failure.getMessage()));
  }

  private void validateBuffer(final long scopeKey, final DirectBuffer variableBuffer)
      throws VariableValidationException {
    final Either<Failure, Void> validate = NestingDepthValidator.validate(variableBuffer);
    if (validate.isLeft()) {
      throw new VariableValidationException(
          String.format(
              "Failed to validate variable document in scope %d: %s",
              scopeKey, validate.getLeft().getMessage()));
    }
  }
}

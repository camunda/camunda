/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.variable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.el.ExpressionLanguage;
import io.camunda.zeebe.el.ExpressionLanguageFactory;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnConditionalBehavior;
import io.camunda.zeebe.engine.processing.bpmn.clock.ZeebeFeelEngineClock;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.expression.ScopedEvaluationContext;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.immutable.VariableState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.mutable.MutableVariableState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.engine.util.RecordingTypedEventWriter;
import io.camunda.zeebe.engine.util.RecordingTypedEventWriter.RecordedEvent;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableRecordValueAssert;
import io.camunda.zeebe.test.util.MsgPackUtil;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(ProcessingStateExtension.class)
final class VariableBehaviorTest {

  private static final ExpressionLanguage EXPRESSION_LANGUAGE =
      ExpressionLanguageFactory.createExpressionLanguage(
          new ZeebeFeelEngineClock(InstantSource.system()));
  private static final ScopedEvaluationContext DEFAULT_CONTEXT_LOOKUP =
      variableName -> Either.left(null);

  private final RecordingTypedEventWriter eventWriter = new RecordingTypedEventWriter();

  @SuppressWarnings("unused") // injected by the extension
  private MutableProcessingState processingState;

  private MutableVariableState state;
  private VariableBehavior behavior;

  @BeforeEach
  void beforeEach() {
    final var eventAppliers = new EventAppliers();
    eventAppliers.registerEventAppliers(processingState);
    final var stateWriter = new EventApplyingStateWriter(eventWriter, eventAppliers);
    final ExpressionProcessor expressionProcessor =
        new ExpressionProcessor(
            EXPRESSION_LANGUAGE,
            DEFAULT_CONTEXT_LOOKUP,
            EngineConfiguration.DEFAULT_EXPRESSION_EVALUATION_TIMEOUT);
    // commandWriter is never called in tests, so we can pass null
    final var conditionalBehavior =
        new BpmnConditionalBehavior(
            processingState, null, expressionProcessor, EXPRESSION_LANGUAGE);

    state = processingState.getVariableState();
    behavior =
        new VariableBehavior(
            state,
            processingState.getElementInstanceState(),
            stateWriter,
            conditionalBehavior,
            processingState.getKeyGenerator());
  }

  @Test
  void shouldMergeLocalDocument() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long childFooKey = 3;
    final long rootKey = 4;
    final int storageOrdinal = 5;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of("foo", "bar", "baz", "buz");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(childFooKey, childScopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("baz")
                  .hasValue("\"buz\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            },
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(childFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldNotMergeLocalDocumentIfEmpty() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long scopeKey = 1;
    final long rootKey = 2;
    final int storageOrdinal = 3;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of();
    setVariable(2, scopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.mergeLocalDocument(
        scopeKey,
        processDefinitionKey,
        scopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    assertThat(getFollowUpEvents()).isEmpty();
  }

  @Test
  void shouldMergeDocumentWithoutPropagatingMoreThanOnce() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long parentScopeKey = 2;
    final long childScopeKey = 3;
    final long parentFooKey = 4;
    final int storageOrdinal = 5;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of("foo", "bar");
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(parentScopeKey, rootScopeKey);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(parentFooKey, parentScopeKey, processDefinitionKey, "foo", "qux");
    setVariable(5, rootScopeKey, processDefinitionKey, "foo", "biz");

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(parentFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(parentScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldMergeDocumentPropagatingToRoot() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long parentScopeKey = 2;
    final long childScopeKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of("foo", "bar", "buz", "baz");
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(parentScopeKey, rootScopeKey);
    state.createScope(childScopeKey, parentScopeKey);

    // when
    behavior.mergeDocument(
        childScopeKey,
        rootScopeKey,
        processDefinitionKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(rootScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            },
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("buz")
                  .hasValue("\"baz\"")
                  .hasScopeKey(rootScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldMergeDocumentWithoutUpdatingUnmodifiedVariable() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long parentScopeKey = 2;
    final long childScopeKey = 3;
    final int storageOrdinal = 4;
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final Map<String, Object> document = Map.of("foo", "bar", "buz", "baz");
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(parentScopeKey, rootScopeKey);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(4, rootScopeKey, processDefinitionKey, "foo", "bar");

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("buz")
                  .hasValue("\"baz\"")
                  .hasScopeKey(rootScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldMergeDocumentWithoutPropagatingExistingVariables() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long childFooKey = 3;
    final long rootKey = 5;
    final int storageOrdinal = 6;
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final Map<String, Object> document = Map.of("foo", "bar");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(childFooKey, childScopeKey, processDefinitionKey, "foo", "qux");
    setVariable(4, parentScopeKey, processDefinitionKey, "foo", "biz");

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(childFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldNotMergeDocumentIfEmpty() throws VariableValidationException {
    // given
    final int processDefinitionKey = 1;
    final int parentScopeKey = 1;
    final int childScopeKey = 2;
    final long rootKey = 5;
    final int storageOrdinal = 6;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of();
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(3, parentScopeKey, processDefinitionKey, "foo", "qux");
    setVariable(4, childScopeKey, processDefinitionKey, "foo", "bar");

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).isEmpty();
  }

  @Test
  void shouldCreateLocalVariable() {
    // given
    final int processDefinitionKey = 1;
    final int parentScopeKey = 1;
    final int childScopeKey = 2;
    final int rootProcessInstanceKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer variableName = BufferUtil.wrapString("foo");
    final DirectBuffer variableValue = packString("bar");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);

    // when
    behavior.setLocalVariable(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        variableName,
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootProcessInstanceKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldUpdateLocalVariable() {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long parentFooKey = 3;
    final long rootProcessInstanceKey = 4;
    final int storageOrdinal = 5;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer variableName = BufferUtil.wrapString("foo");
    final DirectBuffer variableValue = packString("bar");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(parentFooKey, parentScopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.setLocalVariable(
        parentScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        variableName,
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(parentFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(parentScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootProcessInstanceKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldNotUpdateUnmodifiedVariables() {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long parentFooKey = 3;
    final long rootProcessInstanceKey = 4;
    final int storageOrdinal = 5;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer variableName = BufferUtil.wrapString("foo");
    final DirectBuffer variableValue = packString("bar");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    setVariable(parentFooKey, parentScopeKey, processDefinitionKey, "foo", "bar");

    // when
    behavior.setLocalVariable(
        parentScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        variableName,
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).isEmpty();
  }

  @Test
  void shouldAssignCustomTenantOnCreateLocalVariable() {
    // given
    final var tenantId = "foo";

    final int processDefinitionKey = 1;
    final int parentScopeKey = 1;
    final int childScopeKey = 2;
    final int rootProcessInstanceKey = 3;
    final int storageOrdinal = 4;

    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final DirectBuffer variableName = BufferUtil.wrapString("foo");
    final DirectBuffer variableValue = packString("bar");

    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);

    // when
    behavior.setLocalVariable(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        variableName,
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootProcessInstanceKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldAssignCustomTenantOnUpdateLocalVariable() {
    // given
    final var tenantId = "foo";

    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long parentFooKey = 3;
    final long rootProcessInstanceKey = 4;
    final int storageOrdinal = 5;

    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final DirectBuffer variableName = BufferUtil.wrapString("foo");
    final DirectBuffer variableValue = packString("bar");

    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);

    setVariable(parentFooKey, parentScopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.setLocalVariable(
        parentScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootProcessInstanceKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        variableName,
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(parentFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(parentScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootProcessInstanceKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldAssignCustomTenantOnMergeLocalDocument() throws VariableValidationException {
    // given
    final var tenantId = "foo";

    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long childFooKey = 3;
    final long rootKey = 4;
    final int storageOrdinal = 5;

    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final Map<String, Object> document = Map.of("foo", "bar", "baz", "buz");

    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);

    setVariable(childFooKey, childScopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("baz")
                  .hasValue("\"buz\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            },
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              assertThat(event.key).isEqualTo(childFooKey);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(childScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(parentScopeKey)
                  .hasRootProcessInstanceKey(rootKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @Test
  void shouldAssignCustomTenantOnMergeDocument() throws VariableValidationException {
    // given
    final var tenantId = "foo";

    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long parentScopeKey = 2;
    final long childScopeKey = 3;
    final int storageOrdinal = 4;

    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final Map<String, Object> document = Map.of("foo", "bar", "buz", "baz");

    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(parentScopeKey, rootScopeKey);
    state.createScope(childScopeKey, parentScopeKey);

    setVariable(123456L, parentScopeKey, processDefinitionKey, "foo", "qux");

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("buz")
                  .hasValue("\"baz\"")
                  .hasScopeKey(rootScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            },
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasValue("\"bar\"")
                  .hasScopeKey(parentScopeKey)
                  .hasProcessDefinitionKey(processDefinitionKey)
                  .hasProcessInstanceKey(rootScopeKey)
                  .hasRootProcessInstanceKey(rootScopeKey)
                  .hasStorageOrdinal(storageOrdinal)
                  .hasBpmnProcessId("process")
                  .hasTenantId(tenantId);
            });
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldMergeDocumentWithVariableSource(final boolean isApiSource)
      throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long parentScopeKey = 2;
    final long childScopeKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of("foo", "bar");
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(parentScopeKey, rootScopeKey);
    state.createScope(childScopeKey, parentScopeKey);
    final var variableSource =
        isApiSource ? VariableSourceRecord.api() : VariableSourceRecord.none();
    final var behavior = this.behavior.withVariableSource(variableSource);

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(1);
    final var event = events.getFirst();
    assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
    VariableRecordValueAssert.assertThat(event.value)
        .hasName("foo")
        .hasValue("\"bar\"")
        .hasScopeKey(rootScopeKey)
        .hasProcessDefinitionKey(processDefinitionKey)
        .hasProcessInstanceKey(rootScopeKey)
        .hasRootProcessInstanceKey(rootScopeKey)
        .hasStorageOrdinal(storageOrdinal)
        .hasBpmnProcessId("process")
        .hasSource(variableSource);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldMergeLocalDocumentWithVariableSource(final boolean isApiSource)
      throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long rootKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final Map<String, Object> document = Map.of("foo", "bar");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    final var variableSource =
        isApiSource ? VariableSourceRecord.api() : VariableSourceRecord.none();
    final var behavior = this.behavior.withVariableSource(variableSource);

    // when
    behavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(document));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(1);
    final var event = events.getFirst();
    assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
    VariableRecordValueAssert.assertThat(event.value)
        .hasName("foo")
        .hasValue("\"bar\"")
        .hasScopeKey(childScopeKey)
        .hasProcessDefinitionKey(processDefinitionKey)
        .hasProcessInstanceKey(parentScopeKey)
        .hasRootProcessInstanceKey(rootKey)
        .hasStorageOrdinal(storageOrdinal)
        .hasBpmnProcessId("process")
        .hasTenantId(tenantId)
        .hasSource(variableSource);
  }

  @Test
  void shouldMergeLocalDocumentWithSourcePerWrite() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long rootKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    final var source = jobCompletionSource();

    // when
    behavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("foo", "bar")),
        source);

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(1);
    VariableRecordValueAssert.assertThat(events.getFirst().value)
        .hasName("foo")
        .hasScopeKey(childScopeKey)
        .hasSource(source);
  }

  @Test
  void shouldMergeDocumentWithSourcePerWrite() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long childScopeKey = 2;
    final long childFooKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, rootScopeKey);
    setVariable(childFooKey, childScopeKey, processDefinitionKey, "foo", "old");
    final var source = jobCompletionSource();

    // when
    behavior.mergeDocument(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("foo", "new", "baz", "buz")),
        source);

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events)
        .satisfiesExactlyInAnyOrder(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.UPDATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("foo")
                  .hasScopeKey(childScopeKey)
                  .hasSource(source);
            },
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              VariableRecordValueAssert.assertThat(event.value)
                  .hasName("baz")
                  .hasScopeKey(rootScopeKey)
                  .hasSource(source);
            });
  }

  @Test
  void shouldMergeDocumentWithPropagationOfUnmodifiedVariableWithSourcePerWrite()
      throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long rootScopeKey = 1;
    final long childScopeKey = 2;
    final long childFooKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    state.createScope(rootScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, rootScopeKey);
    setVariable(childFooKey, childScopeKey, processDefinitionKey, "foo", "bar");
    final var source = jobCompletionSource();

    // when
    behavior.mergeDocumentWithPropagationOfUnmodifiedVariable(
        childScopeKey,
        processDefinitionKey,
        rootScopeKey,
        rootScopeKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("foo", "bar")),
        source);

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().intent).isEqualTo(VariableIntent.CREATED);
    VariableRecordValueAssert.assertThat(events.getFirst().value)
        .hasName("foo")
        .hasScopeKey(rootScopeKey)
        .hasSource(source);
  }

  @Test
  void shouldKeepOwnSourceAfterWriteWithOtherSource() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long rootKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    final var ownSource = VariableSourceRecord.api();
    final var ownSourceBehavior = behavior.withVariableSource(ownSource);
    ownSourceBehavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("foo", "bar")),
        jobCompletionSource());

    // when
    ownSourceBehavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("baz", "buz")));

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(2);
    VariableRecordValueAssert.assertThat(events.get(0).value)
        .hasName("foo")
        .hasSource(jobCompletionSource());
    VariableRecordValueAssert.assertThat(events.get(1).value).hasName("baz").hasSource(ownSource);
  }

  @Test
  void shouldNotKeepSourceOfPreviousWriteOnSetLocalVariable() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long rootKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer variableValue = packString("buz");
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);
    behavior.mergeLocalDocument(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        MsgPackUtil.asMsgPack(Map.of("foo", "bar")),
        jobCompletionSource());

    // when
    behavior.setLocalVariable(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        BufferUtil.wrapString("baz"),
        variableValue,
        0,
        variableValue.capacity());

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(2);
    VariableRecordValueAssert.assertThat(events.get(1).value)
        .hasName("baz")
        .hasSource(VariableSourceRecord.none());
  }

  @Test
  void shouldSetLocalVariableWithSourcePerWrite() throws VariableValidationException {
    // given
    final long processDefinitionKey = 1;
    final long parentScopeKey = 1;
    final long childScopeKey = 2;
    final long rootKey = 3;
    final int storageOrdinal = 4;
    final DirectBuffer bpmnProcessId = BufferUtil.wrapString("process");
    final String tenantId = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    final DirectBuffer variableValue = packString("buz");
    final var source = jobCompletionSource();
    state.createScope(parentScopeKey, VariableState.NO_PARENT);
    state.createScope(childScopeKey, parentScopeKey);

    // when
    behavior.setLocalVariable(
        childScopeKey,
        processDefinitionKey,
        parentScopeKey,
        rootKey,
        storageOrdinal,
        bpmnProcessId,
        tenantId,
        BufferUtil.wrapString("baz"),
        variableValue,
        0,
        variableValue.capacity(),
        source);

    // then
    final List<RecordedEvent<VariableRecordValue>> events = getFollowUpEvents();
    assertThat(events).hasSize(1);
    VariableRecordValueAssert.assertThat(events.get(0).value)
        .hasName("baz")
        .hasScopeKey(childScopeKey)
        .hasSource(source);
  }

  private static VariableSourceRecord jobCompletionSource() {
    return new VariableSourceRecord()
        .setType(VariableOperationType.JOB_COMPLETION)
        .setElementInstanceKey(7)
        .setElementId("task");
  }

  @SuppressWarnings("unchecked")
  private List<RecordedEvent<VariableRecordValue>> getFollowUpEvents() {
    return eventWriter.getEvents().stream()
        .filter(e -> e.value instanceof VariableRecordValue)
        .map(e -> (RecordedEvent<VariableRecordValue>) e)
        .collect(Collectors.toList());
  }

  @SuppressWarnings("SameParameterValue")
  private void setVariable(
      final long key,
      final long scopeKey,
      final long processDefinitionKey,
      final String name,
      final String value) {
    final DirectBuffer nameBuffer = BufferUtil.wrapString(name);
    state.setVariableLocal(key, scopeKey, processDefinitionKey, nameBuffer, packString(value));
  }

  private DirectBuffer packString(final String value) {
    return MsgPackUtil.encodeMsgPack(b -> b.packString(value));
  }

  @Test
  void shouldStampUserTaskScopeTypeOnLocalVariable() {
    // given
    final long processInstanceKey = 1;
    final long userTaskKey = 2;
    final DirectBuffer variableValue = packString("bar");
    final var elementInstanceState = processingState.getElementInstanceState();
    elementInstanceState.newInstance(
        processInstanceKey,
        new ProcessInstanceRecord()
            .setElementId("process")
            .setBpmnProcessId("process")
            .setProcessInstanceKey(processInstanceKey)
            .setFlowScopeKey(-1L)
            .setProcessDefinitionKey(1L)
            .setBpmnElementType(BpmnElementType.PROCESS),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        elementInstanceState.getInstance(processInstanceKey),
        userTaskKey,
        new ProcessInstanceRecord()
            .setElementId("userTask")
            .setBpmnProcessId("process")
            .setProcessInstanceKey(processInstanceKey)
            .setFlowScopeKey(processInstanceKey)
            .setProcessDefinitionKey(1L)
            .setBpmnElementType(BpmnElementType.USER_TASK),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    behavior.setLocalVariable(
        userTaskKey,
        1,
        processInstanceKey,
        processInstanceKey,
        0,
        BufferUtil.wrapString("process"),
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        BufferUtil.wrapString("foo"),
        variableValue,
        0,
        variableValue.capacity());

    // then
    assertThat(getFollowUpEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              assertThat(event.value.getScopeKey()).isEqualTo(userTaskKey);
              assertThat(event.value.getScopeBpmnElementType())
                  .isEqualTo(BpmnElementType.USER_TASK);
            });
  }

  @Test
  void shouldLeaveScopeTypeUnspecifiedWhenScopeIsUnknown() {
    // given
    final long processInstanceKey = 1;
    final long unknownScopeKey = 2;
    final DirectBuffer variableValue = packString("bar");
    state.createScope(processInstanceKey, VariableState.NO_PARENT);
    state.createScope(unknownScopeKey, processInstanceKey);

    // when
    behavior.setLocalVariable(
        unknownScopeKey,
        1,
        processInstanceKey,
        processInstanceKey,
        0,
        BufferUtil.wrapString("process"),
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        BufferUtil.wrapString("foo"),
        variableValue,
        0,
        variableValue.capacity());

    // then
    assertThat(getFollowUpEvents())
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.value.getScopeBpmnElementType())
                    .isEqualTo(BpmnElementType.UNSPECIFIED));
  }

  @Test
  void shouldStampUserTaskScopeTypeWhenMergingLocalDocument() throws VariableValidationException {
    // given
    final long processInstanceKey = 101;
    final long subProcessKey = 102;
    final long userTaskKey = 103;
    createProcessWithUserTaskInSubProcess(processInstanceKey, subProcessKey, userTaskKey);

    // when
    behavior.mergeLocalDocument(
        userTaskKey,
        1,
        processInstanceKey,
        processInstanceKey,
        0,
        BufferUtil.wrapString("process"),
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        MsgPackUtil.asMsgPack(Map.of("a", 1, "b", 2)));

    // then
    assertThat(getFollowUpEvents())
        .hasSize(2)
        .allSatisfy(
            event -> {
              assertThat(event.intent).isEqualTo(VariableIntent.CREATED);
              assertThat(event.value.getScopeKey()).isEqualTo(userTaskKey);
              assertThat(event.value.getScopeBpmnElementType())
                  .isEqualTo(BpmnElementType.USER_TASK);
            });
  }

  @Test
  void shouldStampEachScopeTypeWhenPropagatingDocument() throws VariableValidationException {
    // given
    final long processInstanceKey = 201;
    final long subProcessKey = 202;
    final long userTaskKey = 203;
    createProcessWithUserTaskInSubProcess(processInstanceKey, subProcessKey, userTaskKey);
    setVariable(211, userTaskKey, 1, "inTask", "old");
    setVariable(212, subProcessKey, 1, "inSubProcess", "old");

    // when
    behavior.mergeDocument(
        userTaskKey,
        1,
        processInstanceKey,
        processInstanceKey,
        0,
        BufferUtil.wrapString("process"),
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        MsgPackUtil.asMsgPack(Map.of("inTask", "new", "inSubProcess", "new", "inProcess", "new")));

    // then
    assertThat(getFollowUpEvents())
        .extracting(
            event -> event.intent,
            event -> event.value.getName(),
            event -> event.value.getScopeKey(),
            event -> event.value.getScopeBpmnElementType())
        .containsExactlyInAnyOrder(
            tuple(VariableIntent.UPDATED, "inTask", userTaskKey, BpmnElementType.USER_TASK),
            tuple(
                VariableIntent.UPDATED, "inSubProcess", subProcessKey, BpmnElementType.SUB_PROCESS),
            tuple(
                VariableIntent.CREATED, "inProcess", processInstanceKey, BpmnElementType.PROCESS));
  }

  private void createProcessWithUserTaskInSubProcess(
      final long processInstanceKey, final long subProcessKey, final long userTaskKey) {
    final var elementInstanceState = processingState.getElementInstanceState();
    elementInstanceState.newInstance(
        processInstanceKey,
        elementRecord("process", processInstanceKey, -1L, BpmnElementType.PROCESS),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        elementInstanceState.getInstance(processInstanceKey),
        subProcessKey,
        elementRecord(
            "subProcess", processInstanceKey, processInstanceKey, BpmnElementType.SUB_PROCESS),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        elementInstanceState.getInstance(subProcessKey),
        userTaskKey,
        elementRecord("userTask", processInstanceKey, subProcessKey, BpmnElementType.USER_TASK),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);
  }

  private static ProcessInstanceRecord elementRecord(
      final String elementId,
      final long processInstanceKey,
      final long flowScopeKey,
      final BpmnElementType elementType) {
    return new ProcessInstanceRecord()
        .setElementId(elementId)
        .setBpmnProcessId("process")
        .setProcessInstanceKey(processInstanceKey)
        .setFlowScopeKey(flowScopeKey)
        .setProcessDefinitionKey(1L)
        .setBpmnElementType(elementType);
  }
}

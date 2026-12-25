/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static java.util.function.Predicate.not;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.test.util.MsgPackUtil;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.agrona.DirectBuffer;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public final class ElementInstanceStateTest {

  private static final long PROCESS_KEY = 123;

  private MutableElementInstanceState elementInstanceState;
  private MutableProcessingState processingState;

  @BeforeEach
  public void setUp() {
    elementInstanceState = processingState.getElementInstanceState();
  }

  @Test
  public void shouldCreateNewInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();

    // when
    final ElementInstance elementInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // then
    assertElementInstance(elementInstance, 0);
  }

  @Test
  public void shouldCreateNewInstanceWithParent() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final ProcessInstanceRecord otherRecord = createProcessInstanceRecord();
    otherRecord.setElementId("subProcess");
    final ElementInstance childInstance =
        elementInstanceState.newInstance(
            parentInstance, 101, otherRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // then
    assertElementInstance(parentInstance, 1);
    assertChildInstance(childInstance, 101, "subProcess");
  }

  @Test
  void shouldReplayPendingChildActivationUntilItsOwnDiscard() {
    // given
    final var bodyKey = processingState.getKeyGenerator().nextKey();
    final var childKey = processingState.getKeyGenerator().nextKey();
    final var otherChildKey = processingState.getKeyGenerator().nextKey();
    elementInstanceState.newInstance(
        bodyKey,
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY),
        ProcessInstanceIntent.ELEMENT_ACTIVATED);
    final var batch =
        new ProcessInstanceBatchRecord()
            .setProcessInstanceKey(PROCESS_KEY)
            .setBatchElementInstanceKey(bodyKey);
    final var appliers = new EventAppliers().registerEventAppliers(processingState);

    // when
    appliers.applyState(childKey, ProcessInstanceBatchIntent.CHILD_ACTIVATION_QUEUED, batch, 1);
    appliers.applyState(
        otherChildKey, ProcessInstanceBatchIntent.CHILD_ACTIVATION_DISCARDED, batch, 1);

    // then
    assertThat(elementInstanceState.getInstance(bodyKey).getNumberOfActiveElementInstances())
        .isOne();

    // when
    appliers.applyState(childKey, ProcessInstanceBatchIntent.CHILD_ACTIVATION_DISCARDED, batch, 1);

    // then
    assertThat(elementInstanceState.getInstance(bodyKey).getNumberOfActiveElementInstances())
        .isZero();
  }

  @Test
  public void shouldFindElementInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    elementInstanceState.newInstance(
        100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final ElementInstance instance = elementInstanceState.getInstance(100);

    // then
    assertElementInstance(instance, 0);
  }

  @Test
  public void shouldNotLookUpElementInstanceForNegativeKey() {
    // given - a row stored under -1, which a real lookup would find
    elementInstanceState.newInstance(
        -1, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final ElementInstance instance = elementInstanceState.getInstance(-1L);

    // then - null despite the stored row means getInstance skipped the lookup
    assertThat(instance).isNull();
  }

  @Test
  public void shouldReturnInstanceState() {
    // given
    elementInstanceState.newInstance(
        100, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final var state = elementInstanceState.getInstanceState(100);

    // then
    assertThat(state).isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATED);
  }

  @Test
  public void shouldReturnUpdatedInstanceState() {
    // given
    elementInstanceState.newInstance(
        100, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.updateInstance(
        100, instance -> instance.setState(ProcessInstanceIntent.ELEMENT_COMPLETING));

    // when
    final var state = elementInstanceState.getInstanceState(100);

    // then
    assertThat(state).isEqualTo(ProcessInstanceIntent.ELEMENT_COMPLETING);
  }

  @Test
  public void shouldReturnNullStateForMissingInstance() {
    // given - one instance that was removed, one that never existed
    elementInstanceState.newInstance(
        100, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.removeInstance(100);

    // when - then
    assertThat(elementInstanceState.getInstanceState(100)).isNull();
    assertThat(elementInstanceState.getInstanceState(999)).isNull();
  }

  @Test
  public void shouldReturnNullStateForNoInstanceKey() {
    // given - a row stored under -1, which a real lookup would find
    elementInstanceState.newInstance(
        -1, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final var state = elementInstanceState.getInstanceState(-1L);

    // then - null despite the stored row means the lookup was skipped
    assertThat(state).isNull();
  }

  @Test
  public void shouldNotChangePreviouslyReadInstanceWhenReadingState() {
    // given
    elementInstanceState.newInstance(
        100, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        101, createProcessInstanceRecord(), ProcessInstanceIntent.ELEMENT_COMPLETING);
    final ElementInstance instance = elementInstanceState.getInstance(100);

    // when
    elementInstanceState.getInstanceState(101);

    // then
    assertThat(instance.getKey()).isEqualTo(100);
    assertThat(instance.getState()).isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATED);
  }

  @Test
  public void shouldFindChildInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, 101, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // when
    final ElementInstance childInstance = elementInstanceState.getInstance(101L);

    // then
    assertChildInstance(childInstance, 101, "subProcess");
  }

  @Test
  public void shouldFindParentInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, 101, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // when
    final ElementInstance updatedParentInstance = elementInstanceState.getInstance(100L);

    // then
    assertElementInstance(updatedParentInstance, 1);
  }

  @Test
  public void shouldRemoveParentInstanceAfterRemovingChild() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, 101, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);
    elementInstanceState.removeInstance(101L);

    // when
    elementInstanceState.removeInstance(100L);

    // then
    final ElementInstance childInstance = elementInstanceState.getInstance(101L);
    Assertions.assertThat(childInstance).isNull();

    final ElementInstance parent = elementInstanceState.getInstance(100L);
    Assertions.assertThat(parent).isNull();

    final List<ElementInstance> children = elementInstanceState.getChildren(100L);
    Assertions.assertThat(children).hasSize(0);
  }

  @Test
  public void shouldRemoveChildInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, 101, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);
    processInstanceRecord.setElementId("subProcess2");
    elementInstanceState.newInstance(
        parentInstance, 102, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // when
    elementInstanceState.removeInstance(101L);

    // then
    final ElementInstance childInstance = elementInstanceState.getInstance(101L);
    Assertions.assertThat(childInstance).isNull();

    final List<ElementInstance> children = elementInstanceState.getChildren(100L);
    Assertions.assertThat(children).hasSize(1);

    final ElementInstance childInstance2 = elementInstanceState.getInstance(102L);
    assertChildInstance(childInstance2, 102L, "subProcess2");

    final ElementInstance updatedParent = elementInstanceState.getInstance(100L);
    assertElementInstance(updatedParent, 1);
  }

  @Test
  public void shouldUpdateElementInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance instance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    instance.setState(ProcessInstanceIntent.ELEMENT_ACTIVATING);
    instance.setJobKey(5);
    elementInstanceState.updateInstance(instance);

    // then
    final ElementInstance updatedInstance = elementInstanceState.getInstance(100);

    Assertions.assertThat(updatedInstance.getKey()).isEqualTo(100);
    Assertions.assertThat(updatedInstance.getState())
        .isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATING);
    Assertions.assertThat(updatedInstance.getJobKey()).isEqualTo(5);
    Assertions.assertThat(updatedInstance.canTerminate()).isTrue();

    Assertions.assertThat(updatedInstance.getNumberOfActiveElementInstances()).isEqualTo(0);

    final ProcessInstanceRecord record = updatedInstance.getValue();
    assertProcessInstanceRecord(record);
  }

  @Test
  public void shouldNotUpdateElementInstance() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance instance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    instance.setState(ProcessInstanceIntent.ELEMENT_ACTIVATING);
    instance.setJobKey(5);

    // then
    final ElementInstance updatedInstance = elementInstanceState.getInstance(100);

    Assertions.assertThat(updatedInstance.getKey()).isEqualTo(100);
    Assertions.assertThat(updatedInstance.getState())
        .isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATED);
    Assertions.assertThat(updatedInstance.getJobKey()).isEqualTo(0L);
    Assertions.assertThat(updatedInstance.canTerminate()).isTrue();

    Assertions.assertThat(updatedInstance.getNumberOfActiveElementInstances()).isEqualTo(0);

    final ProcessInstanceRecord record = updatedInstance.getValue();
    assertProcessInstanceRecord(record);
  }

  @Test
  public void shouldNotUpdateElementInstanceWithoutFlush() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance instance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    instance.setState(ProcessInstanceIntent.ELEMENT_ACTIVATING);
    instance.setJobKey(5);

    // then
    final ElementInstance oldInstance = elementInstanceState.getInstance(100);

    assertElementInstance(oldInstance, 0);
  }

  @Test
  public void shouldCollectChildInstances() {
    // given
    final ProcessInstanceRecord processInstanceRecord = createProcessInstanceRecord();
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            100, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, 101, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);
    processInstanceRecord.setElementId("subProcess2");
    elementInstanceState.newInstance(
        parentInstance, 102, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // when
    final List<ElementInstance> children = elementInstanceState.getChildren(100L);

    // then
    Assertions.assertThat(children).hasSize(2);
    assertChildInstance(children.get(0), 101, "subProcess");
    assertChildInstance(children.get(1), 102, "subProcess2");
  }

  @Test
  public void shouldInsertProcessInstanceKeyByProcessDefinitionKey() {
    // given
    final var processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final var processInstanceKey = 100L;
    elementInstanceState.newInstance(
        processInstanceKey, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final List<Long> processInstanceKeys =
        elementInstanceState.getProcessInstanceKeysByDefinitionKey(
            processInstanceRecord.getProcessDefinitionKey());

    // then
    Assertions.assertThat(processInstanceKeys).hasSize(1);
    assertThat(processInstanceKeys).containsOnly(processInstanceKey);
  }

  @Test
  public void shouldInsertMultipleProcessInstanceKeyByProcessDefinitionKey() {
    // given
    final var processDefinitionKey = 100L;
    final var processInstanceRecord1 =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(processDefinitionKey);
    final var processInstanceRecord2 =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(processDefinitionKey);
    final var processInstanceKey1 = 101L;
    final var processInstanceKey2 = 102L;
    elementInstanceState.newInstance(
        processInstanceKey1, processInstanceRecord1, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        processInstanceKey2, processInstanceRecord2, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final List<Long> processInstanceKeys =
        elementInstanceState.getProcessInstanceKeysByDefinitionKey(processDefinitionKey);

    // then
    Assertions.assertThat(processInstanceKeys).hasSize(2);
    assertThat(processInstanceKeys).containsOnly(processInstanceKey1, processInstanceKey2);
  }

  @Test
  public void shouldOnlyReturnProcessInstanceKeyBelongingToProcessDefinition() {
    // given
    final var processDefinitionKey = 100L;
    final var processInstanceRecord1 =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(processDefinitionKey);
    final var processInstanceRecord2 =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(101L);
    final var processInstanceKey1 = 102L;
    final var processInstanceKey2 = 103L;
    elementInstanceState.newInstance(
        processInstanceKey1, processInstanceRecord1, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        processInstanceKey2, processInstanceRecord2, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final List<Long> processInstanceKeys =
        elementInstanceState.getProcessInstanceKeysByDefinitionKey(processDefinitionKey);

    // then
    Assertions.assertThat(processInstanceKeys).hasSize(1);
    assertThat(processInstanceKeys).containsOnly(processInstanceKey1);
  }

  @Test
  public void shouldOnlyReturnEmptyListWhenNoProcessInstanceForProcessDefinitionKeyExist() {
    // given
    final var processDefinitionKey = 100L;
    final var processInstanceRecord =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(101L);
    final var processInstanceKey = 102L;
    elementInstanceState.newInstance(
        processInstanceKey, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final List<Long> processInstanceKeys =
        elementInstanceState.getProcessInstanceKeysByDefinitionKey(processDefinitionKey);

    // then
    Assertions.assertThat(processInstanceKeys).isEmpty();
  }

  @Test
  public void shouldRemoveProcessInstanceByProcessDefinitionKeyOnRemoval() {
    // given
    final var processDefinitionKey = 100L;
    final var processInstanceRecord =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessDefinitionKey(processDefinitionKey);
    final var processInstanceKey = 101L;
    elementInstanceState.newInstance(
        processInstanceKey, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    elementInstanceState.removeInstance(processInstanceKey);

    // then
    final List<Long> processInstanceKeys =
        elementInstanceState.getProcessInstanceKeysByDefinitionKey(processDefinitionKey);
    Assertions.assertThat(processInstanceKeys).isEmpty();
    final var hasRunningInstances =
        elementInstanceState.hasActiveProcessInstances(
            processInstanceRecord.getProcessDefinitionKey(), Collections.emptyList());
    assertThat(hasRunningInstances).isFalse();
  }

  @Test
  public void shouldRemoveElementActivationCountersOnProcessInstanceRemoval() {
    // given
    final var processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final var processInstanceKey = 101L;
    elementInstanceState.newInstance(
        processInstanceKey, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    final DirectBuffer firstElementId = wrapString("task-a");
    final DirectBuffer secondElementId = wrapString("task-b");
    elementInstanceState.incrementElementActivationCounter(processInstanceKey, firstElementId);
    elementInstanceState.incrementElementActivationCounter(processInstanceKey, firstElementId);
    elementInstanceState.incrementElementActivationCounter(processInstanceKey, secondElementId);

    // sanity check: counters are tracked before removal
    assertThat(elementInstanceState.getElementActivationCounter(processInstanceKey, firstElementId))
        .isEqualTo(2L);
    assertThat(
            elementInstanceState.getElementActivationCounter(processInstanceKey, secondElementId))
        .isEqualTo(1L);

    // when
    elementInstanceState.removeInstance(processInstanceKey);

    // then
    assertThat(elementInstanceState.getElementActivationCounter(processInstanceKey, firstElementId))
        .isZero();
    assertThat(
            elementInstanceState.getElementActivationCounter(processInstanceKey, secondElementId))
        .isZero();
  }

  @Test
  public void shouldNotLeakMemoryOnRemoval() {
    // given
    final int parent = 100;
    final int child = 101;

    final ProcessInstanceRecord processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final ElementInstance parentInstance =
        elementInstanceState.newInstance(
            parent, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    processingState
        .getVariableState()
        .setVariableLocal(
            1, parent, PROCESS_KEY, BufferUtil.wrapString("a"), MsgPackUtil.asMsgPack("1"));

    processInstanceRecord.setElementId("subProcess");
    elementInstanceState.newInstance(
        parentInstance, child, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);
    processingState
        .getVariableState()
        .setVariableLocal(
            2, child, PROCESS_KEY, BufferUtil.wrapString("b"), MsgPackUtil.asMsgPack("2"));

    // when
    elementInstanceState.removeInstance(101);
    elementInstanceState.removeInstance(100);

    // then
    final var nonEmptyColumns =
        Arrays.stream(ZbColumnFamilies.values())
            .filter(not(ZbColumnFamilies.KEY::equals))
            // ACTIVE_PROCESS_INSTANCE_COUNT tracks the count of active process instances
            .filter(not(ZbColumnFamilies.ACTIVE_PROCESS_INSTANCE_COUNT::equals))
            .filter(not(processingState::isEmpty))
            .collect(Collectors.toList());

    assertThat(nonEmptyColumns).describedAs("Expected all columns to be empty").isEmpty();
  }

  @Test
  public void shouldFindRunningInstancesForProcessDefinitionKey() {
    // given
    final var processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final var processInstanceKey = 100L;
    elementInstanceState.newInstance(
        processInstanceKey, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // when
    final var hasRunningInstances =
        elementInstanceState.hasActiveProcessInstances(
            processInstanceRecord.getProcessDefinitionKey(), Collections.emptyList());

    // then
    Assertions.assertThat(hasRunningInstances).isTrue();
  }

  @Test
  public void shouldNotFindRunningInstancesForProcessDefinitionKey() {
    // given
    final var processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);

    // when
    final var hasRunningInstances =
        elementInstanceState.hasActiveProcessInstances(
            processInstanceRecord.getProcessDefinitionKey(), Collections.emptyList());

    // then
    Assertions.assertThat(hasRunningInstances).isFalse();
  }

  @Test
  public void shouldNotFindRunningInstanceForBannedInstance() {
    // given
    final var processInstanceKey = 123L;
    final var processInstanceRecord =
        createProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setProcessInstanceKey(processInstanceKey);

    // when
    final var hasRunningInstances =
        elementInstanceState.hasActiveProcessInstances(
            processInstanceRecord.getProcessDefinitionKey(),
            Collections.singletonList(processInstanceKey));

    // then
    Assertions.assertThat(hasRunningInstances).isFalse();
  }

  @Test
  public void shouldUpdateAwaitResultMetadata() {
    final long key = 10L;
    final int streamId = 2;
    final long requestId = 10000L;

    // when
    elementInstanceState.setAwaitResultRequestMetadata(
        key,
        new AwaitProcessInstanceResultMetadata()
            .setRequestStreamId(streamId)
            .setRequestId(requestId));
    final AwaitProcessInstanceResultMetadata metadata =
        elementInstanceState.getAwaitResultRequestMetadata(key);

    // then
    assertThat(metadata.getRequestId()).isEqualTo(requestId);
    assertThat(metadata.getRequestStreamId()).isEqualTo(streamId);
  }

  @Test
  public void shouldReturnZeroWhenNoProcessInstances() {
    // when
    long count = elementInstanceState.getActiveProcessInstanceCount();
    // then
    assertThat(count).isEqualTo(0);

    // when we create a PI
    final ProcessInstanceRecord processInstanceRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    elementInstanceState.newInstance(
        200, processInstanceRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // then we should return one
    count = elementInstanceState.getActiveProcessInstanceCount();
    assertThat(count).isEqualTo(1);
  }

  @Test
  public void shouldCountMultipleProcessInstances() {
    // given
    final ProcessInstanceRecord processInstanceRecord1 =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final ProcessInstanceRecord processInstanceRecord2 =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);

    elementInstanceState.newInstance(
        201, processInstanceRecord1, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        202, processInstanceRecord2, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    // when
    final long count = elementInstanceState.getActiveProcessInstanceCount();
    // then
    assertThat(count).isEqualTo(2);
  }

  @Test
  public void shouldDecreaseCountWhenRootProcessInstanceRemoved() {
    // given
    final ProcessInstanceRecord processInstanceRecord1 =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final ProcessInstanceRecord processInstanceRecord2 =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    elementInstanceState.newInstance(
        203, processInstanceRecord1, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    elementInstanceState.newInstance(
        204, processInstanceRecord2, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    // when
    elementInstanceState.removeInstance(203);
    final long count = elementInstanceState.getActiveProcessInstanceCount();
    // then the count should be one
    assertThat(count).isEqualTo(1);
  }

  @Test
  public void shouldCountChildInstancesProcessInstances() {
    // given
    final ProcessInstanceRecord rootRecord =
        createProcessInstanceRecord().setBpmnElementType(BpmnElementType.PROCESS);
    final long rootKey1 = 300L;
    final long rootKey2 = 301L;
    final ElementInstance rootInstance1 =
        elementInstanceState.newInstance(
            rootKey1, rootRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);
    final ElementInstance rootInstance2 =
        elementInstanceState.newInstance(
            rootKey2, rootRecord, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    // add child process instances started via call activities
    final ProcessInstanceRecord childProcessRecord =
        createProcessInstanceRecord()
            .setElementId("childProcess")
            .setBpmnElementType(BpmnElementType.PROCESS);
    elementInstanceState.newInstance(
        rootInstance1, 500L, childProcessRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);
    elementInstanceState.newInstance(
        rootInstance2, 501L, childProcessRecord, ProcessInstanceIntent.ELEMENT_ACTIVATING);

    // when
    final long count = elementInstanceState.getActiveProcessInstanceCount();

    // then we should have 2 root process instances + 2 child process instances
    assertThat(count).isEqualTo(4);
  }

  private void assertElementInstance(final ElementInstance elementInstance, final int childCount) {
    Assertions.assertThat(elementInstance.getKey()).isEqualTo(100);
    Assertions.assertThat(elementInstance.getState())
        .isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATED);
    Assertions.assertThat(elementInstance.getJobKey()).isEqualTo(0);
    Assertions.assertThat(elementInstance.canTerminate()).isTrue();

    Assertions.assertThat(elementInstance.getNumberOfActiveElementInstances())
        .isEqualTo(childCount);

    final ProcessInstanceRecord record = elementInstance.getValue();

    assertProcessInstanceRecord(record);
  }

  private void assertChildInstance(
      final ElementInstance childInstance, final long key, final String elementId) {
    Assertions.assertThat(childInstance.getKey()).isEqualTo(key);
    Assertions.assertThat(childInstance.getState())
        .isEqualTo(ProcessInstanceIntent.ELEMENT_ACTIVATING);
    Assertions.assertThat(childInstance.getJobKey()).isEqualTo(0);
    Assertions.assertThat(childInstance.canTerminate()).isTrue();

    Assertions.assertThat(childInstance.getNumberOfActiveElementInstances()).isEqualTo(0);

    assertProcessInstanceRecord(childInstance.getValue(), wrapString(elementId));
  }

  private ProcessInstanceRecord createProcessInstanceRecord() {
    final var processInstanceRecord = new ProcessInstanceRecord();
    processInstanceRecord.setElementId("startEvent");
    processInstanceRecord.setBpmnProcessId(wrapString("process1"));
    processInstanceRecord.setProcessInstanceKey(1000L);
    processInstanceRecord.setFlowScopeKey(1001L);
    processInstanceRecord.setVersion(1);
    processInstanceRecord.setProcessDefinitionKey(2);
    processInstanceRecord.setBpmnElementType(BpmnElementType.START_EVENT);

    return processInstanceRecord;
  }

  private void assertProcessInstanceRecord(final ProcessInstanceRecord record) {
    assertProcessInstanceRecord(record, wrapString("startEvent"));
  }

  private void assertProcessInstanceRecord(
      final ProcessInstanceRecord record, final DirectBuffer elementId) {
    assertThat(record.getElementIdBuffer()).isEqualTo(elementId);
    assertThat(record.getBpmnProcessIdBuffer()).isEqualTo(wrapString("process1"));
    assertThat(record.getProcessInstanceKey()).isEqualTo(1000L);
    assertThat(record.getFlowScopeKey()).isEqualTo(1001L);
    assertThat(record.getVersion()).isEqualTo(1);
    assertThat(record.getProcessDefinitionKey()).isEqualTo(2);
    assertThat(record.getBpmnElementType()).isEqualTo(BpmnElementType.START_EVENT);
  }

  @Test
  public void shouldRemoveRuntimeInstructionsForProcessInstance() {
    // given
    final long processInstanceKey = 100L;
    final var instruction =
        new ProcessInstanceCreationRuntimeInstruction()
            .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
            .setAfterElementId("taskA");
    elementInstanceState.addRuntimeInstructions(processInstanceKey, List.of(instruction));

    // verify instructions exist
    assertThat(elementInstanceState.getRuntimeInstructionsForElementId(processInstanceKey, "taskA"))
        .isNotEmpty();

    // when
    elementInstanceState.removeRuntimeInstructions(processInstanceKey);

    // then
    assertThat(elementInstanceState.getRuntimeInstructionsForElementId(processInstanceKey, "taskA"))
        .isEmpty();
  }

  @Test
  public void shouldNotFailWhenRemovingNonExistentRuntimeInstructions() {
    // given - no runtime instructions exist for this key
    final long processInstanceKey = 999L;

    // when/then - should not throw
    elementInstanceState.removeRuntimeInstructions(processInstanceKey);
  }

  @Test
  public void shouldReturnStubbedCallActivityProcessIds() {
    // given
    final long processInstanceKey = 100L;
    elementInstanceState.addRuntimeInstructionsWithProcessIds(
        processInstanceKey,
        List.of(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                .setBpmnProcessIds(List.of("child-a", "child-b"))));

    // when
    final var processIds =
        elementInstanceState.getStubbedCallActivityBpmnProcessIds(processInstanceKey);

    // then
    assertThat(processIds).containsExactly("child-a", "child-b");
  }

  @Test
  public void shouldReturnNoStubbedCallActivityProcessIdsForOtherInstructionsOrNoEntry() {
    // given
    final long processInstanceKey = 100L;
    elementInstanceState.addRuntimeInstructions(
        processInstanceKey,
        List.of(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
                .setAfterElementId("taskA")));

    // when/then
    assertThat(elementInstanceState.getStubbedCallActivityBpmnProcessIds(processInstanceKey))
        .isEmpty();
    assertThat(elementInstanceState.getStubbedCallActivityBpmnProcessIds(999L)).isEmpty();
  }

  @Test
  public void shouldRemoveStubbedCallActivityProcessIdsWithRuntimeInstructions() {
    // given
    final long processInstanceKey = 100L;
    elementInstanceState.addRuntimeInstructionsWithProcessIds(
        processInstanceKey,
        List.of(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                .setBpmnProcessIds(List.of("child-a"))));
    assertThat(elementInstanceState.getStubbedCallActivityBpmnProcessIds(processInstanceKey))
        .containsExactly("child-a");

    // when
    elementInstanceState.removeRuntimeInstructions(processInstanceKey);

    // then
    assertThat(elementInstanceState.getStubbedCallActivityBpmnProcessIds(processInstanceKey))
        .isEmpty();
  }

  @Test
  public void shouldNotReturnStubInstructionForElementLookup() {
    // given
    final long processInstanceKey = 100L;
    elementInstanceState.addRuntimeInstructionsWithProcessIds(
        processInstanceKey,
        List.of(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
                .setAfterElementId("taskA"),
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                .setBpmnProcessIds(List.of("child-a"))));

    // when/then
    assertThat(elementInstanceState.getRuntimeInstructionsForElementId(processInstanceKey, "taskA"))
        .extracting(RuntimeInstructionValue::getType)
        .containsExactly(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(elementInstanceState.getRuntimeInstructionsForElementId(processInstanceKey, ""))
        .isEmpty();
    assertThat(elementInstanceState.getStubbedCallActivityBpmnProcessIds(processInstanceKey))
        .containsExactly("child-a");
  }
}

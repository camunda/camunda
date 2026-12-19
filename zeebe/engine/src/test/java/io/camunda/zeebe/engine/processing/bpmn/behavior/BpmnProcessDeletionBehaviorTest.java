/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.camunda.zeebe.engine.metrics.ProcessDefinitionMetrics;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for {@link
 * BpmnProcessDeletionBehavior#finalizeDrainingDefinitionsWithoutLocalInstances()}.
 */
@ExtendWith(ProcessingStateExtension.class)
final class BpmnProcessDeletionBehaviorTest {

  private static final String OTHER_TENANT = "other-tenant";

  private MutableProcessingState processingState;

  private final StateWriter stateWriter = mock(StateWriter.class);
  private final CommandDistributionBehavior commandDistributionBehavior =
      mock(CommandDistributionBehavior.class);
  private BpmnProcessDeletionBehavior behavior;
  private long nextKey = 1L;

  @BeforeEach
  void setUp() {
    behavior =
        new BpmnProcessDeletionBehavior(
            processingState.getProcessState(),
            processingState.getAgentDefinitionState(),
            processingState.getElementInstanceState(),
            processingState.getBannedInstanceState(),
            mock(TypedCommandWriter.class),
            commandDistributionBehavior,
            stateWriter,
            processingState.getKeyGenerator(),
            new ProcessDefinitionMetrics(
                new SimpleMeterRegistry(), processingState.getProcessState()));
  }

  @Test
  void shouldReportDrainForEveryDrainingDefinitionWithoutInstances() {
    // given - several draining, instance-free definitions: two versions of one process id and one
    // under a non-default tenant, covering the all-version/all-tenant scan
    final long keyV1 = putProcess("process", 1, TenantOwned.DEFAULT_TENANT_IDENTIFIER, true);
    final long keyV2 = putProcess("process", 2, TenantOwned.DEFAULT_TENANT_IDENTIFIER, true);
    final long keyOtherTenant = putProcess("other-process", 1, OTHER_TENANT, true);

    // when
    behavior.finalizeDrainingDefinitionsWithoutLocalInstances();

    // then - each definition is removed locally and the deletions waiting on its drain completed
    assertThat(reportedDrainKeys()).containsExactlyInAnyOrder(keyV1, keyV2, keyOtherTenant);
    assertThat(appendedEventKeys(ProcessIntent.DELETING))
        .containsExactlyInAnyOrder(keyV1, keyV2, keyOtherTenant);
    assertThat(appendedEventKeys(ProcessIntent.DELETED))
        .containsExactlyInAnyOrder(keyV1, keyV2, keyOtherTenant);
  }

  @Test
  void shouldNotReportDrainForActiveDefinition() {
    // given - one draining and one ACTIVE (non-draining) definition
    final long drainingKey = putProcess("draining", 1, TenantOwned.DEFAULT_TENANT_IDENTIFIER, true);
    putProcess("active", 1, TenantOwned.DEFAULT_TENANT_IDENTIFIER, false);

    // when
    behavior.finalizeDrainingDefinitionsWithoutLocalInstances();

    // then - only the draining definition is finalized; the ACTIVE one is left untouched
    assertThat(reportedDrainKeys()).containsExactly(drainingKey);
  }

  @Test
  void shouldNotReportDrainWhileDrainingDefinitionStillHasActiveInstance() {
    // given - a draining definition that still has a local active instance
    final long drainingKey = putProcess("draining", 1, TenantOwned.DEFAULT_TENANT_IDENTIFIER, true);
    putActiveProcessInstance(drainingKey, "draining");

    // when
    behavior.finalizeDrainingDefinitionsWithoutLocalInstances();

    // then - the guard keeps it draining: nothing is reported or removed
    verifyNoInteractions(commandDistributionBehavior);
    verifyNoInteractions(stateWriter);
  }

  private long putProcess(
      final String processId, final int version, final String tenantId, final boolean draining) {
    final long key = nextKey++;
    final var processRecord =
        new ProcessRecord()
            .setKey(key)
            .setBpmnProcessId(processId)
            .setVersion(version)
            .setResourceName(processId + ".bpmn")
            .setResource(
                wrapString(
                    Bpmn.convertToString(
                        Bpmn.createExecutableProcess(processId).startEvent().endEvent().done())))
            .setTenantId(tenantId)
            .setDeleteHistory(false);
    processingState.getProcessState().putProcess(key, processRecord);
    if (draining) {
      processingState.getProcessState().markDraining(processRecord);
    }
    return key;
  }

  private void putActiveProcessInstance(final long processDefinitionKey, final String processId) {
    final long instanceKey = nextKey++;
    final var record =
        new ProcessInstanceRecord()
            .setProcessInstanceKey(instanceKey)
            .setProcessDefinitionKey(processDefinitionKey)
            .setBpmnProcessId(processId)
            .setElementId(processId)
            .setBpmnElementType(BpmnElementType.PROCESS);
    processingState
        .getElementInstanceState()
        .newInstance(instanceKey, record, ProcessInstanceIntent.ELEMENT_ACTIVATED);
  }

  private List<Long> reportedDrainKeys() {
    final var captor = ArgumentCaptor.forClass(Long.class);
    verify(commandDistributionBehavior, atLeast(0))
        .completeDeferral(
            eq(ValueType.RESOURCE_DELETION), eq(ResourceDeletionIntent.DELETE), captor.capture());
    return captor.getAllValues();
  }

  private List<Long> appendedEventKeys(final ProcessIntent intent) {
    final var captor = ArgumentCaptor.forClass(ProcessRecord.class);
    verify(stateWriter, atLeast(0)).appendFollowUpEvent(anyLong(), eq(intent), captor.capture());
    return captor.getAllValues().stream().map(ProcessRecord::getProcessDefinitionKey).toList();
  }
}

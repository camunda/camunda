/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableMessageState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public final class BufferedStartMessageEventStateApplierTest {

  private static final String TENANT_A = "tenant-a";
  private static final String TENANT_B = "tenant-b";
  private static final String PROCESS_ID = "process";
  private static final DirectBuffer PROCESS = wrapString(PROCESS_ID);
  private static final DirectBuffer KEY = wrapString("key");
  private static final long DEFINITION_A = 10L;
  private static final long DEFINITION_B = 20L;
  private static final long INSTANCE_A = 1L;
  private static final long INSTANCE_B = 2L;

  private MutableProcessingState processingState;
  private MutableMessageState messageState;
  private BufferedStartMessageEventStateApplier applier;

  @BeforeEach
  void setUp() {
    messageState = processingState.getMessageState();
    applier =
        new BufferedStartMessageEventStateApplier(processingState.getProcessState(), messageState);
    deploy(TENANT_A, DEFINITION_A);
    deploy(TENANT_B, DEFINITION_B);
  }

  @Test
  void shouldReleaseLockWhenProcessInstanceEnds() {
    // given
    startWithNewLock(TENANT_A, INSTANCE_A);

    // when
    end(TENANT_A, DEFINITION_A, INSTANCE_A);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldReleaseOldLockWhenProcessInstanceEnds() {
    // given
    startWithOldLock(INSTANCE_A);

    // when
    end(TENANT_A, DEFINITION_A, INSTANCE_A);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldNotReleaseLockOfOtherTenant() {
    // given
    startWithNewLock(TENANT_A, INSTANCE_A);
    startWithNewLock(TENANT_B, INSTANCE_B);

    // when
    end(TENANT_A, DEFINITION_A, INSTANCE_A);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_B, PROCESS, KEY)).isTrue();
  }

  @Test
  void shouldReleaseOldAndNewLockWhenBothProcessInstancesEnded() {
    // given - a lock from before locks had a tenant, and a new lock for the same key
    startWithOldLock(INSTANCE_B);
    startWithNewLock(TENANT_A, INSTANCE_A);

    // when
    end(TENANT_A, DEFINITION_A, INSTANCE_A);

    // then - the old lock is still there
    assertThat(messageState.existActiveProcessInstance(TENANT_A, PROCESS, KEY)).isTrue();

    // when
    end(TENANT_B, DEFINITION_B, INSTANCE_B);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
    assertThat(messageState.isCorrelationKeyLocked(TENANT_B, PROCESS, KEY)).isFalse();
  }

  private void startWithNewLock(final String tenantId, final long processInstanceKey) {
    messageState.lockCorrelationKey(tenantId, PROCESS, KEY, processInstanceKey);
    messageState.putProcessInstanceCorrelationKey(processInstanceKey, KEY);
  }

  private void startWithOldLock(final long processInstanceKey) {
    messageState.putActiveProcessInstance(PROCESS, KEY);
    messageState.putProcessInstanceCorrelationKey(processInstanceKey, KEY);
  }

  private void end(
      final String tenantId, final long processDefinitionKey, final long processInstanceKey) {
    applier.removeMessageLock(
        new ProcessInstanceRecord()
            .setBpmnElementType(BpmnElementType.PROCESS)
            .setElementId(PROCESS)
            .setBpmnProcessId(PROCESS)
            .setProcessDefinitionKey(processDefinitionKey)
            .setProcessInstanceKey(processInstanceKey)
            .setTenantId(tenantId));
  }

  private void deploy(final String tenantId, final long processDefinitionKey) {
    final var model =
        Bpmn.createExecutableProcess(PROCESS_ID).startEvent().message("start").endEvent().done();
    processingState
        .getProcessState()
        .putProcess(
            processDefinitionKey,
            new ProcessRecord()
                .setBpmnProcessId(PROCESS)
                .setTenantId(tenantId)
                .setKey(processDefinitionKey)
                .setVersion(1)
                .setResourceName(wrapString("process.bpmn"))
                .setResource(wrapString(Bpmn.convertToString(model)))
                .setChecksum(wrapString("checksum")));
  }
}

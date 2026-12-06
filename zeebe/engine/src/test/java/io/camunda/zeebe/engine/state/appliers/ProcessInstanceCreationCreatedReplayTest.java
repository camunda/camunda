/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.engine.state.instance.RuntimeInstructions;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.MsgPackUtil;
import java.util.List;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The CREATED v2 applier is released, so replaying a v2 event must keep persisting exactly the
 * bytes it always has. Only the v3 applier may store the process ids of the {@code
 * STUB_CALL_ACTIVITIES} instruction, and it does so outside the runtime instructions row.
 */
@ExtendWith(ProcessingStateExtension.class)
final class ProcessInstanceCreationCreatedReplayTest {

  private static final long PROCESS_INSTANCE_KEY = 100L;

  private MutableProcessingState processingState;
  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private TransactionContext transactionContext;

  private EventAppliers eventAppliers;
  private final DbLong processInstanceKey = new DbLong();
  private ColumnFamily<DbLong, RuntimeInstructions> runtimeInstructionsColumnFamily;

  @BeforeEach
  void setUp() {
    eventAppliers = new EventAppliers();
    eventAppliers.registerEventAppliers(processingState);
    runtimeInstructionsColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.RUNTIME_INSTRUCTIONS,
            transactionContext,
            processInstanceKey,
            new RuntimeInstructions());
    processInstanceKey.wrapLong(PROCESS_INSTANCE_KEY);
  }

  @Test
  void shouldPersistLegacyEncodingWhenReplayingV2() {
    // given
    final var record = creationRecordWithTerminateInstruction();

    // when
    eventAppliers.applyState(1L, ProcessInstanceCreationIntent.CREATED, record, 2);

    // then
    assertThat(storedRuntimeInstructions()).isEqualTo(legacyEncodedTerminateInstruction());
  }

  @Test
  void shouldKeepLegacyEncodingAndStoreStubbedCallActivitiesWhenReplayingV3() {
    // given
    final var record =
        creationRecordWithTerminateInstruction()
            .addRuntimeInstruction(
                new ProcessInstanceCreationRuntimeInstruction()
                    .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                    .setProcessIds(List.of("child-a", "child-b")));

    // when
    eventAppliers.applyState(1L, ProcessInstanceCreationIntent.CREATED, record, 3);

    // then
    assertThat(storedRuntimeInstructions()).isEqualTo(legacyEncodedTerminateInstruction());
    assertThat(
            processingState
                .getElementInstanceState()
                .getStubbedCallActivityProcessIds(PROCESS_INSTANCE_KEY))
        .containsExactly("child-a", "child-b");
  }

  @Test
  void shouldNotStoreRuntimeInstructionsRowForStubInstructionOnly() {
    // given
    final var record =
        new ProcessInstanceCreationRecord()
            .setProcessInstanceKey(PROCESS_INSTANCE_KEY)
            .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .addRuntimeInstruction(
                new ProcessInstanceCreationRuntimeInstruction()
                    .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                    .setProcessIds(List.of("child-a")));

    // when
    eventAppliers.applyState(1L, ProcessInstanceCreationIntent.CREATED, record, 3);

    // then
    assertThat(runtimeInstructionsColumnFamily.isEmpty()).isTrue();
    assertThat(
            processingState
                .getElementInstanceState()
                .getStubbedCallActivityProcessIds(PROCESS_INSTANCE_KEY))
        .containsExactly("child-a");
  }

  private ProcessInstanceCreationRecord creationRecordWithTerminateInstruction() {
    return new ProcessInstanceCreationRecord()
        .setProcessInstanceKey(PROCESS_INSTANCE_KEY)
        .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
        .addRuntimeInstruction(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
                .setAfterElementId("taskA"));
  }

  private UnsafeBuffer storedRuntimeInstructions() {
    final var stored = runtimeInstructionsColumnFamily.get(processInstanceKey);
    final var bytes = new byte[stored.getLength()];
    final var buffer = new UnsafeBuffer(bytes);
    stored.write(buffer, 0);
    return buffer;
  }

  private UnsafeBuffer legacyEncodedTerminateInstruction() {
    return new UnsafeBuffer(
        MsgPackUtil.asMsgPackReturnArray(
            "{'instructions':[{'afterElementId':'taskA','type':'TERMINATE_PROCESS_INSTANCE'}]}"));
  }
}

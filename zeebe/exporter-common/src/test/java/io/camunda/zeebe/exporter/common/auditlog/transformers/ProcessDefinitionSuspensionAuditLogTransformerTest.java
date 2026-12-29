/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.common.auditlog.transformers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.AuditLogEntity.AuditLogEntityType;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationCategory;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationResult;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ProcessDefinitionSuspensionAuditLogTransformerTest {

  private final ProtocolFactory factory = new ProtocolFactory();
  private final ProcessDefinitionSuspensionAuditLogTransformer transformer =
      new ProcessDefinitionSuspensionAuditLogTransformer();

  @ParameterizedTest
  @EnumSource(
      value = ProcessDefinitionSuspensionIntent.class,
      names = {"SUSPENDED", "RESUMED"})
  void shouldAuditRequestWhenNoVersionChangesState(final ProcessDefinitionSuspensionIntent intent) {
    // given - every version already in the requested state
    final var record =
        suspensionEvent(
            intent,
            suspensionValue(
                -1L,
                "process-id",
                List.of(
                    version(11L, ProcessDefinitionSuspensionOutcome.ALREADY_SUSPENDED),
                    version(12L, ProcessDefinitionSuspensionOutcome.ALREADY_RESUMED))));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(transformer.supports(record)).isTrue();
    assertThat(entity.getOperationType())
        .isEqualTo(
            intent == ProcessDefinitionSuspensionIntent.SUSPENDED
                ? AuditLogOperationType.SUSPEND
                : AuditLogOperationType.RESUME);
    assertThat(entity.getResult()).isEqualTo(AuditLogOperationResult.SUCCESS);
    assertThat(entity.getCategory()).isEqualTo(AuditLogOperationCategory.DEPLOYED_RESOURCES);
    assertThat(entity.getEntityType()).isEqualTo(AuditLogEntityType.RESOURCE);
    assertThat(entity.getEntityKey()).isEqualTo("process-id");
    assertThat(entity.getProcessDefinitionId()).isEqualTo("process-id");
    assertThat(entity.getBatchOperationKey()).isNull();
  }

  @Test
  void shouldIdentifyRequestAddressedByKey() {
    // given
    final var record =
        suspensionEvent(
            ProcessDefinitionSuspensionIntent.SUSPENDED,
            suspensionValue(
                123L, "", List.of(version(123L, ProcessDefinitionSuspensionOutcome.SUSPENDED))));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(entity.getEntityKey()).isEqualTo("123");
    assertThat(entity.getProcessDefinitionKey()).isEqualTo(123L);
    assertThat(entity.getProcessDefinitionId()).isNull();
  }

  @Test
  void shouldSetBatchOperationKeyWhenProcessInstancesIncluded() {
    // given
    final var record =
        suspensionEvent(
            ProcessDefinitionSuspensionIntent.RESUMED,
            suspensionValue(-1L, "process-id", List.of(), true, 987L));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(entity.getBatchOperationKey()).isEqualTo(987L);
  }

  @Test
  void shouldNotSetBatchOperationKeyWithoutProcessInstances() {
    // given
    final var record =
        suspensionEvent(
            ProcessDefinitionSuspensionIntent.SUSPENDED,
            suspensionValue(-1L, "process-id", List.of(), false, 987L));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(entity.getBatchOperationKey()).isNull();
  }

  @Test
  void shouldTransformRejectedSuspendAddressedByKeyAsFailed() {
    // given
    final var record =
        suspensionRejection(
            ProcessDefinitionSuspensionIntent.SUSPEND,
            RejectionType.INVALID_STATE,
            suspensionValue(123L, "", List.of()));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(transformer.supports(record)).isTrue();
    assertThat(entity.getOperationType()).isEqualTo(AuditLogOperationType.SUSPEND);
    assertThat(entity.getResult()).isEqualTo(AuditLogOperationResult.FAIL);
    assertThat(entity.getCategory()).isEqualTo(AuditLogOperationCategory.DEPLOYED_RESOURCES);
    assertThat(entity.getEntityType()).isEqualTo(AuditLogEntityType.RESOURCE);
    assertThat(entity.getProcessDefinitionId()).isNull();
    assertThat(entity.getProcessDefinitionKey()).isEqualTo(123L);
    assertThat(entity.getEntityKey()).isEqualTo("123");
    assertThat(entity.getTenant().orElseThrow().tenantId()).isEqualTo("tenant-1");
  }

  @Test
  void shouldTransformRejectedResumeAddressedByIdAsFailed() {
    // given
    final var record =
        suspensionRejection(
            ProcessDefinitionSuspensionIntent.RESUME,
            RejectionType.INVALID_STATE,
            suspensionValue(-1L, "process-id", List.of()));

    // when
    final var entity = transformer.create(record);

    // then
    assertThat(transformer.supports(record)).isTrue();
    assertThat(entity.getOperationType()).isEqualTo(AuditLogOperationType.RESUME);
    assertThat(entity.getResult()).isEqualTo(AuditLogOperationResult.FAIL);
    assertThat(entity.getProcessDefinitionId()).isEqualTo("process-id");
    assertThat(entity.getProcessDefinitionKey()).isNull();
    assertThat(entity.getEntityKey()).isEqualTo("process-id");
    assertThat(entity.getEntityDescription()).isEqualTo(RejectionType.INVALID_STATE.name());
    assertThat(entity.getTenant().orElseThrow().tenantId()).isEqualTo("tenant-1");
  }

  @ParameterizedTest
  @EnumSource(RejectionType.class)
  void shouldAuditOnlyInvalidStateRejections(final RejectionType rejectionType) {
    // given
    final var record =
        suspensionRejection(
            ProcessDefinitionSuspensionIntent.SUSPEND,
            rejectionType,
            suspensionValue(123L, "", List.of()));

    // when / then
    assertThat(transformer.supports(record))
        .isEqualTo(rejectionType == RejectionType.INVALID_STATE);
  }

  private Record<ProcessDefinitionSuspensionRecordValue> suspensionRejection(
      final ProcessDefinitionSuspensionIntent intent,
      final RejectionType rejectionType,
      final ProcessDefinitionSuspensionRecordValue value) {
    return factory.generateRecord(
        ValueType.PROCESS_DEFINITION_SUSPENSION,
        r ->
            r.withRecordType(RecordType.COMMAND_REJECTION)
                .withRejectionType(rejectionType)
                .withIntent(intent)
                .withValue(value));
  }

  private Record<ProcessDefinitionSuspensionRecordValue> suspensionEvent(
      final ProcessDefinitionSuspensionIntent intent,
      final ProcessDefinitionSuspensionRecordValue value) {
    return factory.generateRecord(
        ValueType.PROCESS_DEFINITION_SUSPENSION,
        r ->
            r.withRecordType(RecordType.EVENT)
                .withIntent(intent)
                .withValue(value)
                // a user's request is not part of a batch operation
                .withBatchOperationReference(
                    RecordMetadataDecoder.batchOperationReferenceNullValue()));
  }

  private ProcessDefinitionSuspensionRecordValue suspensionValue(
      final long processDefinitionKey,
      final String bpmnProcessId,
      final List<ProcessDefinitionSuspensionResolvedVersionValue> resolvedVersions) {
    return suspensionValue(processDefinitionKey, bpmnProcessId, resolvedVersions, false, -1L);
  }

  private ProcessDefinitionSuspensionRecordValue suspensionValue(
      final long processDefinitionKey,
      final String bpmnProcessId,
      final List<ProcessDefinitionSuspensionResolvedVersionValue> resolvedVersions,
      final boolean includeProcessInstances,
      final long batchOperationKey) {
    return ImmutableProcessDefinitionSuspensionRecordValue.builder()
        .from(factory.generateObject(ProcessDefinitionSuspensionRecordValue.class))
        .withProcessDefinitionKey(processDefinitionKey)
        .withBpmnProcessId(bpmnProcessId)
        .withVersion(-1)
        .withTenantId("tenant-1")
        .withResolvedVersions(resolvedVersions)
        .withIncludeProcessInstances(includeProcessInstances)
        .withBatchOperationKey(batchOperationKey)
        .build();
  }

  private ProcessDefinitionSuspensionResolvedVersionValue version(
      final long processDefinitionKey, final ProcessDefinitionSuspensionOutcome outcome) {
    return ImmutableProcessDefinitionSuspensionResolvedVersionValue.builder()
        .withProcessDefinitionKey(processDefinitionKey)
        .withVersion(1)
        .withOutcome(outcome)
        .build();
  }
}

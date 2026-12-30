/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers.waitstate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity.PendingChange;
import io.camunda.zeebe.exporter.common.waitstate.WaitStateEntry.WaitStateType;
import io.camunda.zeebe.exporter.common.waitstate.transformers.JobBasedWaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ImmutableJobRecordValue;
import io.camunda.zeebe.protocol.record.value.JobKind;
import io.camunda.zeebe.protocol.record.value.JobListenerEventType;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import io.camunda.zeebe.util.DateUtil;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration test for the job wait-state handler produced by {@link
 * WaitStateHandlerBuilder} with {@link JobBasedWaitStateTransformer}.
 *
 * <p>Validates the full lifecycle: a {@code JOB.CREATED} event writes the wait-state entry, {@code
 * MIGRATED}/{@code FAILED}/{@code RETRIES_UPDATED} upsert it, and {@code COMPLETED}/{@code
 * CANCELED} remove it using the same stable document id (the jobKey).
 */
class JobWaitStateHandlerTest {

  private static final String INDEX_NAME = "test-wait-state";
  private static final long JOB_KEY = 999L;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final ObjectMapper objectMapper = new ObjectMapper();

  private WaitStateHandler<JobRecordValue> handler;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    handler =
        (WaitStateHandler<JobRecordValue>)
            WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
                .addTransformer(new JobBasedWaitStateTransformer())
                .build()
                .iterator()
                .next();
  }

  @Test
  void shouldCreateOnCreatedAndDeleteOnCompleted() {
    // given
    final var created = jobRecord(JobIntent.CREATED);
    final var completed = jobRecord(JobIntent.COMPLETED);

    // when / then
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
    assertThat(pendingChangeOf(completed)).isEqualTo(PendingChange.DELETE);
  }

  @Test
  void shouldUseTheSameDocumentIdForCreateAndRemoval() {
    // given
    final var created = jobRecord(JobIntent.CREATED);
    final var completed = jobRecord(JobIntent.COMPLETED);

    // when
    final var createIds = handler.generateIds(created);
    final var removeIds = handler.generateIds(completed);

    // then — same stable document id (jobKey) used for write and delete
    assertThat(createIds).containsExactly(String.valueOf(JOB_KEY));
    assertThat(removeIds).containsExactly(String.valueOf(JOB_KEY));
  }

  @Test
  void shouldWriteFullyPopulatedEntityOnJobCreated() throws Exception {
    // given
    final var jobValue =
        ImmutableJobRecordValue.builder()
            .from(factory.generateObject(JobRecordValue.class))
            .withType("payment-service")
            .withJobKind(JobKind.BPMN_ELEMENT)
            .withJobListenerEventType(JobListenerEventType.UNSPECIFIED)
            .withRetries(3)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .withElementId("task-payment")
            .withElementInstanceKey(300L)
            .withProcessInstanceKey(200L)
            .withRootProcessInstanceKey(100L)
            .withBpmnProcessId("payment-process")
            .withTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .build();
    final var record =
        cast(
            factory.generateRecord(
                ValueType.JOB,
                r ->
                    r.withKey(JOB_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(JobIntent.CREATED)
                        .withTimestamp(1_700_000_000_000L)
                        .withValue(jobValue)));
    final var entity = handler.createNewEntity(String.valueOf(JOB_KEY));

    // when
    handler.updateEntity(record, entity);

    // then
    assertThat(entity.getRootProcessInstanceKey()).isEqualTo(100L);
    assertThat(entity.getProcessInstanceKey()).isEqualTo(200L);
    assertThat(entity.getElementInstanceKey()).isEqualTo(300L);
    assertThat(entity.getElementId()).isEqualTo("task-payment");
    assertThat(entity.getElementType()).isEqualTo(BpmnElementType.SERVICE_TASK.name());
    assertThat(entity.getWaitStateType()).isEqualTo(WaitStateType.JOB.name());
    assertThat(entity.getBpmnProcessId()).isEqualTo("payment-process");
    assertThat(entity.getTenantId()).isEqualTo(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
    assertThat(entity.getStartDate())
        .isEqualTo(DateUtil.toOffsetDateTime(Instant.ofEpochMilli(1_700_000_000_000L)));

    // then — details serialised as JSON with all fields
    final var details = objectMapper.readTree(entity.getDetails());
    assertThat(details.get("jobKey").longValue()).isEqualTo(JOB_KEY);
    assertThat(details.get("jobType").textValue()).isEqualTo("payment-service");
    assertThat(details.get("jobKind").textValue()).isEqualTo(JobKind.BPMN_ELEMENT.name());
    assertThat(details.get("listenerEventType").isNull()).isTrue();
    assertThat(details.get("retries").intValue()).isEqualTo(3);
  }

  @Test
  void shouldFlushCreatedEntityToIndex() throws PersistenceException {
    // given
    final var entity =
        new WaitStateEntity().setPendingChange(PendingChange.CREATE).setId(String.valueOf(JOB_KEY));
    final var index = TargetIndex.mainIndex("test-index");
    final var batchRequest = mock(BatchRequest.class);

    // when
    handler.flush(index, entity, batchRequest);

    // then
    verify(batchRequest).add(eq(index), eq(entity));
  }

  @Test
  void shouldFlushRemovalAsDeleteFromIndexBySameId() throws PersistenceException {
    // given
    final var entity =
        new WaitStateEntity().setPendingChange(PendingChange.DELETE).setId(String.valueOf(JOB_KEY));
    final var index = TargetIndex.mainIndex("test-index");
    final var batchRequest = mock(BatchRequest.class);

    // when
    handler.flush(index, entity, batchRequest);

    // then
    verify(batchRequest).delete(index, String.valueOf(JOB_KEY));
  }

  @Test
  void shouldAlsoDeleteOnCanceledEvent() {
    // given
    final var canceled = jobRecord(JobIntent.CANCELED);

    // when / then
    assertThat(pendingChangeOf(canceled)).isEqualTo(PendingChange.DELETE);
  }

  @Test
  void shouldUpdateOnMigratedEventNotCreate() {
    // given
    final var migrated = jobRecord(JobIntent.MIGRATED);

    // when / then — MIGRATED updates an existing wait state
    assertThat(pendingChangeOf(migrated)).isEqualTo(PendingChange.UPDATE);
  }

  @Test
  void shouldMigratedDocumentIdMatchOriginal() {
    // given
    final var migrated = jobRecord(JobIntent.MIGRATED);

    // when
    final var ids = handler.generateIds(migrated);

    // then — same stable document id as CREATED so the upsert updates the existing entry
    assertThat(ids).containsExactly(String.valueOf(JOB_KEY));
  }

  @Test
  void shouldUpdateEntityElementIdOnJobMigrated() throws Exception {
    // given — a record with the post-migration elementId
    final var jobValue =
        ImmutableJobRecordValue.builder()
            .from(factory.generateObject(JobRecordValue.class))
            .withType("payment-service")
            .withJobKind(JobKind.BPMN_ELEMENT)
            .withJobListenerEventType(JobListenerEventType.UNSPECIFIED)
            .withRetries(3)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .withElementId("task-after-migration")
            .withElementInstanceKey(300L)
            .withProcessInstanceKey(200L)
            .withRootProcessInstanceKey(100L)
            .withTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .build();
    final var record =
        cast(
            factory.generateRecord(
                ValueType.JOB,
                r ->
                    r.withKey(JOB_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(JobIntent.MIGRATED)
                        .withValue(jobValue)));
    final var entity = handler.createNewEntity(String.valueOf(JOB_KEY));

    // when
    handler.updateEntity(record, entity);

    // then — entity reflects the post-migration element id (an update sends ELEMENT_ID +
    // DETAILS only)
    assertThat(entity.getElementId()).isEqualTo("task-after-migration");
    assertThat(entity.getElementType()).isEqualTo(BpmnElementType.SERVICE_TASK.name());
    assertThat(entity.getProcessInstanceKey()).isEqualTo(200L);
    assertThat(entity.getWaitStateType()).isEqualTo(WaitStateType.JOB.name());
    // the start date is only written on add so that updates keep the original wait start
    assertThat(entity.getStartDate()).isNull();
    final var details = objectMapper.readTree(entity.getDetails());
    assertThat(details.get("jobType").textValue()).isEqualTo("payment-service");
    assertThat(details.get("jobKind").textValue()).isEqualTo(JobKind.BPMN_ELEMENT.name());
  }

  @Test
  void shouldUpdateOnFailedAndRetriesUpdated() {
    // given
    final var failed = jobRecord(JobIntent.FAILED);
    final var retriesUpdated = jobRecord(JobIntent.RETRIES_UPDATED);
    final var created = jobRecord(JobIntent.CREATED);

    // when / then — FAILED and RETRIES_UPDATED are update intents; CREATED is not one of them
    assertThat(pendingChangeOf(failed)).isEqualTo(PendingChange.UPDATE);
    assertThat(pendingChangeOf(retriesUpdated)).isEqualTo(PendingChange.UPDATE);
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
  }

  @Test
  void shouldOnlyUpdateWithoutElementId() throws PersistenceException {
    // given — the transformer nulls a sentinel elementId to avoid overwriting the stored value
    final var id = String.valueOf(JOB_KEY);
    final var entity =
        new WaitStateEntity()
            .setId(id)
            .setPendingChange(PendingChange.UPDATE)
            .setDetails("{\"retries\":0}");
    final var index = TargetIndex.mainIndex("test-index");
    final var batchRequest = mock(BatchRequest.class);

    // when
    handler.flush(index, entity, batchRequest);

    // then — no upsert, and only DETAILS in the update map
    verify(batchRequest)
        .update(
            eq(index),
            eq(id),
            argThat(
                (Map<String, Object> map) ->
                    map.containsKey(WaitStateTemplate.DETAILS) && map.size() == 1));
  }

  @Test
  void shouldUpsertElementIdWhenPresentForMigration() throws PersistenceException {
    // given — MIGRATED: elementId and bpmnProcessId are populated with values from the target
    // process definition (bpmnProcessId changes on cross-process migration)
    final var id = String.valueOf(JOB_KEY);
    final var entity =
        new WaitStateEntity()
            .setId(id)
            .setPendingChange(PendingChange.UPDATE)
            .setElementId("task-after-migration")
            .setBpmnProcessId("target-process")
            .setDetails("{\"retries\":3}");
    final var index = TargetIndex.mainIndex("test-index");
    final var batchRequest = mock(BatchRequest.class);

    // when
    handler.flush(index, entity, batchRequest);

    // then — ELEMENT_ID, BPMN_PROCESS_ID and DETAILS are all sent
    verify(batchRequest)
        .upsert(
            eq(index),
            eq(id),
            eq(entity),
            argThat(
                map ->
                    map.containsKey(WaitStateTemplate.ELEMENT_ID)
                        && map.containsKey(WaitStateTemplate.BPMN_PROCESS_ID)
                        && map.containsKey(WaitStateTemplate.DETAILS)
                        && map.size() == 3));
  }

  @Test
  void shouldBuilderProduceExactlyOneHandler() {
    // when
    final var handlers =
        WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
            .addTransformer(new JobBasedWaitStateTransformer())
            .build();

    // then
    assertThat(handlers).singleElement().isInstanceOf(WaitStateHandler.class);
  }

  @SuppressWarnings("unchecked")
  private Record<JobRecordValue> jobRecord(final JobIntent intent) {
    return (Record<JobRecordValue>)
        (Record<? extends RecordValue>)
            factory.generateRecord(
                ValueType.JOB,
                r -> r.withKey(JOB_KEY).withRecordType(RecordType.EVENT).withIntent(intent));
  }

  private @Nullable PendingChange pendingChangeOf(final Record<JobRecordValue> record) {
    if (!handler.handlesRecord(record)) {
      return null;
    }
    final var entity = handler.createNewEntity(String.valueOf(record.getKey()));
    handler.updateEntity(record, entity);
    return entity.getPendingChange();
  }

  @SuppressWarnings("unchecked")
  private static Record<JobRecordValue> cast(final Record<? extends RecordValue> record) {
    return (Record<JobRecordValue>) record;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.waitstate.WaitStateHandlerBuilder;
import io.camunda.exporter.store.ExporterBatchWriter.Builder;
import io.camunda.search.test.utils.TestObjectMapper;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity.PendingChange;
import io.camunda.zeebe.exporter.common.waitstate.transformers.JobBasedWaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableJobRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import io.camunda.zeebe.util.DateUtil;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * All records of a job within a flush batch share one entity, which must end up as a single
 * operation. A stored document without an elementId cannot be read (#74384).
 */
class ExporterBatchWriterWaitStateTest {

  private static final long JOB_KEY = 999L;
  private static final String ID = String.valueOf(JOB_KEY);
  private static final String ELEMENT_ID = "task-payment";
  private static final String SENTINEL = "NO_CATCH_EVENT_FOUND";

  private final ProtocolFactory factory = new ProtocolFactory();
  private final BatchRequest batchRequest = mock(BatchRequest.class);
  private final ObjectMapper objectMapper = new ObjectMapper();

  @Test
  void shouldKeepElementIdWhenJobFailsInSameBatch() throws PersistenceException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.CREATED, ELEMENT_ID, 3));
    writer.addRecord(jobRecord(JobIntent.FAILED, ELEMENT_ID, 2));

    // when
    writer.flush(batchRequest);

    // then
    final var added = ArgumentCaptor.forClass(WaitStateEntity.class);
    verify(batchRequest).add(any(), added.capture());
    assertThat(added.getValue().getElementId()).isEqualTo(ELEMENT_ID);
  }

  @Test
  void shouldKeepElementIdWhenSentinelFollowsInSameBatch() throws PersistenceException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.CREATED, ELEMENT_ID, 3));
    writer.addRecord(jobRecord(JobIntent.RETRIES_UPDATED, SENTINEL, 2));

    // when
    writer.flush(batchRequest);

    // then
    final var added = ArgumentCaptor.forClass(WaitStateEntity.class);
    verify(batchRequest).add(any(), added.capture());
    assertThat(added.getValue().getElementId()).isEqualTo(ELEMENT_ID);
  }

  @Test
  void shouldUpsertElementIdWhenJobFails() throws PersistenceException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.FAILED, ELEMENT_ID, 2));

    // when
    writer.flush(batchRequest);

    // then
    final var upserted = ArgumentCaptor.forClass(WaitStateEntity.class);
    verify(batchRequest).upsert(any(), eq(ID), upserted.capture(), any());
    assertThat(upserted.getValue().getElementId()).isEqualTo(ELEMENT_ID);
  }

  @Test
  void shouldNotCreateDocumentWithoutElementId() throws PersistenceException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.RETRIES_UPDATED, SENTINEL, 2));

    // when
    writer.flush(batchRequest);

    // then
    verify(batchRequest).update(any(), eq(ID), anyMap());
    verify(batchRequest, never()).add(any(), any());
    verify(batchRequest, never()).upsert(any(), any(), any(), any());
  }

  @Test
  void shouldOnlyDeleteWhenJobCompletesInSameBatch() throws PersistenceException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.CREATED, ELEMENT_ID, 3));
    writer.addRecord(jobRecord(JobIntent.COMPLETED, ELEMENT_ID, 3));

    // when
    writer.flush(batchRequest);

    // then
    verify(batchRequest).delete(any(), eq(ID));
    verify(batchRequest).execute(any());
    verifyNoMoreInteractions(batchRequest);
  }

  @Test
  void shouldAddOnceWithReducedRetriesWhenJobFailsInSameBatch()
      throws PersistenceException, JsonProcessingException {
    // given
    final var writer = writer();
    writer.addRecord(jobRecord(JobIntent.CREATED, ELEMENT_ID, 3));
    writer.addRecord(jobRecord(JobIntent.FAILED, ELEMENT_ID, 2));

    // when
    writer.flush(batchRequest);

    // then
    final var added = ArgumentCaptor.forClass(WaitStateEntity.class);
    verify(batchRequest).add(any(), added.capture());
    verify(batchRequest).execute(any());
    verifyNoMoreInteractions(batchRequest);
    assertThat(objectMapper.readTree(added.getValue().getDetails()).get("retries").intValue())
        .isEqualTo(2);
  }

  @Test
  void shouldAddOnceWithMigratedElementIdAndOriginalStartDate() throws PersistenceException {
    // given
    final var writer = writer();
    final var created = jobRecord(JobIntent.CREATED, ELEMENT_ID, 3, 1_000L);
    writer.addRecord(created);
    writer.addRecord(jobRecord(JobIntent.MIGRATED, "task-after-migration", 3, 2_000L));

    // when
    writer.flush(batchRequest);

    // then
    final var added = ArgumentCaptor.forClass(WaitStateEntity.class);
    verify(batchRequest).add(any(), added.capture());
    verify(batchRequest).execute(any());
    verifyNoMoreInteractions(batchRequest);
    assertThat(added.getValue().getElementId()).isEqualTo("task-after-migration");
    assertThat(added.getValue().getStartDate())
        .isEqualTo(DateUtil.toOffsetDateTime(created.getTimestamp()));
  }

  @Test
  void shouldNotSerializePendingChange() {
    // given — the index mapping is strict
    final var entity = new WaitStateEntity().setPendingChange(PendingChange.CREATE);

    // when
    final var document = TestObjectMapper.objectMapper().valueToTree(entity);

    // then
    assertThat(document.toString()).doesNotContain("pendingChange");
  }

  private ExporterBatchWriter writer() {
    final var builder = Builder.begin();
    WaitStateHandlerBuilder.of("wait-state", objectMapper)
        .addTransformer(new JobBasedWaitStateTransformer())
        .build()
        .forEach(builder::withHandler);
    return builder.build();
  }

  private Record<JobRecordValue> jobRecord(
      final JobIntent intent, final String elementId, final int retries) {
    return jobRecord(intent, elementId, retries, 1_000L);
  }

  private Record<JobRecordValue> jobRecord(
      final JobIntent intent, final String elementId, final int retries, final long timestamp) {
    final JobRecordValue value =
        ImmutableJobRecordValue.builder()
            .from(factory.generateObject(JobRecordValue.class))
            .withElementId(elementId)
            .withRetries(retries)
            .build();
    return factory.generateRecord(
        ValueType.JOB,
        r ->
            r.withKey(JOB_KEY)
                .withRecordType(RecordType.EVENT)
                .withIntent(intent)
                .withTimestamp(timestamp)
                .withValue(value));
  }
}

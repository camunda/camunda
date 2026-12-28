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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.waitstate.WaitStateHandlerBuilder;
import io.camunda.exporter.store.ExporterBatchWriter.Builder;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import io.camunda.zeebe.exporter.common.waitstate.transformers.JobBasedWaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableJobRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The wait-state handlers share one entity per job within a flush batch, and a stored document
 * without an elementId cannot be read (#74384).
 */
class ExporterBatchWriterWaitStateTest {

  private static final long JOB_KEY = 999L;
  private static final String ID = String.valueOf(JOB_KEY);
  private static final String ELEMENT_ID = "task-payment";
  private static final String SENTINEL = "NO_CATCH_EVENT_FOUND";

  private final ProtocolFactory factory = new ProtocolFactory();
  private final BatchRequest batchRequest = mock(BatchRequest.class);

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

  private ExporterBatchWriter writer() {
    final var builder = Builder.begin();
    WaitStateHandlerBuilder.of("wait-state", new ObjectMapper())
        .addTransformer(new JobBasedWaitStateTransformer())
        .build()
        .forEach(builder::withHandler);
    return builder.build();
  }

  private Record<JobRecordValue> jobRecord(
      final JobIntent intent, final String elementId, final int retries) {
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
                .withValue(value));
  }
}

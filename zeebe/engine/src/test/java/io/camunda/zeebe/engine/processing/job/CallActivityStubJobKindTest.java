/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.job;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.Records;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.JobBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.JobKind;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * No engine code creates a {@link JobKind#CALL_ACTIVITY_STUB} job yet, so the tests write a
 * stub-kind {@link JobIntent#CREATED} event directly and check how the engine treats the job.
 *
 * <p>TODO #71974: replace with a BPMN-driven test that also asserts {@code elementType =
 * CALL_ACTIVITY}.
 */
public final class CallActivityStubJobKindTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final AtomicLong STUB_KEY_SEQUENCE = new AtomicLong(1L << 40);

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldActivateCallActivityStubJobWithProcessVariables() {
    // given
    final String stubType = Strings.newRandomValidBpmnId();
    final long stubKey = createCallActivityStubJob(stubType);

    // when
    final Record<JobBatchRecordValue> batch = ENGINE.jobs().withType(stubType).activate();

    // then
    assertThat(batch.getValue().getJobKeys()).containsExactly(stubKey);
    final JobRecordValue activatedJob = batch.getValue().getJobs().getFirst();
    assertThat(activatedJob.getJobKind()).isEqualTo(JobKind.CALL_ACTIVITY_STUB);
    assertThat(activatedJob.getVariables()).isEqualTo(Map.of("a", 1));
  }

  @Test
  public void shouldCreateJobNoRetriesIncidentForCallActivityStubJob() {
    // given
    final String stubType = Strings.newRandomValidBpmnId();
    final long stubKey = createCallActivityStubJob(stubType);
    ENGINE.jobs().withType(stubType).activate();

    // when
    ENGINE.job().withKey(stubKey).withRetries(0).fail();

    // then
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED).withJobKey(stubKey).getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.JOB_NO_RETRIES);
    assertThat(incident.getValue().getJobKey()).isEqualTo(stubKey);
  }

  private static long createCallActivityStubJob(final String stubType) {
    final Record<JobRecordValue> serviceTaskJob =
        ENGINE.createJob(
            Strings.newRandomValidBpmnId(), Strings.newRandomValidBpmnId(), Map.of("a", 1));

    final JobRecord stubJob = Records.cloneValue(serviceTaskJob.getValue());
    stubJob.setJobKind(JobKind.CALL_ACTIVITY_STUB).setType(stubType).setRetries(1);
    // replaying the forged event raises the key generator to stubKey, so keep each stub key a large
    // stride apart to stay clear of the keys the engine allocates after the restart
    final long stubKey = Protocol.encodePartitionId(1, STUB_KEY_SEQUENCE.addAndGet(1L << 20));

    // a written event is only applied on replay, so restart the engine around the write
    ENGINE.stop();
    ENGINE.writeRecords(
        RecordToWrite.event()
            .job(JobIntent.CREATED, stubJob)
            .key(stubKey)
            .recordVersion(serviceTaskJob.getRecordVersion()));
    ENGINE.start();

    return stubKey;
  }
}

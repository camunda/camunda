/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.metrics;

import static io.camunda.zeebe.test.util.record.RecordingExporter.incidentRecords;
import static io.camunda.zeebe.test.util.record.RecordingExporter.jobBatchRecords;
import static io.camunda.zeebe.test.util.record.RecordingExporter.jobRecords;
import static io.camunda.zeebe.test.util.record.RecordingExporter.processInstanceRecords;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordingJobStreamer;
import io.camunda.zeebe.engine.util.RecordingJobStreamer.RecordingJobStream;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationPropertiesImpl;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobBatchIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.time.Duration;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

public class ActivatableJobsMetricsTest {

  public final RecordingJobStreamer jobStreamer = new RecordingJobStreamer();

  @Rule public final EngineRule engine = EngineRule.singlePartition().withJobStreamer(jobStreamer);

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  private String jobType;
  private String processId;

  @Before
  public void setUp() {
    jobType = Strings.newRandomValidBpmnId();
    processId = Strings.newRandomValidBpmnId();
  }

  @Test
  public void shouldCountCreatedJob() {
    // given
    // when
    engine.createJob(jobType, processId);

    // then
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldNotCountActivatedJob() {
    // given
    engine.createJob(jobType, processId);
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());

    // when
    activateJob();

    // then
    jobBatchRecords(JobBatchIntent.ACTIVATED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());
  }

  @Test
  public void shouldCountJobFailedWithRetries() {
    // given
    engine.createJob(jobType, processId);
    final long jobKey = activateJob();

    // when
    engine.job().withKey(jobKey).withRetries(1).fail();

    // then
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldNotCountJobFailedWithoutRetries() {
    // given
    engine.createJob(jobType, processId);
    final long jobKey = activateJob();

    // when
    engine.job().withKey(jobKey).withRetries(0).fail();

    // then
    jobRecords(JobIntent.FAILED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());
  }

  @Test
  public void shouldCountJobAgainAfterBackoff() {
    // given
    final Duration backOff = Duration.ofDays(1);
    engine.createJob(jobType, processId);
    final long jobKey = activateJob();
    engine.job().withKey(jobKey).withRetries(3).withBackOff(backOff).fail();
    jobRecords(JobIntent.FAILED).withType(jobType).await();

    // then - during the backoff the job is not activatable
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());

    // when
    engine.increaseTime(backOff.plusSeconds(1));

    // then
    jobRecords(JobIntent.RECURRED_AFTER_BACKOFF).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldCountTimedOutJob() {
    // given
    engine.createJob(jobType, processId);
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
    engine.jobs().withType(jobType).withTimeout(10L).activate();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());

    // when
    engine.increaseTime(EngineConfiguration.DEFAULT_JOBS_TIMEOUT_POLLING_INTERVAL);

    // then
    jobRecords(JobIntent.TIMED_OUT).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldNotCountCompletedJob() {
    // given
    engine.createJob(jobType, processId);
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
    final long jobKey = activateJob();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());

    // when
    engine.job().withKey(jobKey).complete();

    // then
    jobRecords(JobIntent.COMPLETED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());
  }

  @Test
  public void shouldNotCountJobOfCanceledInstance() {
    // given
    final Record<JobRecordValue> created = engine.createJob(jobType, processId);
    final long processInstanceKey = created.getValue().getProcessInstanceKey();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());

    // when
    engine.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    jobRecords(JobIntent.CANCELED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());
  }

  @Test
  public void shouldNotCountJobOfSuspendedInstanceUntilResumed() {
    // given
    final Record<JobRecordValue> created = engine.createJob(jobType, processId);
    final long processInstanceKey = created.getValue().getProcessInstanceKey();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());

    // when
    engine.processInstance().withInstanceKey(processInstanceKey).suspend();

    // then
    jobRecords(JobIntent.SUSPENDED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());

    // when
    engine.processInstance().withInstanceKey(processInstanceKey).resume();

    // then
    jobRecords(JobIntent.RESUMED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldCountJobAgainAfterIncidentResolved() {
    // given
    final Record<JobRecordValue> created = engine.createJob(jobType, processId);
    final long processInstanceKey = created.getValue().getProcessInstanceKey();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
    final long jobKey = activateJob();
    engine.job().withKey(jobKey).withRetries(0).fail();
    incidentRecords(IncidentIntent.CREATED).withProcessInstanceKey(processInstanceKey).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());

    // when
    engine.job().ofInstance(processInstanceKey).withType(jobType).withRetries(1).updateRetries();
    engine.incident().ofInstance(processInstanceKey).resolve();

    // then
    incidentRecords(IncidentIntent.RESOLVED).withProcessInstanceKey(processInstanceKey).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isOne());
  }

  @Test
  public void shouldNotCountPushedJob() {
    // given
    final RecordingJobStream jobStream = registerJobStream();

    // when
    engine.createJob(jobType, processId);

    // then
    await().untilAsserted(() -> assertThat(jobStream.getActivatedJobs()).hasSize(1));
    jobBatchRecords(JobBatchIntent.ACTIVATED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isZero());
  }

  @Test
  public void shouldRestoreCountAfterRestart() {
    // given
    engine.createJob(jobType, processId);
    engine.processInstance().ofBpmnProcessId(processId).create();
    engine.processInstance().ofBpmnProcessId(processId).create();
    await().untilAsserted(() -> assertThat(activatableJobs()).isEqualTo(3));
    engine.jobs().withType(jobType).withMaxJobsToActivate(1).activate();
    jobBatchRecords(JobBatchIntent.ACTIVATED).withType(jobType).await();
    await().untilAsserted(() -> assertThat(activatableJobs()).isEqualTo(2));

    // when
    // the registry may outlive the restart, so drop the gauge to make the pre-restart value stale
    final var registry = engine.getMeterRegistry();
    final var gauge = registry.get("zeebe.job.activatable.count").gauge();
    engine.snapshot();
    engine.stop();
    registry.remove(gauge);
    engine.start();

    // then
    await().untilAsserted(() -> assertThat(activatableJobs()).isEqualTo(2));
  }

  @Test
  public void shouldCountJobsOfMultiInstanceTask() {
    // given
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .multiInstance()
                            .parallel()
                            .zeebeInputCollectionExpression("items")
                            .multiInstanceDone()
                            .done())
                .endEvent()
                .done())
        .deploy();

    // when
    engine
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable("items", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        .create();

    // then
    await().untilAsserted(() -> assertThat(activatableJobs()).isEqualTo(10));
  }

  @Test
  public void shouldNotChangeGaugeForCommandsWithoutJobTransitions() {
    // given
    engine
        .deployment()
        .withXmlResource(Bpmn.createExecutableProcess(processId).startEvent().endEvent().done())
        .deploy();

    // when
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // then
    processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();
    assertThat(activatableJobs()).isZero();
  }

  private long activateJob() {
    return engine.jobs().withType(jobType).activate().getValue().getJobKeys().getFirst();
  }

  private RecordingJobStream registerJobStream() {
    final var properties =
        new JobActivationPropertiesImpl()
            .setWorker(BufferUtil.wrapString("test"), 0, "test".length())
            .setTimeout(30_000L)
            .setTenantIds(List.of(TenantOwned.DEFAULT_TENANT_IDENTIFIER));
    return jobStreamer.addJobStream(BufferUtil.wrapString(jobType), properties);
  }

  private Double activatableJobs() {
    return engine.getMeterRegistry().get("zeebe.job.activatable.count").gauge().value();
  }
}

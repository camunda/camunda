/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.metrics;

import static io.camunda.zeebe.test.util.record.RecordingExporter.jobRecords;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

public class ActivatableJobsMetricsBatchRetryTest {

  // Each item is written into its child's scope, so the children of one batch together exceed the
  // 4 MiB record batch limit and force the batch to be rolled back and retried with fewer commands.
  private static final int ITEM_COUNT = 10;
  private static final String ITEM_PAYLOAD = "x".repeat(300 * 1024);
  private static final String RETRY_COUNTER = "zeebe.stream.processor.batch.processing.retry";

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldCountEachJobOfARetriedBatchOnce() {
    // given
    final String jobType = Strings.newRandomValidBpmnId();
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .multiInstance(
                                m ->
                                    m.zeebeInputCollectionExpression("items")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done())
        .deploy();
    final double retriesBefore = retryCount();

    // when
    final long processInstanceKey =
        engine.processInstance().ofBpmnProcessId(processId).withVariable("items", items()).create();

    // then
    final var createdJobs =
        jobRecords(JobIntent.CREATED)
            .withType(jobType)
            .withProcessInstanceKey(processInstanceKey)
            .limit(ITEM_COUNT)
            .asList();
    assertThat(createdJobs).hasSize(ITEM_COUNT);
    assertThat(retryCount())
        .as("the batch must have been retried, otherwise the test does not cover the rollback")
        .isGreaterThan(retriesBefore);
    await().untilAsserted(() -> assertThat(activatableJobs()).isEqualTo(ITEM_COUNT));
  }

  private static List<String> items() {
    return IntStream.range(0, ITEM_COUNT).mapToObj(i -> ITEM_PAYLOAD).toList();
  }

  private double retryCount() {
    return engine.getMeterRegistry().get(RETRY_COUNTER).counter().count();
  }

  private Double activatableJobs() {
    return engine.getMeterRegistry().get("zeebe.job.activatable.count").gauge().value();
  }
}

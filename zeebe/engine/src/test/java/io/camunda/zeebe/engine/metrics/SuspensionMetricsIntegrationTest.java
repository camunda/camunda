/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

public class SuspensionMetricsIntegrationTest {

  @Rule public final EngineRule engine = EngineRule.singlePartition();
  @Rule public final TestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldRecordSuspendAndResumeMetrics() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId).startEvent().userTask().endEvent().done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // when — suspend
    engine.processInstance().withInstanceKey(piKey).suspend();

    // then
    assertThat(suspensionCounter("suspended")).isOne();

    // when — resume
    engine.processInstance().withInstanceKey(piKey).resume();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.RESUMED)
        .withProcessInstanceKey(piKey)
        .await();

    // then
    assertThat(suspensionCounter("resumed")).isOne();
  }

  @Test
  public void shouldRecordJobSuspensionMetrics() {
    // given — a process with a service task that has an active job
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType("test"))
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.jobRecords(JobIntent.CREATED).withProcessInstanceKey(piKey).await();

    // when — suspend (parks the job)
    engine.processInstance().withInstanceKey(piKey).suspend();

    // then
    RecordingExporter.jobRecords(JobIntent.SUSPENDED).withProcessInstanceKey(piKey).await();
    assertThat(jobSuspensionCounter("suspended"))
        .describedAs("job suspended count")
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  public void shouldRecordCommandBufferingMetrics() {
    // given — a process waiting on a message catch event (has an open message subscription)
    final String processId = Strings.newRandomValidBpmnId();
    final String messageName = Strings.newRandomValidBpmnId();
    final String correlationKey = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .intermediateCatchEvent(
                    "msg",
                    e ->
                        e.message(
                            m ->
                                m.name(messageName)
                                    .zeebeCorrelationKey("=\"%s\"".formatted(correlationKey))))
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(piKey)
        .await();

    // when — suspend tears down the message subscription; the DELETE ack buffers a REOPEN
    engine.processInstance().withInstanceKey(piKey).suspend();
    RecordingExporter.records().withIntent(BufferedCommandIntent.BUFFERED).await();

    // then
    assertThat(bufferedCommandCounter("buffered"))
        .describedAs("buffered command count")
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  public void shouldRecordDroppedCommandsOnTerminationWhileSuspended() {
    // given — a suspended instance with a buffered REOPEN command
    final String processId = Strings.newRandomValidBpmnId();
    final String messageName = Strings.newRandomValidBpmnId();
    final String correlationKey = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .intermediateCatchEvent(
                    "msg",
                    e ->
                        e.message(
                            m ->
                                m.name(messageName)
                                    .zeebeCorrelationKey("=\"%s\"".formatted(correlationKey))))
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(piKey)
        .await();
    engine.processInstance().withInstanceKey(piKey).suspend();
    RecordingExporter.records().withIntent(BufferedCommandIntent.BUFFERED).await();

    // when — cancel while suspended, dropping the buffered command
    engine.processInstance().withInstanceKey(piKey).cancel();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
        .withProcessInstanceKey(piKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    // then
    assertThat(bufferedCommandCounter("dropped"))
        .describedAs("dropped command count")
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  public void shouldRecordUserTaskSuspensionMetrics() {
    // given — a process with an active Zeebe user task
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", u -> u.zeebeUserTask())
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.userTaskRecords(UserTaskIntent.CREATED).withProcessInstanceKey(piKey).await();
    final double suspendedBefore = userTaskSuspensionCounter("suspended");
    final double resumedBefore = userTaskSuspensionCounter("resumed");

    // when — suspend
    engine.processInstance().withInstanceKey(piKey).suspend();
    RecordingExporter.userTaskRecords(UserTaskIntent.SUSPENDED)
        .withProcessInstanceKey(piKey)
        .await();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
        .withProcessInstanceKey(piKey)
        .await();

    // then
    assertThat(userTaskSuspensionCounter("suspended") - suspendedBefore).isEqualTo(1.0);

    // when — resume
    engine.processInstance().withInstanceKey(piKey).resume();
    RecordingExporter.userTaskRecords(UserTaskIntent.RESUMED).withProcessInstanceKey(piKey).await();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.RESUMED)
        .withProcessInstanceKey(piKey)
        .await();

    // then
    assertThat(userTaskSuspensionCounter("resumed") - resumedBefore).isEqualTo(1.0);
  }

  @Test
  public void shouldCountEachUserTaskOnceIncludingNestedOnes() {
    // given — two parallel user tasks plus one inside an embedded sub-process
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .parallelGateway("fork")
                .userTask("task1", u -> u.zeebeUserTask())
                .endEvent()
                .moveToNode("fork")
                .userTask("task2", u -> u.zeebeUserTask())
                .endEvent()
                .moveToNode("fork")
                .subProcess(
                    "sub",
                    s ->
                        s.embeddedSubProcess()
                            .startEvent()
                            .userTask("task3", u -> u.zeebeUserTask())
                            .endEvent())
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.userTaskRecords(UserTaskIntent.CREATED)
        .withProcessInstanceKey(piKey)
        .limit(3)
        .await();
    final double suspendedBefore = userTaskSuspensionCounter("suspended");
    final double resumedBefore = userTaskSuspensionCounter("resumed");

    // when
    engine.processInstance().withInstanceKey(piKey).suspend();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
        .withProcessInstanceKey(piKey)
        .await();
    engine.processInstance().withInstanceKey(piKey).resume();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.RESUMED)
        .withProcessInstanceKey(piKey)
        .await();

    // then
    assertThat(userTaskSuspensionCounter("suspended") - suspendedBefore).isEqualTo(3.0);
    assertThat(userTaskSuspensionCounter("resumed") - resumedBefore).isEqualTo(3.0);
  }

  @Test
  public void shouldRecordSuspendDuration() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", u -> u.zeebeUserTask())
                .endEvent()
                .done())
        .deploy();
    final long piKey = engine.processInstance().ofBpmnProcessId(processId).create();
    final long countBefore = recordedSuspendDurations();

    // when
    engine.processInstance().withInstanceKey(piKey).suspend();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
        .withProcessInstanceKey(piKey)
        .await();

    // then
    assertThat(recordedSuspendDurations() - countBefore).isEqualTo(1L);
  }

  @Test
  public void shouldCountEachSuspendedAndResumedProcessDefinitionVersion() {
    // given - two versions of the same process
    final String processId = Strings.newRandomValidBpmnId();
    deployVersion(processId, "v1");
    deployVersion(processId, "v2");
    final double suspendedBefore = processDefinitionSuspensionCounter("suspended");
    final double resumedBefore = processDefinitionSuspensionCounter("resumed");

    // when
    engine.processDefinitionSuspension().withBpmnProcessId(processId).suspend();

    // then
    assertThat(processDefinitionSuspensionCounter("suspended") - suspendedBefore).isEqualTo(2.0);

    // when
    engine.processDefinitionSuspension().withBpmnProcessId(processId).resume();

    // then
    assertThat(processDefinitionSuspensionCounter("resumed") - resumedBefore).isEqualTo(2.0);
  }

  @Test
  public void shouldNotCountProcessDefinitionVersionThatIsAlreadySuspended() {
    // given - the first of two versions is already suspended
    final String processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployVersion(processId, "v1");
    deployVersion(processId, "v2");
    engine.processDefinitionSuspension().withProcessDefinitionKey(firstVersionKey).suspend();
    final double suspendedBefore = processDefinitionSuspensionCounter("suspended");

    // when - all versions are suspended
    engine.processDefinitionSuspension().withBpmnProcessId(processId).suspend();

    // then - only the second version changed
    assertThat(processDefinitionSuspensionCounter("suspended") - suspendedBefore).isEqualTo(1.0);
  }

  @Test
  public void shouldNotCountProcessDefinitionVersionThatIsAlreadyResumed() {
    // given - only the first of two versions is suspended
    final String processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployVersion(processId, "v1");
    deployVersion(processId, "v2");
    engine.processDefinitionSuspension().withProcessDefinitionKey(firstVersionKey).suspend();
    final double resumedBefore = processDefinitionSuspensionCounter("resumed");

    // when - all versions are resumed
    engine.processDefinitionSuspension().withBpmnProcessId(processId).resume();

    // then - only the first version changed
    assertThat(processDefinitionSuspensionCounter("resumed") - resumedBefore).isEqualTo(1.0);
  }

  private long deployVersion(final String processId, final String taskName) {
    return engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", u -> u.name(taskName))
                .endEvent()
                .done())
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private double processDefinitionSuspensionCounter(final String action) {
    return registry()
        .get("zeebe.process.definition.suspension.events.total")
        .tag("action", action)
        .counter()
        .count();
  }

  private MeterRegistry registry() {
    return engine.getMeterRegistry();
  }

  private double suspensionCounter(final String action) {
    return registry()
        .get("zeebe.process.instance.suspension.events.total")
        .tag("action", action)
        .counter()
        .count();
  }

  private double jobSuspensionCounter(final String action) {
    return registry()
        .get("zeebe.job.suspension.events.total")
        .tag("action", action)
        .counter()
        .count();
  }

  private long recordedSuspendDurations() {
    return registry().get("zeebe.process.instance.suspend.duration").timer().count();
  }

  private double userTaskSuspensionCounter(final String action) {
    final var counter =
        registry().find("zeebe.user.task.suspension.events.total").tag("action", action).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double bufferedCommandCounter(final String action) {
    return registry()
        .get("zeebe.buffered.commands.events.total")
        .tag("action", action)
        .counter()
        .count();
  }
}

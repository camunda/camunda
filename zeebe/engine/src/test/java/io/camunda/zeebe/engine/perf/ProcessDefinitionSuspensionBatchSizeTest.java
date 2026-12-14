/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.perf;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.perf.TestEngine.TestContext;
import io.camunda.zeebe.engine.util.client.ProcessInstanceClient;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stress test for suspending and resuming all versions of a process definition by BPMN process ID.
 * Each changed version writes one {@code Process} event, so enough versions exceed the 4 MB batch
 * limit. The log shows at which version count that happens. The assertions lock in that the command
 * then changes nothing: either all versions are suspended (or resumed), or the command is rejected
 * and new instances are created as before.
 */
@Tag("performance")
class ProcessDefinitionSuspensionBatchSizeTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(ProcessDefinitionSuspensionBatchSizeTest.class.getName());

  private static final String TARGET = "target";
  private static final String TOO_LARGE_REASON = "exceed the maximum batch size";
  private static final long GENEROUS_WAIT_TIME_MS = Duration.ofSeconds(30).toMillis();

  @ParameterizedTest
  @ValueSource(ints = {1000, 5000, 10000})
  void shouldSuspendAllVersionsOrRejectWithoutChange(final int versionCount) throws Throwable {
    final TestContext ctx = TestEngine.createTestContext();
    try {
      final TestEngine engine = TestEngine.createSinglePartitionEngine(ctx);
      final ProcessInstanceClient piClient = engine.createProcessInstanceClient();
      resetExporter();

      // given
      final var versionKeys =
          engine.deployVersions(versionCount, ProcessDefinitionSuspensionBatchSizeTest::target);
      engine.reset();
      resetExporter();

      // when
      final var suspension =
          engine.createProcessDefinitionSuspensionClient().withBpmnProcessId(TARGET).trySuspend();
      logResult("Suspend", versionCount, suspension);

      // then
      if (isAccepted(suspension)) {
        assertThat(suspension.getValue().getResolvedVersions()).hasSize(versionCount);
        assertThat(changedVersionKeys(suspension, ProcessIntent.SUSPENDED, versionCount))
            .containsExactlyInAnyOrderElementsOf(versionKeys);
        piClient.ofBpmnProcessId(TARGET).expectRejection().create();
      } else {
        assertTooLarge(suspension);
        assertThat(processEventsBefore(suspension, ProcessIntent.SUSPENDED)).isEmpty();
        piClient.ofBpmnProcessId(TARGET).create();
        piClient.ofBpmnProcessId(TARGET).withVersion(1).create();
      }
    } finally {
      ctx.close();
      RecordingExporter.reset();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1000, 5000, 10000})
  void shouldResumeAllVersionsOrRejectWithoutChange(final int versionCount) throws Throwable {
    final TestContext ctx = TestEngine.createTestContext();
    try {
      final TestEngine engine = TestEngine.createSinglePartitionEngine(ctx);
      final ProcessInstanceClient piClient = engine.createProcessInstanceClient();
      resetExporter();

      // given
      final var versionKeys =
          engine.deployVersions(versionCount, ProcessDefinitionSuspensionBatchSizeTest::target);
      // suspended one at a time, so the setup stays within the batch limit
      resetExporter();
      for (int i = 0; i < versionKeys.size(); i++) {
        engine
            .createProcessDefinitionSuspensionClient()
            .withProcessDefinitionKey(versionKeys.get(i))
            .suspend();
        if (i % 1000 == 999) {
          engine.reset();
          resetExporter();
        }
      }
      engine.reset();
      resetExporter();

      // when
      final var resumption =
          engine.createProcessDefinitionSuspensionClient().withBpmnProcessId(TARGET).tryResume();
      logResult("Resume", versionCount, resumption);

      // then
      if (isAccepted(resumption)) {
        assertThat(resumption.getValue().getResolvedVersions()).hasSize(versionCount);
        assertThat(changedVersionKeys(resumption, ProcessIntent.RESUMED, versionCount))
            .containsExactlyInAnyOrderElementsOf(versionKeys);
        piClient.ofBpmnProcessId(TARGET).create();
      } else {
        assertTooLarge(resumption);
        assertThat(processEventsBefore(resumption, ProcessIntent.RESUMED)).isEmpty();
        piClient.ofBpmnProcessId(TARGET).expectRejection().create();
        piClient.ofBpmnProcessId(TARGET).withVersion(1).expectRejection().create();
      }
    } finally {
      ctx.close();
      RecordingExporter.reset();
    }
  }

  /** The process name carries the version, so every deployment creates a new version. */
  private static BpmnModelInstance target(final int version) {
    return Bpmn.createExecutableProcess(TARGET).name("v" + version).startEvent().endEvent().done();
  }

  private static void resetExporter() {
    RecordingExporter.reset();
    RecordingExporter.setMaximumWaitTime(GENEROUS_WAIT_TIME_MS);
  }

  private static boolean isAccepted(final Record<ProcessDefinitionSuspensionRecordValue> result) {
    return result.getRecordType() == RecordType.EVENT;
  }

  /** Keys of the versions the accepted command wrote a {@code Process} event with intent for. */
  private static List<Long> changedVersionKeys(
      final Record<ProcessDefinitionSuspensionRecordValue> result,
      final ProcessIntent intent,
      final int versionCount) {
    return RecordingExporter.processRecords(intent)
        .withSourceRecordPosition(result.getSourceRecordPosition())
        .limit(versionCount)
        .map(record -> record.getValue().getProcessDefinitionKey())
        .toList();
  }

  /**
   * {@code Process} events with intent that the command wrote. A rejected command's batch holds
   * only the rejection, so reading up to it sees every record the command could have written.
   */
  private static List<Record<RecordValue>> processEventsBefore(
      final Record<ProcessDefinitionSuspensionRecordValue> rejection, final ProcessIntent intent) {
    return RecordingExporter.records()
        .limit(record -> record.getPosition() >= rejection.getPosition())
        .filter(
            record ->
                record.getValueType() == ValueType.PROCESS
                    && record.getIntent() == intent
                    && record.getSourceRecordPosition() == rejection.getSourceRecordPosition())
        .toList();
  }

  private static void assertTooLarge(final Record<ProcessDefinitionSuspensionRecordValue> result) {
    assertThat(result.getRejectionType()).isEqualTo(RejectionType.INVALID_ARGUMENT);
    assertThat(result.getRejectionReason()).contains(TOO_LARGE_REASON);
  }

  private static void logResult(
      final String action,
      final int versionCount,
      final Record<ProcessDefinitionSuspensionRecordValue> result) {
    if (isAccepted(result)) {
      LOG.info("{} of {} versions SUCCEEDED", action, versionCount);
    } else {
      LOG.info(
          "{} of {} versions REJECTED ({}): {}",
          action,
          versionCount,
          result.getRejectionType(),
          result.getRejectionReason());
    }
  }
}

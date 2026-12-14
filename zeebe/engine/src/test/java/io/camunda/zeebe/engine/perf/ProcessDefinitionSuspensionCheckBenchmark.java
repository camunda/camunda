/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.perf;

import io.camunda.zeebe.engine.perf.TestEngine.TestContext;
import io.camunda.zeebe.engine.util.client.ProcessInstanceClient;
import io.camunda.zeebe.engine.util.client.PublishMessageClient;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.jmh.JMHTestCase;
import io.camunda.zeebe.test.util.junit.JMHTest;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Benchmarks process instance creation throughput on the creation paths that check whether the
 * process definition is suspended. Compare each row to the row with no suspended definitions and no
 * suspended newer versions of the same path and run, or run the same parameters on a commit without
 * the check for the absolute overhead.
 *
 * <p>Each operation ends when the instance of the target is activated, which is after both
 * suspension checks: the one on the creation command and the one on activating the process. The
 * rest of the instance, up to its job, is processed before the teardown's cancellation completes,
 * outside the measured time.
 *
 * <ul>
 *   <li>{@code suspendedDefinitionCount}: other process definitions that are suspended, so the
 *       column family the check looks up is not empty.
 *   <li>{@code suspendedNewerVersionCount}: versions of the target deployed after the version that
 *       takes the instances, all suspended. Creation by latest version, call activities and the
 *       start event handover skip them one at a time; creation by key does not look at them.
 * </ul>
 */
@Warmup(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(
    value = 1,
    jvmArgs = {"-Xmx4g", "-Xms4g", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"})
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(org.openjdk.jmh.annotations.Scope.Benchmark)
public class ProcessDefinitionSuspensionCheckBenchmark {

  private static final Logger LOG =
      LoggerFactory.getLogger(ProcessDefinitionSuspensionCheckBenchmark.class.getName());

  private static final String TARGET = "target";
  private static final String PARENT = "parent";
  private static final String START_MESSAGE = "start";
  private static final String JOB_TYPE = "task";
  private static final int OTHER_DEFINITIONS_PER_DEPLOYMENT = 10;
  private static final long MAXIMUM_WAIT_TIME_MS = Duration.ofSeconds(60).toMillis();

  @Param({"BY_KEY", "LATEST", "CALL_ACTIVITY", "MESSAGE_START"})
  private CreationPath path;

  @Param({"0", "100", "1000"})
  private int suspendedDefinitionCount;

  @Param({"0", "10", "1000", "10000"})
  private int suspendedNewerVersionCount;

  private TestContext testContext;
  private TestEngine engine;
  private ProcessInstanceClient processInstanceClient;
  private PublishMessageClient publishMessageClient;
  private long activeVersionKey;
  private long rootInstanceKey;
  private long correlationKeyCounter;

  @Setup
  public void setup() throws Throwable {
    testContext = TestEngine.createTestContext();
    engine = TestEngine.createSinglePartitionEngine(testContext);
    processInstanceClient = engine.createProcessInstanceClient();
    publishMessageClient =
        engine.createPublishMessageClient().withName(START_MESSAGE).withTimeToLive(0);

    suspendOtherDefinitions();

    LOG.info(
        "Deploying {} suspended newer versions of '{}'...", suspendedNewerVersionCount, TARGET);
    final List<Long> versionKeys =
        engine.deployVersions(
            1 + suspendedNewerVersionCount, ProcessDefinitionSuspensionCheckBenchmark::target);
    activeVersionKey = versionKeys.getFirst();
    RecordingExporter.setMaximumWaitTime(MAXIMUM_WAIT_TIME_MS);
    for (int version = 2; version <= versionKeys.size(); version++) {
      engine
          .createProcessDefinitionSuspensionClient()
          .withBpmnProcessId(TARGET)
          .withVersion(version)
          .suspend();
      if (version % 1000 == 0) {
        engine.reset();
        RecordingExporter.setMaximumWaitTime(MAXIMUM_WAIT_TIME_MS);
      }
    }

    engine
        .createDeploymentClient()
        .withXmlResource(
            Bpmn.createExecutableProcess(PARENT)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(TARGET))
                .endEvent()
                .done())
        .deploy();

    LOG.info("Setup complete.");
    engine.reset();
  }

  @TearDown
  public void tearDown() {
    testContext.close();
  }

  /**
   * With 10,000 suspended newer versions, one creation by latest version or call activity, and one
   * suspension of the latest version, takes several seconds. The wait time is set again on every
   * invocation, because each {@code engine.reset()} sets it back to the default of 5 seconds.
   */
  @Setup(Level.Invocation)
  public void prepareInvocation() {
    RecordingExporter.setMaximumWaitTime(MAXIMUM_WAIT_TIME_MS);
  }

  @TearDown(Level.Invocation)
  public void resetAfterInvocation() {
    // engine.reset() only clears the log/exporter, not RocksDB state - cancel this invocation's
    // instance first so state doesn't accumulate across the whole trial
    processInstanceClient.withInstanceKey(rootInstanceKey).onPartition(1).cancel();
    engine.reset();
  }

  @Benchmark
  public Record<ProcessInstanceRecordValue> measureProcessCreationThroughput() {
    rootInstanceKey =
        switch (path) {
          case BY_KEY ->
              processInstanceClient
                  .ofBpmnProcessId("")
                  .withProcessDefinitionKey(activeVersionKey)
                  .create();
          case LATEST -> processInstanceClient.ofBpmnProcessId(TARGET).create();
          case CALL_ACTIVITY -> processInstanceClient.ofBpmnProcessId(PARENT).create();
          case MESSAGE_START -> {
            publishMessageClient.withCorrelationKey("key-" + correlationKeyCounter++).publish();
            yield -1L;
          }
        };

    // for a call activity, the target is the child instance, so its activation is awaited
    final var activated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withBpmnProcessId(TARGET)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    if (path == CreationPath.MESSAGE_START) {
      rootInstanceKey = activated.getValue().getProcessInstanceKey();
    }
    return activated;
  }

  private void suspendOtherDefinitions() {
    LOG.info("Deploying and suspending {} other process definitions...", suspendedDefinitionCount);
    for (int start = 0;
        start < suspendedDefinitionCount;
        start += OTHER_DEFINITIONS_PER_DEPLOYMENT) {
      final int end = Math.min(start + OTHER_DEFINITIONS_PER_DEPLOYMENT, suspendedDefinitionCount);
      final var deployment = engine.createDeploymentClient();
      for (int i = start; i < end; i++) {
        deployment.withXmlResource(
            "other-" + i + ".bpmn",
            Bpmn.createExecutableProcess("other-" + i).startEvent().endEvent().done());
      }
      deployment.deploy();
      for (int i = start; i < end; i++) {
        engine.createProcessDefinitionSuspensionClient().withBpmnProcessId("other-" + i).suspend();
      }
      engine.reset();
    }
  }

  /**
   * The target takes instances from a none start event and a message start event. The process name
   * carries the version, so every deployment creates a new version.
   */
  private static BpmnModelInstance target(final int version) {
    return Bpmn.createExecutableProcess(TARGET)
        .name("v" + version)
        .startEvent("none")
        .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
        .endEvent()
        .moveToProcess(TARGET)
        .startEvent("message")
        .message(START_MESSAGE)
        .connectTo("task")
        .done();
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCreationByKeyWithoutSuspendedDefinitions(final JMHTestCase testCase) {
    run(testCase, CreationPath.BY_KEY, 0, 0);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCreationByKeyWith1000SuspendedDefinitions(final JMHTestCase testCase) {
    run(testCase, CreationPath.BY_KEY, 1000, 0);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCreationByLatestWithoutSuspendedVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.LATEST, 0, 0);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCreationByLatestWith100SuspendedNewerVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.LATEST, 0, 100);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCallActivityWithoutSuspendedVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.CALL_ACTIVITY, 0, 0);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureCallActivityWith100SuspendedNewerVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.CALL_ACTIVITY, 0, 100);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureMessageStartWithoutSuspendedVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.MESSAGE_START, 0, 0);
  }

  @JMHTest("measureProcessCreationThroughput")
  void shouldMeasureMessageStartWith100SuspendedNewerVersions(final JMHTestCase testCase) {
    run(testCase, CreationPath.MESSAGE_START, 0, 100);
  }

  private static void run(
      final JMHTestCase testCase,
      final CreationPath path,
      final int suspendedDefinitionCount,
      final int suspendedNewerVersionCount) {
    testCase
        .withOptions(
            opts ->
                opts.param("path", path.name())
                    .param("suspendedDefinitionCount", String.valueOf(suspendedDefinitionCount))
                    .param(
                        "suspendedNewerVersionCount", String.valueOf(suspendedNewerVersionCount)))
        .run();
  }

  public enum CreationPath {
    BY_KEY,
    LATEST,
    CALL_ACTIVITY,
    MESSAGE_START
  }
}

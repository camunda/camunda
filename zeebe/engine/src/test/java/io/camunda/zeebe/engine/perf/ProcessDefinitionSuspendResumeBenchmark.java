/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.perf;

import io.camunda.zeebe.engine.perf.TestEngine.TestContext;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.test.util.jmh.JMHTestCase;
import io.camunda.zeebe.test.util.junit.JMHTest;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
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
import org.openjdk.jmh.infra.BenchmarkParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Benchmarks the time to suspend and to resume all versions of a process definition by BPMN process
 * ID, on a single partition, so without the distribution to other partitions.
 *
 * <ul>
 *   <li>{@code versionCount}: versions resolved by the command. Each changed version writes one
 *       {@code Process} event and a resolved version on the command's record. 2000 versions do not
 *       fit in the default process cache of 1000 entries, so part of them is read from state.
 *   <li>{@code startEvent}: start event of every version, see {@link StartEventScenario}.
 *       Suspending all versions hands the start events of the latest version over to no version,
 *       resuming hands them back: timers are cancelled and recreated, message start subscriptions
 *       closed and opened.
 * </ul>
 */
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(
    value = 1,
    jvmArgs = {"-Xmx4g", "-Xms4g", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"})
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(org.openjdk.jmh.annotations.Scope.Benchmark)
public class ProcessDefinitionSuspendResumeBenchmark {

  private static final Logger LOG =
      LoggerFactory.getLogger(ProcessDefinitionSuspendResumeBenchmark.class.getName());

  private static final String TARGET = "target";
  private static final String FAR_FUTURE = "2099-01-01T00:00:00Z";
  private static final int OTHER_DEFINITIONS_PER_DEPLOYMENT = 10;
  private static final int OTHER_TIMER_START_EVENT_COUNT = 1000;

  @Param({"1", "100", "1000", "2000"})
  private int versionCount;

  @Param({"NONE", "MESSAGE", "TIMER", "TIMER_AMONG_OTHER_TIMERS"})
  private StartEventScenario startEvent;

  private TestContext testContext;
  private TestEngine engine;
  private boolean suspended;

  @Setup
  public void setup() throws Throwable {
    testContext = TestEngine.createTestContext();
    engine = TestEngine.createSinglePartitionEngine(testContext);

    if (startEvent == StartEventScenario.TIMER_AMONG_OTHER_TIMERS) {
      deployOtherTimerStartEvents();
    }

    LOG.info(
        "Deploying {} versions of '{}' with start event {}...", versionCount, TARGET, startEvent);
    engine.deployVersions(versionCount, version -> target(version, startEvent));

    LOG.info("Setup complete.");
    engine.reset();
  }

  @TearDown
  public void tearDown() {
    testContext.close();
  }

  /**
   * Each benchmark starts from the state it changes: suspend from active, resume from suspended.
   * The log and the exporter are reset afterwards, so the measured command does not scan the
   * records of the preparation.
   */
  @Setup(Level.Invocation)
  public void prepareInvocation(final BenchmarkParams params) {
    RecordingExporter.setMaximumWaitTime(Duration.ofSeconds(30).toMillis());
    final boolean measuresResume = params.getBenchmark().endsWith("measureResumeTime");
    if (measuresResume && !suspended) {
      suspendAllVersions();
    } else if (!measuresResume && suspended) {
      resumeAllVersions();
    }
    engine.reset();
    RecordingExporter.setMaximumWaitTime(Duration.ofSeconds(30).toMillis());
  }

  @TearDown(Level.Invocation)
  public void resetAfterInvocation() {
    engine.reset();
  }

  @Benchmark
  public Record<ProcessDefinitionSuspensionRecordValue> measureSuspendTime() {
    return suspendAllVersions();
  }

  @Benchmark
  public Record<ProcessDefinitionSuspensionRecordValue> measureResumeTime() {
    return resumeAllVersions();
  }

  private Record<ProcessDefinitionSuspensionRecordValue> suspendAllVersions() {
    final var suspension =
        engine.createProcessDefinitionSuspensionClient().withBpmnProcessId(TARGET).suspend();
    suspended = true;
    return suspension;
  }

  private Record<ProcessDefinitionSuspensionRecordValue> resumeAllVersions() {
    final var resumption =
        engine.createProcessDefinitionSuspensionClient().withBpmnProcessId(TARGET).resume();
    suspended = false;
    return resumption;
  }

  private void deployOtherTimerStartEvents() {
    LOG.info(
        "Deploying {} other process definitions with a timer start event...",
        OTHER_TIMER_START_EVENT_COUNT);
    for (int start = 0;
        start < OTHER_TIMER_START_EVENT_COUNT;
        start += OTHER_DEFINITIONS_PER_DEPLOYMENT) {
      final int end =
          Math.min(start + OTHER_DEFINITIONS_PER_DEPLOYMENT, OTHER_TIMER_START_EVENT_COUNT);
      final var deployment = engine.createDeploymentClient();
      for (int i = start; i < end; i++) {
        deployment.withXmlResource(
            "other-" + i + ".bpmn",
            Bpmn.createExecutableProcess("other-" + i)
                .startEvent()
                .timerWithDate(FAR_FUTURE)
                .endEvent()
                .done());
      }
      deployment.deploy();
      engine.reset();
    }
  }

  /** The process name carries the version, so every deployment creates a new version. */
  private static BpmnModelInstance target(final int version, final StartEventScenario startEvent) {
    final StartEventBuilder start =
        Bpmn.createExecutableProcess(TARGET).name("v" + version).startEvent();
    final StartEventBuilder withTrigger =
        switch (startEvent) {
          case TIMER, TIMER_AMONG_OTHER_TIMERS -> start.timerWithDate(FAR_FUTURE);
          case MESSAGE -> start.message("start");
          case NONE -> start;
        };
    return withTrigger.serviceTask("task", t -> t.zeebeJobType("task")).endEvent().done();
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWith1Version(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.NONE);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWith1000Versions(final JMHTestCase testCase) {
    run(testCase, 1000, StartEventScenario.NONE);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWithMessageStartEvent(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.MESSAGE);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWithTimerStartEvent(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.TIMER);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWithTimerStartEventAnd1kOtherTimers(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.TIMER_AMONG_OTHER_TIMERS);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWith1Version(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.NONE);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWith1000Versions(final JMHTestCase testCase) {
    run(testCase, 1000, StartEventScenario.NONE);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWithMessageStartEvent(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.MESSAGE);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWithTimerStartEvent(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.TIMER);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWithTimerStartEventAnd1kOtherTimers(final JMHTestCase testCase) {
    run(testCase, 1, StartEventScenario.TIMER_AMONG_OTHER_TIMERS);
  }

  private static void run(
      final JMHTestCase testCase, final int versionCount, final StartEventScenario startEvent) {
    testCase
        .withOptions(
            opts ->
                opts.param("versionCount", String.valueOf(versionCount))
                    .param("startEvent", startEvent.name()))
        .run();
  }

  public enum StartEventScenario {
    NONE,
    MESSAGE,
    TIMER,
    /**
     * A timer start event, with 1000 timer start events of other definitions deployed before. The
     * handover looks for the timers to cancel among all timer start events, so this measures what
     * other definitions add. It stops at 1000: deploying the first 1000 takes about 10 seconds, the
     * next 1000 about 7 minutes. The other start event types don't look at timers, so they run
     * without.
     */
    TIMER_AMONG_OTHER_TIMERS
  }
}

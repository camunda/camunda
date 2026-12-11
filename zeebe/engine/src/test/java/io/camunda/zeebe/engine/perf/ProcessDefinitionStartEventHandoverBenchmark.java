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
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.test.util.jmh.JMHTestCase;
import io.camunda.zeebe.test.util.junit.JMHTest;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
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
import org.openjdk.jmh.infra.BenchmarkParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Benchmarks the time to suspend and to resume the latest version of a process with two versions,
 * on a single partition, so without the distribution to other partitions. Suspending the latest
 * version hands its start events over to the earlier version, resuming hands them back: timers are
 * cancelled and created, message, signal and conditional start subscriptions closed and opened.
 * Compare each row to the row without start events for the share of the handover.
 *
 * <ul>
 *   <li>{@code startEventsPerType}: message, timer cycle, signal and conditional start events of
 *       each version, this many of each type, next to the none start event every version has.
 * </ul>
 */
@Warmup(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 20, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(
    value = 1,
    jvmArgs = {"-Xmx4g", "-Xms4g", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"})
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(org.openjdk.jmh.annotations.Scope.Benchmark)
public class ProcessDefinitionStartEventHandoverBenchmark {

  private static final Logger LOG =
      LoggerFactory.getLogger(ProcessDefinitionStartEventHandoverBenchmark.class.getName());

  private static final String TARGET = "target";
  private static final String END = "end";
  private static final int VERSION_COUNT = 2;

  @Param({"0", "1", "100", "500"})
  private int startEventsPerType;

  private TestContext testContext;
  private TestEngine engine;
  private long latestVersionKey;
  private boolean suspended;

  @Setup
  public void setup() throws Throwable {
    testContext = TestEngine.createTestContext();
    engine = TestEngine.createSinglePartitionEngine(testContext);

    LOG.info(
        "Deploying {} versions of '{}' with {} start events per type...",
        VERSION_COUNT,
        TARGET,
        startEventsPerType);
    // a deployment with 500 start events per type takes about half a minute
    RecordingExporter.setMaximumWaitTime(Duration.ofMinutes(10).toMillis());
    latestVersionKey =
        engine
            .deployVersions(VERSION_COUNT, version -> target(version, startEventsPerType))
            .getLast();

    LOG.info("Setup complete.");
    engine.reset();
  }

  @TearDown
  public void tearDown() {
    testContext.close();
  }

  /**
   * Each benchmark starts from the state it changes: suspend from active, resume from suspended.
   */
  @Setup(Level.Invocation)
  public void prepareInvocation(final BenchmarkParams params) {
    RecordingExporter.setMaximumWaitTime(Duration.ofSeconds(30).toMillis());
    final boolean measuresResume = params.getBenchmark().endsWith("measureResumeTime");
    if (measuresResume && !suspended) {
      suspendLatestVersion();
    } else if (!measuresResume && suspended) {
      resumeLatestVersion();
    }
  }

  @TearDown(Level.Invocation)
  public void resetAfterInvocation() {
    engine.reset();
  }

  @Benchmark
  public Record<ProcessDefinitionSuspensionRecordValue> measureSuspendTime() {
    return suspendLatestVersion();
  }

  @Benchmark
  public Record<ProcessDefinitionSuspensionRecordValue> measureResumeTime() {
    return resumeLatestVersion();
  }

  private Record<ProcessDefinitionSuspensionRecordValue> suspendLatestVersion() {
    final var suspension =
        engine
            .createProcessDefinitionSuspensionClient()
            .withProcessDefinitionKey(latestVersionKey)
            .suspend();
    suspended = true;
    return suspension;
  }

  private Record<ProcessDefinitionSuspensionRecordValue> resumeLatestVersion() {
    final var resumption =
        engine
            .createProcessDefinitionSuspensionClient()
            .withProcessDefinitionKey(latestVersionKey)
            .resume();
    suspended = false;
    return resumption;
  }

  /**
   * The process name carries the version, so every deployment creates a new version. All start
   * events lead to one end event, which keeps the model, and so the deployment, small.
   *
   * <p>Written as XML because the model builder looks for references to every new element in the
   * whole model, and doesn't finish thousands of start events in reasonable time.
   */
  private static BpmnModelInstance target(final int version, final int startEventsPerType) {
    final var definitions = new StringBuilder();
    final var process = new StringBuilder();
    final var flows = new StringBuilder();
    final var endIncoming = new StringBuilder();
    final List<String> startEventIds = new ArrayList<>();
    startEventIds.add("none");
    process.append(startEvent("none", ""));
    for (int i = 0; i < startEventsPerType; i++) {
      definitions
          .append("<bpmn:message id=\"message-def-%d\" name=\"message-%d\"/>".formatted(i, i))
          .append("<bpmn:signal id=\"signal-def-%d\" name=\"signal-%d\"/>".formatted(i, i));
      process
          .append(
              startEvent(
                  "message-" + i,
                  "<bpmn:messageEventDefinition id=\"message-event-%d\" messageRef=\"message-def-%d\"/>"
                      .formatted(i, i)))
          .append(
              startEvent(
                  "timer-" + i,
                  "<bpmn:timerEventDefinition id=\"timer-event-"
                      + i
                      + "\"><bpmn:timeCycle xsi:type=\"bpmn:tFormalExpression\">"
                      + "R/PT1H</bpmn:timeCycle></bpmn:timerEventDefinition>"))
          .append(
              startEvent(
                  "signal-" + i,
                  "<bpmn:signalEventDefinition id=\"signal-event-%d\" signalRef=\"signal-def-%d\"/>"
                      .formatted(i, i)))
          .append(
              startEvent(
                  "conditional-" + i,
                  "<bpmn:conditionalEventDefinition id=\"conditional-event-"
                      + i
                      + "\"><bpmn:condition"
                      + " xsi:type=\"bpmn:tFormalExpression\">=x &gt; %d</bpmn:condition>"
                          .formatted(i)
                      + "</bpmn:conditionalEventDefinition>"));
      startEventIds.addAll(
          List.of("message-" + i, "timer-" + i, "signal-" + i, "conditional-" + i));
    }
    for (final String id : startEventIds) {
      flows.append(
          "<bpmn:sequenceFlow id=\"flow-%s\" sourceRef=\"%s\" targetRef=\"%s\"/>"
              .formatted(id, id, END));
      endIncoming.append("<bpmn:incoming>flow-%s</bpmn:incoming>".formatted(id));
    }
    final String xml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" \
        xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" id="definitions" \
        targetNamespace="http://camunda.org/examples">%s\
        <bpmn:process id="%s" name="v%d" isExecutable="true">%s\
        <bpmn:endEvent id="%s">%s</bpmn:endEvent>%s</bpmn:process></bpmn:definitions>
        """
            .formatted(definitions, TARGET, version, process, END, endIncoming, flows);
    return Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String startEvent(final String id, final String eventDefinition) {
    return "<bpmn:startEvent id=\"%s\"><bpmn:outgoing>flow-%s</bpmn:outgoing>%s</bpmn:startEvent>"
        .formatted(id, id, eventDefinition);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWithoutStartEvents(final JMHTestCase testCase) {
    run(testCase, 0);
  }

  @JMHTest("measureSuspendTime")
  void shouldMeasureSuspendLatencyWith500StartEventsPerType(final JMHTestCase testCase) {
    run(testCase, 500);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWithoutStartEvents(final JMHTestCase testCase) {
    run(testCase, 0);
  }

  @JMHTest("measureResumeTime")
  void shouldMeasureResumeLatencyWith500StartEventsPerType(final JMHTestCase testCase) {
    run(testCase, 500);
  }

  private static void run(final JMHTestCase testCase, final int startEventsPerType) {
    testCase
        .withOptions(opts -> opts.param("startEventsPerType", String.valueOf(startEventsPerType)))
        .run();
  }
}

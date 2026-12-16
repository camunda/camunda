/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

/**
 * Verifies that the start events of a process are held by the latest version that is neither
 * suspended nor draining, and that they follow that version when versions are suspended, resumed,
 * deployed or deleted. Runs for every start event type that is bound to a version.
 *
 * <p>A start event is held by a version when triggering it starts an instance of that version. The
 * trigger is fired again after every change, with {@link RecordingExporter#reset()} in between, so
 * that each check only sees the instances started by its own trigger.
 */
@RunWith(Parameterized.class)
public class SuspendedStartEventOwnershipTest {

  private static final String JOB_TYPE = "task";
  private static final String NONE_START_ID = "none-start";
  private static final String TRIGGERED_START_ID = "triggered-start";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Parameter public StartEventType startEventType;

  @Parameters(name = "{0}")
  public static Object[] startEventTypes() {
    return StartEventType.values();
  }

  @Test
  public void shouldHandOverToPreviousVersionWhenSuspendingOwner() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");

    // when
    suspend(v2Key);
    startEventType.trigger(engine, processId);

    // then
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key));
  }

  @Test
  public void shouldHandOverToNextStartableVersionWhenSuspendingOwnerWithSuspendedVersionBelow() {
    // given - v2 is suspended, so v3 is the owner and v1 is the next startable version
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    final long v3Key = deploy(processId, "task-v3");
    suspend(v2Key);

    // when
    suspend(v3Key);
    startEventType.trigger(engine, processId);

    // then - the suspended v2 is skipped
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key, v3Key));
  }

  @Test
  public void shouldKeepOwnerWhenSuspendingNonOwner() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");

    // when
    suspend(v1Key);
    startEventType.trigger(engine, processId);

    // then
    assertOnlyOwnerIsStartedByTrigger(v2Key, Set.of(v1Key));
  }

  @Test
  public void shouldNotTouchOwnerStartEventsWhenSuspendingAndResumingNonOwner() {
    // given - v2 is the owner
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    deploy(processId, "task-v2");
    RecordingExporter.reset();

    // when / then - the owner keeps its timers and subscriptions: nothing is cancelled, and
    // nothing is created again (which would restart a timer cycle)
    assertStartEventsUntouchedBy(ProcessDefinitionSuspensionIntent.SUSPENDED, () -> suspend(v1Key));
    assertStartEventsUntouchedBy(ProcessDefinitionSuspensionIntent.RESUMED, () -> resume(v1Key));
  }

  @Test
  public void shouldHandOverToResumedVersionNewerThanOwner() {
    // given - v1 owns the start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    suspend(v2Key);
    startEventType.trigger(engine, processId);
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key));
    RecordingExporter.reset();

    // when
    resume(v2Key);
    startEventType.trigger(engine, processId);

    // then
    assertOnlyOwnerIsStartedByTrigger(v2Key, Set.of(v1Key));
  }

  @Test
  public void shouldKeepOwnerWhenResumingVersionBelowOwner() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    suspend(v1Key);

    // when
    resume(v1Key);
    startEventType.trigger(engine, processId);

    // then
    assertOnlyOwnerIsStartedByTrigger(v2Key, Set.of(v1Key));
  }

  @Test
  public void shouldHandOverToNewVersionWhenDeployingWhileLatestIsSuspended() {
    // given - v1 owns the start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    suspend(v2Key);
    startEventType.trigger(engine, processId);
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key));
    RecordingExporter.reset();

    // when
    final long v3Key = deploy(processId, "task-v3");
    startEventType.trigger(engine, processId);

    // then - the previous owner loses the start event to the new version
    assertOnlyOwnerIsStartedByTrigger(v3Key, Set.of(v1Key, v2Key));
  }

  @Test
  public void shouldSkipSuspendedVersionWhenDeletingOwner() {
    // given - v2 is suspended while v3 owns the start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    final long v3Key = deploy(processId, "task-v3");
    suspend(v2Key);

    // when - v3 has no instances, so it is deleted right away
    engine.resourceDeletion().withResourceKey(v3Key).delete();
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DELETED)
        .withProcessDefinitionKey(v3Key)
        .await();
    startEventType.trigger(engine, processId);

    // then - the start event goes to v1, not to the suspended v2
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key, v3Key));
  }

  @Test
  public void shouldHoldNoStartEventWhenEveryVersionIsSuspended() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");

    // when
    engine.processDefinitionSuspension().withBpmnProcessId(processId).suspend();
    startEventType.trigger(engine, processId);

    // then
    assertNotStartedByTrigger(Set.of(v1Key, v2Key));
  }

  @Test
  public void shouldHandOverToNewestVersionWhenResumingEveryVersion() {
    // given - no version holds the start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    engine.processDefinitionSuspension().withBpmnProcessId(processId).suspend();
    startEventType.trigger(engine, processId);
    assertNotStartedByTrigger(Set.of(v1Key, v2Key));
    RecordingExporter.reset();

    // when
    engine.processDefinitionSuspension().withBpmnProcessId(processId).resume();
    startEventType.trigger(engine, processId);

    // then
    assertOnlyOwnerIsStartedByTrigger(v2Key, Set.of(v1Key));
  }

  @Test
  public void shouldKeepOwnerAfterRestart() {
    // given - v1 owns the start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "task-v1");
    final long v2Key = deploy(processId, "task-v2");
    suspend(v2Key);

    // when
    engine.stop();
    engine.start();
    startEventType.trigger(engine, processId);

    // then - the owner is rebuilt from the log
    assertOnlyOwnerIsStartedByTrigger(v1Key, Set.of(v2Key));
  }

  // A none start event is next to the triggered one, so that each version has an element that
  // doesn't depend on the trigger. Each version gets a distinct task id so that every deployment
  // creates a new version.
  private long deploy(final String processId, final String taskId) {
    final var builder =
        Bpmn.createExecutableProcess(processId)
            .startEvent(NONE_START_ID)
            .serviceTask(taskId, t -> t.zeebeJobType(JOB_TYPE))
            .endEvent()
            .moveToProcess(processId)
            .startEvent(TRIGGERED_START_ID);
    startEventType.configure(builder, processId);
    return engine
        .deployment()
        .withXmlResource(
            builder.serviceTask(taskId + "-triggered", t -> t.zeebeJobType(JOB_TYPE)).done())
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private void suspend(final long processDefinitionKey) {
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).suspend();
  }

  private void resume(final long processDefinitionKey) {
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).resume();
  }

  /**
   * The handover is written before the request event of the command, so the records up to it hold
   * every change of timers and subscriptions that the command made.
   */
  private void assertStartEventsUntouchedBy(
      final ProcessDefinitionSuspensionIntent requestEvent, final Runnable command) {
    command.run();

    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getIntent() == requestEvent)
                .filter(
                    r ->
                        Set.of(
                                ValueType.TIMER,
                                ValueType.MESSAGE_START_EVENT_SUBSCRIPTION,
                                ValueType.SIGNAL_SUBSCRIPTION,
                                ValueType.CONDITIONAL_SUBSCRIPTION)
                            .contains(r.getValueType()))
                .toList())
        .isEmpty();
  }

  private boolean startedByTrigger(final long processDefinitionKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementId(TRIGGERED_START_ID)
        .exists();
  }

  private void assertOnlyOwnerIsStartedByTrigger(
      final long ownerKey, final Set<Long> otherProcessDefinitionKeys) {
    assertThat(startedByTrigger(ownerKey))
        .describedAs("the owner is started by the trigger")
        .isTrue();
    assertNotStartedByTrigger(otherProcessDefinitionKeys);
  }

  private void assertNotStartedByTrigger(final Set<Long> processDefinitionKeys) {
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.processInstanceRecords(
                            ProcessInstanceIntent.ELEMENT_ACTIVATED)
                        .withElementId(TRIGGERED_START_ID)
                        .filter(
                            r ->
                                processDefinitionKeys.contains(
                                    r.getValue().getProcessDefinitionKey()))
                        .exists()))
        .describedAs("only the owner holds the start event")
        .isFalse();
  }

  private enum StartEventType {
    TIMER {
      @Override
      void configure(final StartEventBuilder start, final String name) {
        start.timerWithCycle("R/PT1M");
      }

      @Override
      void trigger(final EngineRule engine, final String name) {
        engine.increaseTime(Duration.ofMinutes(2));
      }
    },
    MESSAGE {
      @Override
      void configure(final StartEventBuilder start, final String name) {
        start.message(name + "-message");
      }

      @Override
      void trigger(final EngineRule engine, final String name) {
        // a new correlation key per trigger and no time to live, so that no earlier message is
        // correlated to a subscription that is opened later
        engine
            .message()
            .withName(name + "-message")
            .withCorrelationKey(Strings.newRandomValidBpmnId())
            .withTimeToLive(Duration.ZERO)
            .publish();
      }
    },
    SIGNAL {
      @Override
      void configure(final StartEventBuilder start, final String name) {
        start.signal(name + "-signal");
      }

      @Override
      void trigger(final EngineRule engine, final String name) {
        engine.signal().withSignalName(name + "-signal").broadcast();
      }
    },
    CONDITIONAL {
      @Override
      void configure(final StartEventBuilder start, final String name) {
        start.condition(c -> c.condition("=x > 0"));
      }

      @Override
      void trigger(final EngineRule engine, final String name) {
        engine.conditionalEvaluation().withVariables(Map.of("x", 1)).evaluate();
      }
    };

    abstract void configure(StartEventBuilder start, String name);

    abstract void trigger(EngineRule engine, String name);
  }
}

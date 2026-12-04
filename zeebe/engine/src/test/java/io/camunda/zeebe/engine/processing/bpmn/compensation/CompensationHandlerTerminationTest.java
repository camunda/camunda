/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.compensation;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ServiceTaskBuilder;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Tests that a process instance can be terminated while a compensation handler is active, also if
 * the handler runs in a different flow scope than the one it is modeled in.
 *
 * <p>A compensation handler is activated in the flow scope of the compensation throw event. It can
 * be modeled in another scope, for example inside a subprocess that is already completed.
 *
 * @see <a href="https://github.com/camunda/camunda/issues/23440">Issue 23440</a>
 */
public class CompensationHandlerTerminationTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String PROCESS_ID = "compensation-process";
  private static final String PARENT_PROCESS_ID = "parent-process";

  /** The task "A" with the compensation handler "Undo-A". Both are modeled in the same scope. */
  private static final Consumer<ServiceTaskBuilder> COMPENSABLE_TASK =
      task ->
          task.zeebeJobType("A")
              .boundaryEvent()
              .compensation(handler -> handler.serviceTask("Undo-A").zeebeJobType("Undo-A"));

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  // Case A: the handler is modeled in a completed subprocess, the throw event is at process level

  @Test
  public void shouldTerminateHandlerOfCompletedSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInCompletedSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerOfCompletedSubprocessWhenParentIsCancelled() {
    assertCancelOfParentTerminatesInstance(
        handlerInCompletedSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateMultipleHandlersOfCompletedSubprocessesOnCancel() {
    // this is the model of the reproduction in the issue, each handler is in its own subprocess
    assertCancelTerminatesInstance(
        Bpmn.readModelFromStream(
            getClass().getResourceAsStream("/compensation/compensation-embedded-subprocess.bpmn")),
        processInstanceKey -> {
          completeJob(processInstanceKey, "compensableActivity");
          completeJob(processInstanceKey, "compensableActivity2");
          awaitJobCreated(processInstanceKey, "compensationHandler");
          awaitJobCreated(processInstanceKey, "compensationHandler2");
        },
        "CompensationEndEvent",
        "CompensationHandler",
        "CompensationHandler2",
        PROCESS_ID);
  }

  // Models and preparation steps

  private static BpmnModelInstance handlerInCompletedSubprocess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .subProcess(
            "subprocess",
            subprocess ->
                subprocess
                    .embeddedSubProcess()
                    .startEvent()
                    .serviceTask("A", COMPENSABLE_TASK)
                    .endEvent())
        .endEvent("throw", e -> e.compensateEventDefinition().compensateEventDefinitionDone())
        .done();
  }

  /** Completes the task "A", which activates the compensation handler "Undo-A". */
  private void completeTaskAndAwaitHandler(final long processInstanceKey) {
    completeJob(processInstanceKey, "A");
    awaitJobCreated(processInstanceKey, "Undo-A");
  }

  // Triggers and assertions

  /** Cancels the instance while the handler is active. */
  private void assertCancelTerminatesInstance(
      final BpmnModelInstance model,
      final LongConsumer prepare,
      final String... expectedTerminatedElementIds) {
    // given
    ENGINE.deployment().withXmlResource(model).deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    prepare.accept(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertTerminated(processInstanceKey, expectedTerminatedElementIds);
  }

  /**
   * Cancels the parent instance, which calls the process under test, while the handler is active.
   */
  private void assertCancelOfParentTerminatesInstance(
      final BpmnModelInstance model,
      final LongConsumer prepare,
      final String... expectedTerminatedElementIds) {
    // given
    ENGINE.deployment().withXmlResource(model).deploy();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(PARENT_PROCESS_ID)
                .startEvent()
                .callActivity("call", call -> call.zeebeProcessId(PROCESS_ID))
                .endEvent()
                .done())
        .deploy();
    final long parentKey = ENGINE.processInstance().ofBpmnProcessId(PARENT_PROCESS_ID).create();
    final long processInstanceKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withParentProcessInstanceKey(parentKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst()
            .getKey();
    prepare.accept(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(parentKey).cancel();

    // then
    assertTerminated(processInstanceKey, expectedTerminatedElementIds);
    assertTerminated(parentKey, "call", PARENT_PROCESS_ID);
  }

  private void assertTerminated(
      final long processInstanceKey, final String... expectedTerminatedElementIds) {
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceTerminated())
        .filteredOn(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_TERMINATED)
        .extracting(r -> r.getValue().getElementId())
        .contains(expectedTerminatedElementIds);
  }

  private void completeJob(final long processInstanceKey, final String jobType) {
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();
  }

  private void awaitJobCreated(final long processInstanceKey, final String jobType) {
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withType(jobType)
        .getFirst();
  }
}

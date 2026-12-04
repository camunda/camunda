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
import io.camunda.zeebe.model.bpmn.builder.BoundaryEventBuilder;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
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
  private static final String UNDO_PROCESS_ID = "undo-process";
  private static final String CANCEL_LISTENER_TYPE = "cancel-listener";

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

  // Case B: the throw event is in an event subprocess, the handler is modeled at process level

  @Test
  public void shouldTerminateHandlerTriggeredFromEventSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        compensationFromEventSubprocess(Bpmn.createExecutableProcess(PROCESS_ID)),
        this::triggerCompensationFromEventSubprocess,
        "Undo-A",
        "throw",
        "event-subprocess",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerTriggeredFromEventSubprocessWhenParentIsCancelled() {
    assertCancelOfParentTerminatesInstance(
        compensationFromEventSubprocess(Bpmn.createExecutableProcess(PROCESS_ID)),
        this::triggerCompensationFromEventSubprocess,
        "Undo-A",
        "throw",
        "event-subprocess",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerTriggeredFromEventSubprocessWithCancelListener() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            compensationFromEventSubprocess(
                Bpmn.createExecutableProcess(PROCESS_ID)
                    .zeebeCancelExecutionListener(CANCEL_LISTENER_TYPE)))
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    triggerCompensationFromEventSubprocess(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).expectTerminating().cancel();
    completeJob(processInstanceKey, CANCEL_LISTENER_TYPE);

    // then
    assertTerminated(processInstanceKey, "Undo-A", "throw", "event-subprocess", PROCESS_ID);
  }

  // Case C: the handler is modeled one level deeper than the subprocess of the throw event

  @Test
  public void shouldTerminateHandlerOfNestedSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInNestedSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        "outer",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerOfNestedSubprocessWhenParentIsCancelled() {
    assertCancelOfParentTerminatesInstance(
        handlerInNestedSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        "outer",
        PROCESS_ID);
  }

  // Case D: the handler is modeled in a completed ad-hoc subprocess

  @Test
  public void shouldTerminateHandlerOfCompletedAdHocSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInCompletedAdHocSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerOfCompletedAdHocSubprocessWhenParentIsCancelled() {
    assertCancelOfParentTerminatesInstance(
        handlerInCompletedAdHocSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        PROCESS_ID);
  }

  // Case E: the throw event is in a multi-instance subprocess, the handler is one level deeper

  @Test
  public void shouldTerminateHandlerOfNestedSubprocessInMultiInstanceSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInNestedSubprocessOfMultiInstanceSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        "mi",
        PROCESS_ID);
  }

  // Case F: the throw event is in an ad-hoc subprocess, the handler is one level deeper

  @Test
  public void shouldTerminateHandlerOfNestedSubprocessInAdHocSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInNestedSubprocessOfAdHocSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        "ad-hoc",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateHandlerOfNestedSubprocessInAdHocSubprocessWhenParentIsCancelled() {
    assertCancelOfParentTerminatesInstance(
        handlerInNestedSubprocessOfAdHocSubprocess(),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        "ad-hoc",
        PROCESS_ID);
  }

  // Case G: the handler is another kind of activity, modeled in a completed subprocess

  @Test
  public void shouldTerminateMultiInstanceHandlerOfCompletedSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInCompletedSubprocess(CompensationHandlerTerminationTest::multiInstanceTaskHandler),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateSubprocessHandlerOfCompletedSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInCompletedSubprocess(CompensationHandlerTerminationTest::subprocessHandler),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "Undo-A-subprocess",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateMultiInstanceSubprocessHandlerOfCompletedSubprocessOnCancel() {
    assertCancelTerminatesInstance(
        handlerInCompletedSubprocess(
            CompensationHandlerTerminationTest::multiInstanceSubprocessHandler),
        this::completeTaskAndAwaitHandler,
        "Undo-A",
        "Undo-A-subprocess",
        "throw",
        PROCESS_ID);
  }

  @Test
  public void shouldTerminateCallActivityHandlerOfCompletedSubprocessOnCancel() {
    // the handler calls this process
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(UNDO_PROCESS_ID)
                .startEvent()
                .serviceTask("Undo-A", task -> task.zeebeJobType("Undo-A"))
                .endEvent()
                .done())
        .deploy();

    assertCancelTerminatesInstance(
        handlerInCompletedSubprocess(CompensationHandlerTerminationTest::callActivityHandler),
        processInstanceKey -> {
          completeJob(processInstanceKey, "A");
          RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
              .withProcessInstanceKey(processInstanceKey)
              .withElementId("Undo-A-call")
              .getFirst();
        },
        "Undo-A-call",
        "throw",
        PROCESS_ID);
  }

  // Models and preparation steps

  /**
   * The task "A" is modeled with the given handler in a subprocess that completes before "throw".
   */
  private static BpmnModelInstance handlerInCompletedSubprocess(
      final Consumer<BoundaryEventBuilder> handler) {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .subProcess(
            "subprocess",
            subprocess ->
                subprocess
                    .embeddedSubProcess()
                    .startEvent()
                    .serviceTask(
                        "A", task -> task.zeebeJobType("A").boundaryEvent().compensation(handler))
                    .endEvent())
        .endEvent("throw", e -> e.compensateEventDefinition().compensateEventDefinitionDone())
        .done();
  }

  private static void multiInstanceTaskHandler(final BoundaryEventBuilder handler) {
    handler
        .serviceTask("Undo-A")
        .zeebeJobType("Undo-A")
        .multiInstance()
        .zeebeInputCollectionExpression("[1]");
  }

  private static void subprocessHandler(final BoundaryEventBuilder handler) {
    handler
        .subProcess("Undo-A-subprocess")
        .embeddedSubProcess()
        .startEvent()
        .serviceTask("Undo-A")
        .zeebeJobType("Undo-A")
        .endEvent();
  }

  private static void multiInstanceSubprocessHandler(final BoundaryEventBuilder handler) {
    handler
        .subProcess("Undo-A-subprocess")
        .multiInstance(m -> m.zeebeInputCollectionExpression("[1]"))
        .embeddedSubProcess()
        .startEvent()
        .serviceTask("Undo-A")
        .zeebeJobType("Undo-A")
        .endEvent();
  }

  private static void callActivityHandler(final BoundaryEventBuilder handler) {
    handler.callActivity("Undo-A-call").zeebeProcessId(UNDO_PROCESS_ID);
  }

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

  private static BpmnModelInstance compensationFromEventSubprocess(
      final ProcessBuilder processBuilder) {
    return processBuilder
        .eventSubProcess(
            "event-subprocess",
            eventSubprocess ->
                eventSubprocess.startEvent().error().endEvent("throw").compensateEventDefinition())
        .startEvent()
        .serviceTask("A", COMPENSABLE_TASK)
        .serviceTask("B", task -> task.zeebeJobType("B"))
        .done();
  }

  private static BpmnModelInstance handlerInNestedSubprocess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .subProcess(
            "outer",
            outer ->
                outer
                    .embeddedSubProcess()
                    .startEvent()
                    .subProcess(
                        "inner",
                        inner ->
                            inner
                                .embeddedSubProcess()
                                .startEvent()
                                .serviceTask("A", COMPENSABLE_TASK)
                                .endEvent())
                    .endEvent(
                        "throw",
                        e -> e.compensateEventDefinition().compensateEventDefinitionDone()))
        .endEvent()
        .done();
  }

  private static BpmnModelInstance handlerInCompletedAdHocSubprocess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .adHocSubProcess(
            "ad-hoc",
            adHoc -> {
              adHoc.zeebeActiveElementsCollectionExpression("[\"A\"]");
              adHoc.serviceTask("A", COMPENSABLE_TASK);
            })
        .endEvent("throw", e -> e.compensateEventDefinition().compensateEventDefinitionDone())
        .done();
  }

  private static BpmnModelInstance handlerInNestedSubprocessOfMultiInstanceSubprocess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .subProcess(
            "mi",
            mi ->
                mi.multiInstance(m -> m.zeebeInputCollectionExpression("[1]"))
                    .embeddedSubProcess()
                    .startEvent()
                    .subProcess(
                        "inner",
                        inner ->
                            inner
                                .embeddedSubProcess()
                                .startEvent()
                                .serviceTask("A", COMPENSABLE_TASK)
                                .endEvent())
                    .endEvent(
                        "throw",
                        e -> e.compensateEventDefinition().compensateEventDefinitionDone()))
        .endEvent()
        .done();
  }

  private static BpmnModelInstance handlerInNestedSubprocessOfAdHocSubprocess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .adHocSubProcess(
            "ad-hoc",
            adHoc -> {
              adHoc.zeebeActiveElementsCollectionExpression("[\"inner\"]");
              adHoc
                  .subProcess(
                      "inner",
                      inner ->
                          inner
                              .embeddedSubProcess()
                              .startEvent()
                              .serviceTask("A", COMPENSABLE_TASK)
                              .endEvent())
                  .intermediateThrowEvent(
                      "throw", e -> e.compensateEventDefinition().compensateEventDefinitionDone());
            })
        .endEvent()
        .done();
  }

  /** Completes the task "A", which activates the compensation handler "Undo-A". */
  private void completeTaskAndAwaitHandler(final long processInstanceKey) {
    completeJob(processInstanceKey, "A");
    awaitJobCreated(processInstanceKey, "Undo-A");
  }

  /** Completes the task "A" and throws an error at "B", which compensates "A" in the handler. */
  private void triggerCompensationFromEventSubprocess(final long processInstanceKey) {
    completeJob(processInstanceKey, "A");
    ENGINE.job().ofInstance(processInstanceKey).withType("B").withErrorCode("error").throwError();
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

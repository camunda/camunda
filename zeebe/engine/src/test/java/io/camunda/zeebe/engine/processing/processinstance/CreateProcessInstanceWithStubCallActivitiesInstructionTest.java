/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.db.impl.ZeebeDbConstants;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.RuntimeInstructionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class CreateProcessInstanceWithStubCallActivitiesInstructionTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @ClassRule
  public static final EngineRule ENGINE = EngineRule.singlePartition().maxCommandsInBatch(1);

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Test
  public void shouldCreateProcessInstanceWithStubCallActivitiesInstruction() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withRuntimeStubCallActivitiesInstruction("child-a", "child-b")
            .create();

    // then
    final var created =
        RecordingExporter.processInstanceCreationRecords()
            .withIntent(ProcessInstanceCreationIntent.CREATED)
            .withInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(created.getValue().getRuntimeInstructions())
        .singleElement()
        .satisfies(
            instruction -> {
              assertThat(instruction.getType())
                  .isEqualTo(RuntimeInstructionType.STUB_CALL_ACTIVITIES);
              assertThat(instruction.getAfterElementId()).isEmpty();
              assertThat(instruction.getProcessIds()).containsExactly("child-a", "child-b");
            });
  }

  @Test
  public void shouldStoreStubCallActivitiesInstructionUnderRootInstanceKey() throws Exception {
    // given
    final var processId = helper.getBpmnProcessId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(processId))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withRuntimeStubCallActivitiesInstruction("child-a", "child-b")
            .create();

    // then
    final var expectedKey =
        Arrays.toString(
            ByteBuffer.allocate(Long.BYTES)
                .order(ZeebeDbConstants.ZB_DB_BYTE_ORDER)
                .putLong(processInstanceKey)
                .array());

    Awaitility.await()
        .untilAsserted(
            () ->
                assertThat(ENGINE.collectState().get(ZbColumnFamilies.RUNTIME_INSTRUCTIONS))
                    .containsKey(expectedKey));

    final var stored =
        MAPPER.readTree(
            (String)
                ENGINE.collectState().get(ZbColumnFamilies.RUNTIME_INSTRUCTIONS).get(expectedKey));
    assertThat(stored.get("instructions"))
        .singleElement()
        .satisfies(
            instruction -> {
              assertThat(instruction.get("type").asText())
                  .isEqualTo(RuntimeInstructionType.STUB_CALL_ACTIVITIES.name());
              assertThat(instruction.get("processIds"))
                  .extracting(JsonNode::asText)
                  .containsExactly("child-a", "child-b");
            });
  }

  @Test
  public void shouldTerminateAfterElementWithStubCallActivitiesInstructionAlsoPresent() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withRuntimeStubCallActivitiesInstruction("child-a")
            .withRuntimeTerminateInstruction("task")
            .create();

    // then
    assertThat(
            RecordingExporter.records()
                .withValueType(ValueType.RUNTIME_INSTRUCTION)
                .withIntent(RuntimeInstructionIntent.INTERRUPTED)
                .exists())
        .isTrue();

    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldRejectStubInstructionWithoutProcessIds() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeStubCallActivitiesInstruction()
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but no process ids were given.");
  }

  @Test
  public void shouldRejectStubInstructionWithBlankProcessId() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeStubCallActivitiesInstruction("child-a", " ")
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but a process id is blank.");
  }

  @Test
  public void shouldRejectStubInstructionWithEmptyProcessId() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeStubCallActivitiesInstruction("child-a", "")
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but a process id is blank.");
  }

  @Test
  public void shouldRejectStubInstructionWithAfterElementId() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeInstruction(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                .setAfterElementId("task")
                .setProcessIds(List.of("child-a")))
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but it must not have an after element id, got 'task'.");
  }

  @Test
  public void shouldRejectMoreThanOneStubInstruction() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeStubCallActivitiesInstruction("child-a")
        .withRuntimeStubCallActivitiesInstruction("child-b")
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with at most one runtime instruction 'STUB_CALL_ACTIVITIES' but got 2.");
  }

  @Test
  public void shouldRejectTerminateInstructionWithProcessIds() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeInstruction(
            new ProcessInstanceCreationRuntimeInstruction()
                .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
                .setAfterElementId("task")
                .setProcessIds(List.of("child-a")))
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instruction 'TERMINATE_PROCESS_INSTANCE' but it must not have process ids.");
  }

  @Test
  public void shouldStillRejectTerminateInstructionWithEmptyAfterElementId() {
    // given
    final var processId = helper.getBpmnProcessId();
    deployProcessWithTask(processId);

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withRuntimeTerminateInstruction("")
        .expectRejection()
        .create();

    // then
    assertRejected(
        "Expected to create instance of process with runtime instructions but no element found with id '' in process definition '"
            + processId
            + "'.");
  }

  private static void deployProcessWithTask(final String processId) {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .manualTask("task")
                .endEvent()
                .done())
        .deploy();
  }

  private static void assertRejected(final String expectedReason) {
    final var rejection =
        RecordingExporter.processInstanceCreationRecords().onlyCommandRejections().getFirst();

    assertThat(rejection.getIntent()).isEqualTo(ProcessInstanceCreationIntent.CREATE);
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_ARGUMENT);
    assertThat(rejection.getRejectionReason()).isEqualTo(expectedReason);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Before BPMN models were validated only against the bundled schemas, a model could parse thanks to
 * a default attribute value from the schema its xsi:schemaLocation pointed at. The stored XML lacks
 * that attribute, so replaying it only works while the parser still follows the hint.
 */
public final class StoredProcessFollowHintsReplayTest {

  private static final long PROCESS_DEFINITION_KEY = Protocol.encodePartitionId(1, 100);
  private static final long PROCESS_INSTANCE_KEY = Protocol.encodePartitionId(1, 101);

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();
  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @After
  public void resetSwitch() {
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  public void shouldReplayStoredProcessWhoseHintedSchemaDefaultsJobTypeWhenFollowingHints()
      throws IOException {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final var processId = "process-follow-hints";
    writeProcessCreated(processId, taskDefinitionWithoutType(processId));
    writeProcessInstanceActivating(processId);

    // when
    restart();

    // then
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the partition should replay the stored process instance")
        .isFalse();
  }

  @Test
  public void shouldFailReplayOfStoredProcessWhoseHintedSchemaDefaultsJobTypeByDefault()
      throws IOException {
    // given
    final var processId = "process-ignore-hints";
    writeProcessCreated(processId, taskDefinitionWithoutType(processId));
    writeProcessInstanceActivating(processId);

    // when
    restart();

    // then
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stored process doesn't parse without following the hint")
        .isTrue();
  }

  /** A zeebe:taskDefinition without type; the hinted schema defaults the type. */
  private String taskDefinitionWithoutType(final String processId) throws IOException {
    final File schema = tempFolder.newFile("zeebe.xsd");
    Files.write(
        schema.toPath(),
        ("<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\""
                + "    targetNamespace=\"http://camunda.org/schema/zeebe/1.0\""
                + "    elementFormDefault=\"qualified\">"
                + "  <xs:element name=\"taskDefinition\">"
                + "    <xs:complexType>"
                + "      <xs:attribute name=\"type\" type=\"xs:string\" default=\"defaulted-type\" />"
                + "    </xs:complexType>"
                + "  </xs:element>"
                + "</xs:schema>")
            .getBytes(StandardCharsets.UTF_8));
    return String.format(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
            + "    xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\""
            + "    xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
            + "    xsi:schemaLocation=\"http://camunda.org/schema/zeebe/1.0 %2$s\""
            + "    id=\"definitions\" targetNamespace=\"http://bpmn.io/schema/bpmn\">"
            + "  <bpmn:process id=\"%1$s\" isExecutable=\"true\">"
            + "    <bpmn:startEvent id=\"start\"><bpmn:outgoing>flow1</bpmn:outgoing></bpmn:startEvent>"
            + "    <bpmn:sequenceFlow id=\"flow1\" sourceRef=\"start\" targetRef=\"task\" />"
            + "    <bpmn:serviceTask id=\"task\">"
            + "      <bpmn:extensionElements><zeebe:taskDefinition /></bpmn:extensionElements>"
            + "      <bpmn:incoming>flow1</bpmn:incoming>"
            + "    </bpmn:serviceTask>"
            + "  </bpmn:process>"
            + "</bpmn:definitions>",
        processId, schema.toURI());
  }

  private void writeProcessCreated(final String processId, final String xml) {
    engine.writeRecords(
        RecordToWrite.event()
            .key(PROCESS_DEFINITION_KEY)
            .process(
                ProcessIntent.CREATED,
                new ProcessRecord()
                    .setKey(PROCESS_DEFINITION_KEY)
                    .setBpmnProcessId(processId)
                    .setVersion(1)
                    .setResourceName(processId + ".bpmn")
                    .setResource(BufferUtil.wrapArray(xml.getBytes(StandardCharsets.UTF_8)))
                    .setChecksum(BufferUtil.wrapString("checksum"))
                    .setDeploymentKey(Protocol.encodePartitionId(1, 99))
                    .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)));
  }

  private void writeProcessInstanceActivating(final String processId) {
    engine.writeRecords(
        RecordToWrite.event()
            .key(PROCESS_INSTANCE_KEY)
            .processInstance(
                ProcessInstanceIntent.ELEMENT_ACTIVATING,
                new ProcessInstanceRecord()
                    .setBpmnProcessId(processId)
                    .setVersion(1)
                    .setProcessDefinitionKey(PROCESS_DEFINITION_KEY)
                    .setProcessInstanceKey(PROCESS_INSTANCE_KEY)
                    .setElementId(processId)
                    .setBpmnElementType(BpmnElementType.PROCESS)
                    .setFlowScopeKey(-1)
                    .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)));
  }

  /** Restarts without a snapshot, so the engine replays the whole log on empty state. */
  private void restart() {
    engine.stop();
    // waits up to 15 seconds for the replay to finish, and returns if it fails
    engine.start();
  }
}

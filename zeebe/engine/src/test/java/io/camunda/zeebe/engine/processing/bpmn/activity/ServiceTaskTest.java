/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior.LinkedResourceProps;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.FormIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.Form;
import io.camunda.zeebe.protocol.record.value.deployment.Resource;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.camunda.bpm.model.xml.impl.util.ReflectUtil;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class ServiceTaskTest {
  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String FORGED_LINKED_RESOURCES =
      "[{\"resourceKey\":\"1\",\"resourceType\":\"ManagedScript\",\"linkName\":\"forged\"}]";
  private static final String RPA_RESOURCE_1V =
      """
        {
        "type": "default",
        "id": "Rpa_0w7r08e",
        "executionPlatform": "Camunda Cloud",
        "executionPlatformVersion": "8.7.0",
        "schemaVersion": 7,
        "versionTag": "1v",
        "resource": "Script content"
      }""";
  private static final String RPA_RESOURCE_2V =
      """
        {
        "type": "default",
        "id": "Rpa_0w7r08e",
        "executionPlatform": "Camunda Cloud",
        "executionPlatformVersion": "8.7.0",
        "schemaVersion": 7,
        "versionTag": "2v",
        "resource": "Script content2"
      }""";
  private static final String RPA_RESOURCE_1 =
      """
        {
        "type": "default",
        "id": "Rpa_0w7r08e",
        "executionPlatform": "Camunda Cloud",
        "executionPlatformVersion": "8.7.0",
        "schemaVersion": 7,
        "resource": "Script content"
      }""";
  private static final String RPA_RESOURCE_2 =
      """
        {
        "type": "default",
        "id": "Rpa_0w7r08e",
        "executionPlatform": "Camunda Cloud",
        "executionPlatformVersion": "8.7.0",
        "schemaVersion": 7,
        "resource": "Script content2"
      }""";
  private static final String FORM_1V =
      """
      {
        "type": "default",
        "id": "Form_1",
        "components": [],
        "schemaVersion": 13,
        "versionTag": "1v"
      }""";
  private static final String FORM_2V =
      """
      {
        "type": "default",
        "id": "Form_1",
        "components": [],
        "schemaVersion": 13,
        "versionTag": "2v"
      }""";
  private static final String FORM_1 =
      """
      {
        "type": "default",
        "id": "Form_1",
        "components": [],
        "schemaVersion": 13
      }""";
  private static final String FORM_2 =
      """
      {
        "type": "default",
        "id": "Form_1",
        "components": [{"type": "textfield"}],
        "schemaVersion": 13
      }""";
  private static final String PROCESS_ID = "process";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldCreateJobWithLinkedResourcesVersionTagBinding() throws JsonProcessingException {

    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Rpa_0w7r08e")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.versionTag)
                                    .versionTag("1v")
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_1V.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();

    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_2V.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    assertThat(jobCreated.getValue().getRootProcessInstanceKey()).isEqualTo(processInstanceKey);
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "RPA")
        .hasFieldOrPropertyWithValue("linkName", "my_link");

    final List<Record<Resource>> resourceRecords =
        RecordingExporter.resourceRecords()
            .withResourceId("Rpa_0w7r08e")
            .withIntent(ResourceIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(resourceRecords).hasSize(2);
    assertThat(resourceRecords.getFirst().getValue().getVersionTag()).isEqualTo("1v");
    // Binded to the first record that has a correct tag
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(resourceRecords.getFirst().getKey()));
  }

  @Test
  public void shouldCreateJobWithLinkedResourcesLatestBinding() throws JsonProcessingException {

    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Rpa_0w7r08e")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.latest)
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_1.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .withXmlResource(modelInstance)
        .deploy();

    // Latest deployment
    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_2.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();
    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "RPA")
        .hasFieldOrPropertyWithValue("linkName", "my_link");
    final List<Record<Resource>> resourceRecords =
        RecordingExporter.resourceRecords()
            .withResourceId("Rpa_0w7r08e")
            .withIntent(ResourceIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(resourceRecords).hasSize(2);
    // The key is taken from the last record
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(resourceRecords.getLast().getKey()));
  }

  @Test
  public void shouldCreateJobWithLinkedResourcesDeploymentBinding() throws JsonProcessingException {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Rpa_0w7r08e")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.deployment)
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_1.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .withXmlResource(modelInstance)
        .deploy();

    // Second resource with the same id
    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_2.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "RPA")
        .hasFieldOrPropertyWithValue("linkName", "my_link");
    final List<Record<Resource>> resourceRecords =
        RecordingExporter.resourceRecords()
            .withResourceId("Rpa_0w7r08e")
            .withIntent(ResourceIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(resourceRecords).hasSize(2);
    // But the key is taken from the first one
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(resourceRecords.getFirst().getKey()));
  }

  @Test
  public void shouldCreateJobWithLinkedGenericResourceDeploymentBinding()
      throws JsonProcessingException {
    // Generic resources use the filename as their resource ID.
    // A job worker can link a generic resource by using the filename as resourceId in BPMN.
    // After the job is created, the worker reads the resolved resource key from the
    // "linkedResources" custom header and fetches the content via GET /v2/resources/{key}/content.
    final var genericResourceContent = "My script content".getBytes(StandardCharsets.UTF_8);
    final var genericResourceName = "my-generic-script.txt";

    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("genericResourceProcess")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId(genericResourceName)
                                    .resourceType("GenericScript")
                                    .bindingType(ZeebeBindingType.deployment)
                                    .linkName("my_generic_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    final var deployment =
        ENGINE
            .deployment()
            .withJsonResource(genericResourceContent, genericResourceName)
            .withXmlResource(modelInstance)
            .deploy();

    // Deploy a second version of the generic resource (should not be used — deployment binding
    // pins to the version deployed alongside the process definition)
    ENGINE
        .deployment()
        .withJsonResource("Updated content".getBytes(StandardCharsets.UTF_8), genericResourceName)
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId("genericResourceProcess").create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "GenericScript")
        .hasFieldOrPropertyWithValue("linkName", "my_generic_link");

    // The resource key should refer to the version deployed WITH the process (deployment binding),
    // not the later version
    final var expectedResourceKey =
        deployment.getValue().getResourceMetadata().stream()
            .filter(metadata -> genericResourceName.equals(metadata.getResourceName()))
            .findFirst()
            .orElseThrow()
            .getResourceKey();
    assertThat(resourceProps.getResourceKey()).isEqualTo(String.valueOf(expectedResourceKey));
  }

  @Test
  public void shouldHandleNotFoundVersionTagBinding() {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("2")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.versionTag)
                                    .versionTag("1v")
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .getFirst()
                .getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getErrorMessage)
        .describedAs("Expect that incident is raised when linked resource is not found")
        .containsExactly(
            ErrorType.RESOURCE_NOT_FOUND,
            String.format(
                BpmnJobBehavior.FIND_RESOURCE_BY_ID_AND_VERSION_TAG_FAILED_MESSAGE, "2", "1v"));
  }

  @Test
  public void shouldHandleNotFoundLatestBinding() {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("2")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.latest)
                                    .versionTag("1v")
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .getFirst()
                .getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getErrorMessage)
        .describedAs("Expect that incident is raised when linked resource is not found")
        .containsExactly(
            ErrorType.RESOURCE_NOT_FOUND,
            String.format(BpmnJobBehavior.FIND_LATEST_RESOURCE_BY_ID_FAILED_MESSAGE, "2"));
  }

  @Test
  public void shouldResolveIncidentAfterNotFoundResource() {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_resource",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Rpa_0w7r08e")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.latest)
                                    .versionTag("1v")
                                    .linkName("my_link"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // assume
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident).isNotNull();
    // when
    // deploy missing rpa
    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_1.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();
    // resolve incident
    ENGINE.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    // then
    assertThat(RecordingExporter.incidentRecords().onlyEvents().limit(2))
        .extracting(io.camunda.zeebe.protocol.record.Record::getKey, Record::getIntent)
        .describedAs("resource not found incident is resolved and no new incident is created")
        .containsExactly(
            tuple(incident.getKey(), IncidentIntent.CREATED),
            tuple(incident.getKey(), IncidentIntent.RESOLVED));

    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords().withProcessInstanceKey(processInstanceKey).getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
  }

  @Test
  public void shouldNotPassALinkedResourcesTaskHeaderToTheJob() {
    // given
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent()
            .serviceTask(
                "task",
                t ->
                    t.zeebeJobType("type")
                        .zeebeTaskHeader("linkedResources", FORGED_LINKED_RESOURCES)
                        .zeebeTaskHeader("other", "value"))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(jobCreated.getValue().getCustomHeaders())
        .doesNotContainKey("linkedResources")
        .containsEntry("other", "value");
  }

  @Test
  public void shouldReplaceALinkedResourcesTaskHeaderWithTheLinkedResources()
      throws JsonProcessingException {
    // given
    ENGINE
        .deployment()
        .withJsonResource(RPA_RESOURCE_1.getBytes(StandardCharsets.UTF_8), "my_resource.rpa")
        .deploy();
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent()
            .serviceTask(
                "task",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Rpa_0w7r08e")
                                    .resourceType("RPA")
                                    .bindingType(ZeebeBindingType.latest)
                                    .linkName("my_link"))
                        .zeebeTaskHeader("linkedResources", FORGED_LINKED_RESOURCES)
                        .zeebeJobType("type"))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});
    assertThat(resourcePropsList)
        .singleElement()
        .hasFieldOrPropertyWithValue("resourceType", "RPA")
        .hasFieldOrPropertyWithValue("linkName", "my_link");
  }

  @Test
  public void shouldNotIncludeLinkedResourcesWhenTheyAreNotInServiceTask() {
    final BpmnModelInstance modelInstance =
        Bpmn.readModelFromStream(
            ReflectUtil.getResourceAsStream("resource/test-send-task-with-linked-resources.bpmn"));

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).doesNotContainKey("linkedResources");
  }

  @Test
  public void shouldCreateJobWithLinkedFormVersionTagBinding() throws JsonProcessingException {

    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Form_1")
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.versionTag)
                                    .versionTag("1v")
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(FORM_1V.getBytes(StandardCharsets.UTF_8), "form1.form")
        .deploy();

    ENGINE
        .deployment()
        .withJsonResource(FORM_2V.getBytes(StandardCharsets.UTF_8), "form2.form")
        .deploy();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    assertThat(jobCreated.getValue().getRootProcessInstanceKey()).isEqualTo(processInstanceKey);
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "form")
        .hasFieldOrPropertyWithValue("linkName", "my_form");

    final List<Record<Form>> formRecords =
        RecordingExporter.formRecords()
            .withFormId("Form_1")
            .withIntent(FormIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(formRecords).hasSize(2);
    assertThat(formRecords.getFirst().getValue().getVersionTag()).isEqualTo("1v");
    // Bound to the first record that has the correct tag
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(formRecords.getFirst().getKey()));
  }

  @Test
  public void shouldCreateJobWithLinkedFormLatestBinding() throws JsonProcessingException {

    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Form_1")
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.latest)
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(FORM_1.getBytes(StandardCharsets.UTF_8), "form1.form")
        .withXmlResource(modelInstance)
        .deploy();

    // Latest deployment
    ENGINE
        .deployment()
        .withJsonResource(FORM_2.getBytes(StandardCharsets.UTF_8), "form2.form")
        .deploy();
    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "form")
        .hasFieldOrPropertyWithValue("linkName", "my_form");
    final List<Record<Form>> formRecords =
        RecordingExporter.formRecords()
            .withFormId("Form_1")
            .withIntent(FormIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(formRecords).hasSize(2);
    // The key is taken from the last record
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(formRecords.getLast().getKey()));
  }

  @Test
  public void shouldCreateJobWithLinkedFormDeploymentBinding() throws JsonProcessingException {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Form_1")
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.deployment)
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE
        .deployment()
        .withJsonResource(FORM_1.getBytes(StandardCharsets.UTF_8), "form1.form")
        .withXmlResource(modelInstance)
        .deploy();

    // Second form with the same id
    ENGINE
        .deployment()
        .withJsonResource(FORM_2.getBytes(StandardCharsets.UTF_8), "form2.form")
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    final Record<JobRecordValue> jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(jobCreated.getValue().getCustomHeaders()).containsKey("linkedResources");
    final List<LinkedResourceProps> resourcePropsList =
        MAPPER.readValue(
            jobCreated.getValue().getCustomHeaders().get("linkedResources"),
            new TypeReference<>() {});

    assertThat(resourcePropsList).hasSize(1);
    final LinkedResourceProps resourceProps = resourcePropsList.get(0);
    assertThat(resourceProps)
        .hasFieldOrPropertyWithValue("resourceType", "form")
        .hasFieldOrPropertyWithValue("linkName", "my_form");
    final List<Record<Form>> formRecords =
        RecordingExporter.formRecords()
            .withFormId("Form_1")
            .withIntent(FormIntent.CREATED)
            .limit(2)
            .toList();
    // The second record is present
    assertThat(formRecords).hasSize(2);
    // But the key is taken from the first one (same deployment)
    assertThat(resourceProps.getResourceKey())
        .isEqualTo(String.valueOf(formRecords.getFirst().getKey()));
  }

  @Test
  public void shouldHandleNotFoundLinkedFormVersionTagBinding() {
    // given
    final var formId = "Missing_Form_With_Version_Tag";
    final var versionTag = "1v";
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId(formId)
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.versionTag)
                                    .versionTag(versionTag)
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .getFirst()
                .getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getErrorMessage)
        .describedAs("Expect that incident is raised when linked form is not found")
        .containsExactly(
            ErrorType.FORM_NOT_FOUND,
            String.format(
                BpmnJobBehavior.FIND_FORM_BY_ID_AND_VERSION_TAG_FAILED_MESSAGE,
                formId,
                versionTag));
  }

  @Test
  public void shouldHandleNotFoundLinkedFormLatestBinding() {
    // given
    final var formId = "Missing_Form_Latest";
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId(formId)
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.latest)
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    ENGINE.deployment().withXmlResource(modelInstance).deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .getFirst()
                .getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getErrorMessage)
        .describedAs("Expect that incident is raised when linked form is not found")
        .containsExactly(
            ErrorType.FORM_NOT_FOUND,
            String.format(BpmnJobBehavior.FIND_LATEST_FORM_BY_ID_FAILED_MESSAGE, formId));
  }

  @Test
  public void shouldHandleNotFoundLinkedFormDeploymentBinding() {
    // given
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .serviceTask(
                "my_linked_form",
                t ->
                    t.zeebeLinkedResources(
                            l ->
                                l.resourceId("Form_1")
                                    .resourceType("form")
                                    .bindingType(ZeebeBindingType.deployment)
                                    .linkName("my_form"))
                        .zeebeJobType("type"))
            .endEvent()
            .done();

    final var deployment =
        ENGINE
            .deployment()
            .withJsonResource(FORM_1.getBytes(StandardCharsets.UTF_8), "form1.form")
            .withXmlResource(modelInstance)
            .deploy();
    final var formKey = deployment.getValue().getFormMetadata().getFirst().getFormKey();
    ENGINE.resourceDeletion().withResourceKey(formKey).delete();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .getFirst()
                .getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getErrorMessage)
        .describedAs(
            "Expect that incident is raised when deployment-bound linked form is not found")
        .containsExactly(
            ErrorType.FORM_NOT_FOUND,
            String.format(
                BpmnJobBehavior.FIND_FORM_BY_ID_IN_SAME_DEPLOYMENT_FAILED_MESSAGE,
                "Form_1",
                deployment.getKey()));
  }
}

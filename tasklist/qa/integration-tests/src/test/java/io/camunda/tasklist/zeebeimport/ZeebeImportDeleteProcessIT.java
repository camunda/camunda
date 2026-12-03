/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport;

import static io.camunda.tasklist.util.TestCheck.PROCESS_IS_DEPLOYED_CHECK;
import static io.camunda.tasklist.util.assertions.CustomAssertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.tasklist.util.MockMvcHelper;
import io.camunda.tasklist.util.TasklistZeebeIntegrationTest;
import io.camunda.tasklist.util.TestCheck;
import io.camunda.tasklist.util.ZeebeTestUtil;
import io.camunda.tasklist.webapp.api.rest.v1.entities.ProcessResponse;
import io.camunda.tasklist.webapp.security.TasklistURIs;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.Protocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

public class ZeebeImportDeleteProcessIT extends TasklistZeebeIntegrationTest {

  private static final int MAX_ATTEMPTS_TO_HIT_PARTITION = 10;

  @Autowired private WebApplicationContext context;

  @Autowired private ObjectMapper objectMapper;

  @Autowired
  @Qualifier(PROCESS_IS_DEPLOYED_CHECK)
  private TestCheck processIsDeployedCheck;

  private MockMvcHelper mockMvcHelper;

  @BeforeEach
  public void setUp() {
    mockMvcHelper =
        new MockMvcHelper(MockMvcBuilders.webAppContextSetup(context).build(), objectMapper);
  }

  @Test
  public void shouldDeleteProcessDefinition() {
    final String bpmnProcessId = "userTaskFormProcess";
    final String flowNodeBpmnId = "taskA";
    final String formId = "userTask:Form_1";
    tester
        .deployProcess("userTaskForm.bpmn")
        .waitUntil()
        .processIsDeployed()
        .startProcessInstance(bpmnProcessId)
        .waitUntil()
        .taskIsCreated(flowNodeBpmnId)
        .claimAndCompleteHumanTask(flowNodeBpmnId, "creditor", "\"someone\"")
        .waitUntil()
        .processInstanceIsCompleted();
    final String processDefinitionId = tester.getProcessDefinitionKey();
    final String taskId = tester.getTaskId();
    final String strVarVariableId = taskId.concat("-creditor");
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.PROCESSES_URL_V1).param("query", processDefinitionId)))
        .hasOkHttpStatus()
        .extractingListContent(objectMapper, ProcessResponse.class)
        .isNotEmpty();
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.FORMS_URL_V1.concat("/{formId}"), formId)
                    .param("processDefinitionKey", tester.getProcessDefinitionKey())))
        .hasOkHttpStatus();
    assertThat(mockMvcHelper.doRequest(get(TasklistURIs.TASKS_URL_V1.concat("/{taskId}"), taskId)))
        .hasOkHttpStatus();
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.VARIABLES_URL_V1.concat("/{variableId}"), strVarVariableId)))
        .hasOkHttpStatus();

    // when
    tester.deleteResource(tester.getProcessDefinitionKey()).waitUntil().processIsDeleted();

    // then
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.PROCESSES_URL_V1).param("query", processDefinitionId)))
        .hasOkHttpStatus()
        .extractingListContent(objectMapper, ProcessResponse.class)
        .isEmpty();
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.FORMS_URL_V1.concat("/{formId}"), formId)
                    .param("processDefinitionKey", tester.getProcessDefinitionKey())))
        .hasHttpStatus(HttpStatus.NOT_FOUND);
    assertThat(mockMvcHelper.doRequest(get(TasklistURIs.TASKS_URL_V1.concat("/{taskId}"), taskId)))
        .hasHttpStatus(HttpStatus.NOT_FOUND);
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.VARIABLES_URL_V1.concat("/{variableId}"), strVarVariableId)))
        .hasHttpStatus(HttpStatus.NOT_FOUND);
  }

  @Test
  @Disabled(
      "Needs a camunda/zeebe:8.7-SNAPSHOT image with draining deletion, but that image has not"
          + " been published since 2026-08-14")
  public void shouldKeepTaskDataWhileProcessDefinitionIsDraining() {
    // given
    final String bpmnProcessId = "userTaskFormProcess";
    final String flowNodeBpmnId = "taskA";
    final String formId = "userTask:Form_1";
    tester.deployProcess("userTaskForm.bpmn").waitUntil().processIsDeployed();
    final String processDefinitionKey = tester.getProcessDefinitionKey();
    startInstanceOnlyOnPartition(bpmnProcessId, flowNodeBpmnId, 2);
    final String taskId = tester.getTaskId();

    // when
    tester.deleteResource(processDefinitionKey);
    // partition 1 has no instances left, so it writes DELETED right away; a later deployment
    // there confirms the importer has passed that record
    final String laterProcessKey =
        ZeebeTestUtil.deployProcess(
            zeebeClient,
            Bpmn.createExecutableProcess("laterProcess").startEvent().endEvent().done(),
            "laterProcess.bpmn");
    databaseTestExtension.processAllRecordsAndWait(processIsDeployedCheck, laterProcessKey);

    // then the task and form are kept while the definition drains
    assertThat(mockMvcHelper.doRequest(get(TasklistURIs.TASKS_URL_V1.concat("/{taskId}"), taskId)))
        .hasOkHttpStatus();
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.FORMS_URL_V1.concat("/{formId}"), formId)
                    .param("processDefinitionKey", processDefinitionKey)))
        .hasOkHttpStatus();

    // when
    tester
        .claimAndCompleteHumanTask(flowNodeBpmnId, "creditor", "\"someone\"")
        .waitUntil()
        .processIsDeleted();

    // then
    assertThat(mockMvcHelper.doRequest(get(TasklistURIs.TASKS_URL_V1.concat("/{taskId}"), taskId)))
        .hasHttpStatus(HttpStatus.NOT_FOUND);
    assertThat(
            mockMvcHelper.doRequest(
                get(TasklistURIs.FORMS_URL_V1.concat("/{formId}"), formId)
                    .param("processDefinitionKey", processDefinitionKey)))
        .hasHttpStatus(HttpStatus.NOT_FOUND);
  }

  private void startInstanceOnlyOnPartition(
      final String bpmnProcessId, final String flowNodeBpmnId, final int partitionId) {
    for (int attempt = 0; attempt < MAX_ATTEMPTS_TO_HIT_PARTITION; attempt++) {
      tester.startProcessInstance(bpmnProcessId).waitUntil().taskIsCreated(flowNodeBpmnId);
      if (Protocol.decodePartitionId(Long.parseLong(tester.getProcessInstanceId()))
          == partitionId) {
        return;
      }
      tester.cancelProcessInstance().waitUntil().taskIsCanceled(flowNodeBpmnId);
    }
    fail(
        "Expected a process instance on partition %d within %d attempts",
        partitionId, MAX_ATTEMPTS_TO_HIT_PARTITION);
  }
}

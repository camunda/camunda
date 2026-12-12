/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.task;

import static io.camunda.it.util.TestHelper.waitUntilProcessInstanceHasVariable;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1;
import io.camunda.client.api.response.DeploymentEvent;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.filter.UserTaskFilter;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.it.util.TestHelper;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.AbstractUserTaskBuilder;
import io.camunda.zeebe.model.bpmn.builder.UserTaskBuilder;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

@MultiDbTest
public class UserTaskIT {

  private static final String USER_TASKS_SEARCH = "v2/user-tasks/search";

  private static CamundaClient client;

  @Test
  void shouldExportUserTask() {
    // given
    final var dateTime = OffsetDateTime.now();

    // when
    final var processDefinitionId =
        createAndDeployUserTaskProcess(
            client,
            "test-process-id",
            "zeebe-task",
            t ->
                t.zeebeUserTask()
                    .zeebeAssignee("demo")
                    .zeebeFollowUpDate(dateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    .zeebeDueDate(dateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                    .zeebeCandidateUsers("demoUsers")
                    .zeebeCandidateGroups("demoGroup"));

    final var processInstanceId = startProcessInstance(client, "test-process-id");

    waitForTask(
        client,
        f -> f.processInstanceKey(processInstanceId).assignee("demo").state(UserTaskState.CREATED));

    final var userTasks = fetchUserTasks(client, processInstanceId);
    // then
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getPriority()).isEqualTo(50);
    assertThat(userTasks.getFirst().getUserTaskKey()).isGreaterThan(0);
    assertThat(userTasks.getFirst().getProcessInstanceKey()).isEqualTo(processInstanceId);
    assertThat(userTasks.getFirst().getProcessDefinitionKey())
        .isEqualTo(Long.valueOf(processDefinitionId));
    assertThat(userTasks.getFirst().getCreationDate()).isNotNull();
    assertThat(userTasks.getFirst().getDueDate()).isNotNull();
    assertThat(userTasks.getFirst().getFollowUpDate()).isNotNull();
    assertThat(userTasks.getFirst().getFormKey()).isNull();
    assertThat(userTasks.getFirst().getCandidateUsers()).containsExactly("demoUsers");
    assertThat(userTasks.getFirst().getCandidateGroups()).containsExactly("demoGroup");
    assertThat(userTasks.getFirst().getAssignee()).isEqualTo("demo");
    assertThat(userTasks.getFirst().getBpmnProcessId()).isEqualTo("test-process-id");
    assertThat(userTasks.getFirst().getElementId()).isEqualTo("zeebe-task");
    assertThat(userTasks.getFirst().getExternalFormReference()).isNull();
    assertThat(userTasks.getFirst().getElementInstanceKey()).isGreaterThan(0);
  }

  @Test
  void shouldCompleteUserTask() {
    // given

    // when
    final var processInstanceId = startZeebeUserTaskProcess(client, null);

    var userTasks = fetchUserTasks(client, processInstanceId);

    client.newCompleteUserTaskCommand(userTasks.getFirst().getUserTaskKey()).send().join();
    // then
    waitForTask(
        client,
        f -> {
          f.processInstanceKey(processInstanceId);
          f.state(UserTaskState.COMPLETED);
        });

    userTasks = fetchUserTasks(client, processInstanceId);
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getState()).isEqualTo(UserTaskState.COMPLETED);
    assertThat(userTasks.getFirst().getCompletionDate()).isNotNull();
  }

  @Test
  void shouldUpdateUserTask() {
    // given
    final var dateTime = OffsetDateTime.now();

    // when
    final var processInstanceId = startZeebeUserTaskProcess(client, null);

    var userTasks = fetchUserTasks(client, processInstanceId);

    client
        .newUpdateUserTaskCommand(userTasks.getFirst().getUserTaskKey())
        .priority(99)
        .candidateUsers("demoUsers")
        .candidateGroups("demoGroup")
        .dueDate(dateTime)
        .followUpDate(dateTime)
        .send()
        .join();

    // then
    waitForTask(
        client,
        f -> {
          f.processInstanceKey(processInstanceId);
          f.candidateUser("demoUsers");
        });

    userTasks = fetchUserTasks(client, processInstanceId);
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getPriority()).isEqualTo(99);
    assertThat(userTasks.getFirst().getCandidateUsers()).containsExactly("demoUsers");
    assertThat(userTasks.getFirst().getCandidateGroups()).containsExactly("demoGroup");
    assertThat(userTasks.getFirst().getDueDate()).isNotNull();
    assertThat(userTasks.getFirst().getFollowUpDate()).isNotNull();
    assertThat(userTasks.getFirst().getAssignee()).isNull();
  }

  @Test
  void shouldAssignUserTask() {
    // given

    // when
    final var processInstanceId = startZeebeUserTaskProcess(client, null);

    var userTasks = fetchUserTasks(client, processInstanceId);

    client
        .newAssignUserTaskCommand(userTasks.getFirst().getUserTaskKey())
        .assignee("demo")
        .send()
        .join();

    // then
    waitForTask(
        client,
        f -> {
          f.processInstanceKey(processInstanceId);
          f.assignee("demo");
        });

    userTasks = fetchUserTasks(client, processInstanceId);
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getAssignee()).isEqualTo("demo");
  }

  @Test
  void shouldUnassignUserTask() {
    // given

    // when
    final var processInstanceId = startZeebeUserTaskProcess(client, t -> t.zeebeAssignee("demo"));

    final var userTasks = fetchUserTasks(client, processInstanceId);

    client.newUnassignUserTaskCommand(userTasks.getFirst().getUserTaskKey()).send().join();

    // then
    Awaitility.await()
        .ignoreExceptions()
        .timeout(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .until(
            () -> {
              final var tasks =
                  client
                      .newUserTaskSearchRequest()
                      .filter(f -> f.processInstanceKey(processInstanceId))
                      .send()
                      .join()
                      .items();
              return tasks.getFirst().getAssignee() == null;
            });

    final var unassignedTasks = fetchUserTasks(client, processInstanceId);
    assertThat(unassignedTasks).hasSize(1);
    assertThat(unassignedTasks.getFirst().getAssignee()).isNull();
  }

  @Test
  void shouldExportUserTaskVariable() {
    // oracles limit of 4000 minus 2 for the ""
    final int bigVariableSize = 3998;

    // when
    createAndDeployUserTaskProcess(
        client, "test-process-id", "zeebe-task", AbstractUserTaskBuilder::zeebeUserTask);

    final var processInstanceId =
        startProcessInstance(
            client,
            "test-process-id",
            Map.of(
                "stringVariable",
                "value",
                "intVariable",
                13,
                "boolVariable",
                true,
                "bigVariable",
                "a".repeat(bigVariableSize)));

    waitForProcessTasks(client, processInstanceId);

    // then
    var tasks =
        client
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("stringVariable", "\"value\"")))
            .send()
            .join()
            .items();

    assertThat(tasks).hasSize(1);

    tasks =
        client
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("intVariable", "13")))
            .send()
            .join()
            .items();

    assertThat(tasks).hasSize(1);

    tasks =
        client
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("boolVariable", "true")))
            .send()
            .join()
            .items();

    assertThat(tasks).hasSize(1);

    tasks =
        client
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceVariables(
                        Map.of("bigVariable", "\"" + "a".repeat(bigVariableSize) + "\"")))
            .send()
            .join()
            .items();

    assertThat(tasks).hasSize(1);

    tasks =
        client
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("stringVariable", "wrong-value")))
            .send()
            .join()
            .items();

    assertThat(tasks).hasSize(0);
  }

  @Test
  void shouldExportUserTaskWithExternalFormReference() {
    // given

    // when
    createAndDeployUserTaskProcess(
        client,
        "test-process-id",
        "zeebe-task",
        t -> t.zeebeUserTask().zeebeExternalFormReference("test-form-reference"));

    final var processInstanceId = startProcessInstance(client, "test-process-id");

    waitForProcessTasks(client, processInstanceId);

    final var userTasks = fetchUserTasks(client, processInstanceId);

    // then
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getExternalFormReference()).isEqualTo("test-form-reference");
  }

  @Test
  void shouldExportUserTaskWithFormKeyReference() {
    // given
    final var form =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("form/form.form")
            .send()
            .join()
            .getForm()
            .getFirst();

    // when
    createAndDeployUserTaskProcess(
        client,
        "test-process-id",
        "zeebe-task",
        t -> t.zeebeUserTask().zeebeFormId(form.getFormId()));

    final var processInstanceId = startProcessInstance(client, "test-process-id");

    waitForProcessTasks(client, processInstanceId);

    final var userTasks = fetchUserTasks(client, processInstanceId);

    // then
    assertThat(userTasks).hasSize(1);
    assertThat(userTasks.getFirst().getExternalFormReference()).isNull();
    assertThat(userTasks.getFirst().getFormKey()).isEqualTo(form.getFormKey());
  }

  @Test
  void shouldReturnSelectedVariablesWithUserTaskSearch() {
    // given a task that shadows the process variable orderId with a local one
    final var processId = "include-variables-" + UUID.randomUUID();
    createAndDeployUserTaskProcess(
        client,
        processId,
        "task",
        t -> t.zeebeUserTask().zeebeInputExpression("\"local\"", "orderId"));
    final var longValue = "x".repeat(9_000);
    final var processInstanceKey =
        startProcessInstance(
            client,
            processId,
            Map.of("orderId", "process", "city", "Berlin", "note", longValue, "other", "o"));
    waitForProcessTasks(client, processInstanceKey);
    final var request =
        Map.of(
            "filter",
            Map.of("processInstanceKey", String.valueOf(processInstanceKey)),
            "includeVariables",
            List.of("orderId", "city", "note", "missing"));

    // when / then the innermost scope wins, a missing name is left out, and a long value is a
    // preview; retried as a whole because the task-local orderId can become searchable after the
    // process variables
    Awaitility.await()
        .timeout(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .untilAsserted(
            () -> {
              final var items =
                  TestHelper.sendRawSearchRequest(client, USER_TASKS_SEARCH, request).get("items");
              assertThat(items).hasSize(1);
              final Map<String, JsonNode> byName = new HashMap<>();
              items
                  .get(0)
                  .get("variables")
                  .forEach(variable -> byName.put(variable.get("name").asText(), variable));
              assertThat(byName).containsOnlyKeys("orderId", "city", "note");
              assertThat(byName.get("orderId").get("value").asText()).isEqualTo("\"local\"");
              assertThat(byName.get("orderId").get("scopeKey").asText())
                  .isNotEqualTo(String.valueOf(processInstanceKey));
              assertThat(byName.get("city").get("value").asText()).isEqualTo("\"Berlin\"");
              assertThat(byName.get("city").get("isTruncated").asBoolean()).isFalse();
              assertThat(byName.get("note").get("isTruncated").asBoolean()).isTrue();
              assertThat(byName.get("note").get("value").asText())
                  .hasSizeLessThan(longValue.length());
            });
  }

  @Test
  void shouldReturnNoVariablesWithUserTaskSearchWithoutIncludeVariables() {
    // given
    final var processId = "no-include-variables-" + UUID.randomUUID();
    createAndDeployUserTaskProcess(
        client, processId, "task", AbstractUserTaskBuilder::zeebeUserTask);
    final var processInstanceKey =
        startProcessInstance(client, processId, Map.of("orderId", "process"));
    waitForProcessTasks(client, processInstanceKey);
    waitUntilProcessInstanceHasVariable(client, processInstanceKey, "orderId", "\"process\"");

    // when
    final var items =
        TestHelper.sendRawSearchRequest(
                client,
                USER_TASKS_SEARCH,
                Map.of("filter", Map.of("processInstanceKey", String.valueOf(processInstanceKey))))
            .get("items");

    // then
    assertThat(items).hasSize(1);
    assertThat(items.get(0).get("variables")).isEmpty();
  }

  @Test
  void shouldRejectUserTaskSearchAboveIncludeVariablesLimits() {
    // given
    final var request =
        Map.of(
            "includeVariables",
            List.of("v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11"),
            "page",
            Map.of("limit", 101));

    // when
    final var problem = TestHelper.sendRawSearchRequest(client, USER_TASKS_SEARCH, request, 400);

    // then
    assertThat(problem.get("title").asText()).isEqualTo("INVALID_ARGUMENT");
    assertThat(problem.get("detail").asText())
        .contains("includeVariables names 11 variables, but at most 10 are allowed")
        .contains("page.limit is 101, but at most 100 are allowed when includeVariables is set");
  }

  public static List<UserTask> fetchUserTasks(
      final CamundaClient client, final long processInstanceId) {
    return client
        .newUserTaskSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceId))
        .send()
        .join()
        .items();
  }

  public static Long startZeebeUserTaskProcess(
      final CamundaClient client, final Consumer<UserTaskBuilder> taskParams) {
    if (taskParams != null) {
      createAndDeployUserTaskProcess(
          client,
          "test-process-id",
          "zeebe-task",
          AbstractUserTaskBuilder::zeebeUserTask,
          taskParams);
    } else {
      createAndDeployUserTaskProcess(
          client, "test-process-id", "zeebe-task", AbstractUserTaskBuilder::zeebeUserTask);
    }
    final var processInstanceKey = startProcessInstance(client, "test-process-id");

    waitForProcessTasks(client, processInstanceKey);

    return processInstanceKey;
  }

  @SafeVarargs
  public static String createAndDeployUserTaskProcess(
      final CamundaClient camundaClient,
      final String processId,
      final String elementBpmnId,
      final Consumer<UserTaskBuilder>... taskModifiers) {
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess(processId)
            .startEvent("start")
            .userTask(
                elementBpmnId,
                task -> Arrays.stream(taskModifiers).forEach(modifier -> modifier.accept(task)))
            .endEvent()
            .done();
    final DeployResourceCommandStep1.DeployResourceCommandStep2 deployProcessCommandStep1 =
        camundaClient.newDeployResourceCommand().addProcessModel(process, processId + ".bpmn");
    final DeploymentEvent deploymentEvent = deployProcessCommandStep1.send().join();
    return String.valueOf(deploymentEvent.getProcesses().getFirst().getProcessDefinitionKey());
  }

  public static void waitForProcessTasks(
      final CamundaClient client, final Long processInstanceKey) {
    waitForTask(client, f -> f.processInstanceKey(processInstanceKey).state(UserTaskState.CREATED));
  }

  public static Long startProcessInstance(final CamundaClient client, final String processId) {
    return startProcessInstance(client, processId, Map.of());
  }

  public static Long startProcessInstance(
      final CamundaClient client, final String processId, final Map<String, Object> variables) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  public static void waitForTask(
      final CamundaClient client, final Consumer<UserTaskFilter> filterConsumer) {
    Awaitility.await()
        .ignoreExceptions()
        .timeout(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .until(
            () ->
                !client
                    .newUserTaskSearchRequest()
                    .filter(filterConsumer)
                    .send()
                    .join()
                    .items()
                    .isEmpty());
  }
}

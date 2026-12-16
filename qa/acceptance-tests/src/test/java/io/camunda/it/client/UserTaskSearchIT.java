/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.assertSorted;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.deployResource;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.it.util.TestHelper.startProcessInstanceWithBusinessId;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static io.camunda.search.schema.config.IndexConfiguration.DEFAULT_VARIABLE_SIZE_THRESHOLD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.filter.UserTaskFilter;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.request.UserTaskSearchRequest;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.compatibility.CompatibilityTest;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.UserTaskBuilder;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
@CompatibilityTest
class UserTaskSearchIT {
  private static Long userTaskKeyTaskAssigned;
  private static Long userTaskSubprocessKey;
  private static Long childUserTaskKey;
  private static Long parentProcessInstanceKey;
  private static Long childProcessInstanceKey;
  private static Long userTaskOverlapKey;
  private static OffsetDateTime defaultProcessTaskDate;
  private static final String LARGE_VAR_NAME = "largeVariable";
  private static final String LARGE_VALUE = "b".repeat(DEFAULT_VARIABLE_SIZE_THRESHOLD + 10);
  // the two plain "process" instances carry distinct businessIds so the filter/sort can be
  // asserted deterministically; the parent process carries a non-"order-*" businessId that the
  // child user task inherits (mirroring the rootProcessInstanceKey child-inheritance test)
  private static final String BUSINESS_ID_1 = "order-001";
  private static final String BUSINESS_ID_2 = "order-002";
  private static final String CHILD_PARENT_BUSINESS_ID = "biz-parent-001";
  // the two plain "process" tasks evaluate their display name from the businessId
  private static final String DISPLAY_NAME_1 = "Order " + BUSINESS_ID_1;
  private static final String DISPLAY_NAME_2 = "Order " + BUSINESS_ID_2;
  // the engine cuts a display name above 256 characters to 253 plus "..."
  private static final String LONG_DISPLAY_NAME = "x".repeat(300);
  private static final String EXPECTED_TRUNCATED_DISPLAY_NAME = "x".repeat(253) + "...";
  // started in the reverse of their name order, so creation order can't pass for a sort
  private static final String SORT_DISPLAY_NAME_A = "Sort A";
  private static final String SORT_DISPLAY_NAME_B = "Sort B";
  private static List<Long> failedDisplayNameProcessInstanceKeys;
  private static long longDisplayNameProcessInstanceKey;
  private static final String SELECTED_VARIABLES_PROCESS_ID = "selectedVariablesProcess";
  // about 1 MB, far above the preview size of every store; the markers show which end a preview
  // keeps
  private static final String ONE_MB_NOTE_START = "note-start-";
  private static final String ONE_MB_NOTE_END = "-note-end";
  private static final String ONE_MB_NOTE =
      ONE_MB_NOTE_START + "n".repeat(1024 * 1024) + ONE_MB_NOTE_END;
  private static long instanceWithBothVariablesKey;
  private static long instanceWithVarAKey;
  private static long instanceWithNoVariablesKey;

  private static CamundaClient camundaClient;

  @BeforeAll
  static void beforeAll() {

    defaultProcessTaskDate =
        deployProcess(
            "process",
            "simple.bpmn",
            "test",
            "",
            "",
            t -> t.zeebeDisplayNameExpression("\"Order \" + camunda.processInstance.businessId"));
    deployProcess("process-2", "simple-2.bpmn", "test-2", "group", "user");
    deployProcess("process-3", "simple-3.bpmn", "test-3", "", "", "30");
    deployProcessFromResourcePath("/process/bpm_variable_test.bpmn", "bpm_variable_test.bpmn");
    deployProcessFromResourcePath(
        "/process/bpmn_subprocess_case.bpmn", "bpmn_subprocess_case.bpmn");
    deployProcessFromResourcePath(
        "/process/process_with_overlapping_variables.bpmn",
        "process_with_overlapping_variables.bpmn");

    deployResource(camundaClient, "form/form.form");
    deployProcessFromResourcePath("/process/process_with_form.bpmn", "process_with_form.bpmn");
    deployProcessFromResourcePath("/process/job_worker_process.bpmn", "job_worker_process.bpmn");

    // Deploy parent-child process for testing rootProcessInstanceKey
    deployProcessFromResourcePath("/process/child_with_usertask.bpmn", "child_with_usertask.bpmn");
    deployProcessFromResourcePath(
        "/process/parent_with_child_usertask.bpmn", "parent_with_child_usertask.bpmn");

    startProcessInstanceWithBusinessId(camundaClient, "process", BUSINESS_ID_1);
    startProcessInstance(camundaClient, "process-2");
    startProcessInstanceWithBusinessId(camundaClient, "process", BUSINESS_ID_2);
    startProcessInstance(camundaClient, "process-3");
    startProcessInstance(camundaClient, "bpmProcessVariable");
    startProcessInstance(camundaClient, "processWithForm");
    startProcessInstance(
        camundaClient, "processWithSubProcess", Map.of(LARGE_VAR_NAME, LARGE_VALUE));
    startProcessInstance(
        camundaClient,
        "jobWorkerProcess"); // Start a Job Worker instance in order to validate if User Tasks
    // queries has the same result

    // Start parent process that calls child process with user task
    parentProcessInstanceKey =
        startProcessInstanceWithBusinessId(
                camundaClient, "parentWithChildUserTask", CHILD_PARENT_BUSINESS_ID)
            .getProcessInstanceKey();

    startProcessInstance(camundaClient, "processWithOverlappingVars");

    // started after the other instances, so the task completed in waitForTasksBeingExported (the
    // first by key) stays the same
    startDisplayNameInstances();
    startSelectedVariablesInstances();

    waitForTasksBeingExported();
    waitForSelectedVariablesBeingExported();

    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.elementId("TaskSub")).send().join();
    userTaskSubprocessKey = userTaskList.items().stream().findFirst().get().getUserTaskKey();

    // Get the child user task and its process instance key
    final var childUserTaskList =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.elementId("ChildUserTask"))
            .send()
            .join();
    final var childUserTask = childUserTaskList.items().stream().findFirst().get();
    childUserTaskKey = childUserTask.getUserTaskKey();
    childProcessInstanceKey = childUserTask.getProcessInstanceKey();

    final var overlapUserTaskList =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.elementId("TaskOverlap"))
            .send()
            .join();
    userTaskOverlapKey = overlapUserTaskList.items().stream().findFirst().get().getUserTaskKey();
  }

  @Test
  public void shouldRetrieveTaskByLocalVariable() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.localVariables(Map.of("task02", "1")))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);

    // Validate that names "P1" and "P2" exist in the result
    assertThat(result.items().stream().map(UserTask::getName))
        .containsExactlyInAnyOrder("P1")
        .doesNotContain("P2");
  }

  @Test
  public void shouldRetrieveTaskByMapLocalVariable() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.localVariables(Map.of("task02", 1)))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);

    // Validate that names "P1" and "P2" exist in the result
    assertThat(result.items().stream().map(UserTask::getName))
        .containsExactlyInAnyOrder("P1")
        .doesNotContain("P2");
  }

  @Test
  public void shouldRetrieveTaskByProcessInstanceVariable() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("task02", "1")))
            .send()
            .join();

    // Validate the size of the items
    assertThat(result.items()).hasSize(2);

    // Validate that names "P1" and "P2" exist in the result
    assertThat(result.items().stream().map(UserTask::getName))
        .containsExactlyInAnyOrder("P1", "P2");
  }

  @Test
  public void shouldRetrieveTaskByMapProcessInstanceVariable() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("task02", 1)))
            .send()
            .join();

    // Validate the size of the items
    assertThat(result.items()).hasSize(2);

    // Validate that names "P1" and "P2" exist in the result
    assertThat(result.items().stream().map(UserTask::getName))
        .containsExactlyInAnyOrder("P1", "P2");
  }

  @Test
  public void shouldRetrieveTaskByProcessInstanceAndLocalVariable() {
    final Map<String, Object> variableValueFilter = Map.of("task02", 1);
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceVariables(variableValueFilter)
                        .localVariables(variableValueFilter))
            .send()
            .join();

    // Validate the size of the items
    assertThat(result.items()).hasSize(1);

    // Validate that name "P1" exists in the result
    assertThat(result.items().stream().map(UserTask::getName)).containsExactlyInAnyOrder("P1");
  }

  @Test
  public void shouldHaveCorrectUserTaskName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.elementId("form_process"))
            .send()
            .join();
    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getName()).isEqualTo("Form");
  }

  @Test
  public void shouldReturnCountWithPageZero() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.elementId("form_process"))
            .page(p -> p.limit(0))
            .send()
            .join();
    // then
    assertThat(result.items()).isEmpty();
    assertThat(result.page().totalItems()).isOne();
  }

  @Test
  public void shouldUseUserTaskElementIdIfNameNotSet() {
    // when
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.elementId("test-2")).send().join();
    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getName()).isEqualTo("test-2");
  }

  @Test
  public void shouldRetrieveVariablesFromUserTask() {
    final var resultUserTaskQuery =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.localVariables(Map.of("task02", "1")))
            .send()
            .join();

    // Retrieve userTaskKey that contains variables
    final var userTaskKey = resultUserTaskQuery.items().getFirst().getUserTaskKey();

    final var resultVariableQuery =
        camundaClient.newUserTaskVariableSearchRequest(userTaskKey).send().join();
    assertThat(resultVariableQuery.items()).hasSize(2);
  }

  @Test
  public void shouldRetrieveTaskByPriority() {
    // when
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.priority(30)).send().join();

    // then
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldRetrieveTaskByPriorityFilterGtLt() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.priority(b -> b.gt(29).lt(31)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldRetrieveTaskByPriorityFilterGteLte() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.priority(b -> b.gte(30).lte(30)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldRetrieveTaskByPriorityFilterIn() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.priority(b -> b.in(Integer.MAX_VALUE, 30)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldThrowExceptionIfVariableValueNullInConsumer() {

    // when
    final var exception =
        assertThatExceptionOfType(IllegalArgumentException.class)
            .isThrownBy(
                () ->
                    camundaClient
                        .newUserTaskSearchRequest()
                        .filter(
                            f -> f.processInstanceVariables(List.of(vf -> vf.name("process01"))))
                        .send()
                        .join())
            .actual();
    // then
    assertThat(exception.getMessage())
        .contains("Variable value cannot be null for variable 'process01'");
  }

  @Test
  public void shouldThrowExceptionIfVariableValueNullInMap() {
    // given
    final Map<String, Object> variables = new HashMap<>();
    variables.put("process01", null);

    // when
    final var exception =
        assertThatExceptionOfType(IllegalArgumentException.class)
            .isThrownBy(
                () ->
                    camundaClient
                        .newUserTaskSearchRequest()
                        .filter(f -> f.processInstanceVariables(variables))
                        .send()
                        .join())
            .actual();
    // then
    assertThat(exception.getMessage())
        .contains("Variable value cannot be null for variable 'process01'");
  }

  @Test
  public void shouldThrowExceptionIfVariableValueEmptyFilter() {
    // when
    final var exception =
        assertThatExceptionOfType(IllegalArgumentException.class)
            .isThrownBy(
                () ->
                    camundaClient
                        .newUserTaskSearchRequest()
                        .filter(
                            f ->
                                f.processInstanceVariables(
                                    List.of(vf -> vf.name("process01").value(v -> {}))))
                        .send()
                        .join())
            .actual();
    // then
    assertThat(exception.getMessage())
        .contains("Variable value cannot be null for variable 'process01'");
  }

  @Test
  public void shouldNotRetrieveTaskByInvalidVariableValue() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceVariables(Map.of("process01", "\"pVariable\"")))
            .send()
            .join();
    assertThat(result.items()).isEmpty();
  }

  @Test
  public void shouldNotRetrieveTaskIfNotAllLocalVariablesMatch() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.localVariables(Map.of("task02", "1", "task01", "\"test\"")))
            .send()
            .join();
    assertThat(result.items()).isEmpty();
  }

  @Test
  public void shouldRetrieveAllTasks() {
    final var result = camundaClient.newUserTaskSearchRequest().send().join();
    assertThat(result.items()).hasSize(20);
  }

  @Test
  public void shouldRetrieveTaskByLocalVariablesLike() {

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.localVariables(
                        List.of(vf -> vf.name("task01").value(v -> v.like("\"te*\"")))))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldRetrieveTaskByLocalVariablesIn() {

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.localVariables(List.of(vf -> vf.name("task01").value(v -> v.in("\"test\"")))))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);
  }

  @Test
  public void shouldRetrieveTaskByAssignee() {
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.assignee("demo")).send().join();
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getAssignee()).isEqualTo("demo");
    assertThat(result.items().getFirst().getUserTaskKey()).isEqualTo(userTaskKeyTaskAssigned);
  }

  @Test
  public void shouldRetrieveTaskByAssigneeFilterIn() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.assignee(b -> b.in("not-found", "demo")))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    final var first = result.items().getFirst();
    assertThat(first.getAssignee()).isEqualTo("demo");
    assertThat(first.getUserTaskKey()).isEqualTo(userTaskKeyTaskAssigned);
  }

  @Test
  public void shouldRetrieveTaskByState() {
    final var resultCreated =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.CREATED))
            .send()
            .join();
    assertThat(resultCreated.items()).hasSize(19);
    resultCreated
        .items()
        .forEach(item -> assertThat(item.getState()).isEqualTo(UserTaskState.CREATED));

    final var resultCompleted =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .send()
            .join();
    assertThat(resultCompleted.items()).hasSize(1);
    resultCompleted
        .items()
        .forEach(item -> assertThat(item.getState()).isEqualTo(UserTaskState.COMPLETED));
  }

  @Test
  public void shouldRetrieveTaskByIsSuspendedFalse() {
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.isSuspended(false)).send().join();
    assertThat(result.items()).isNotEmpty();
    result.items().forEach(item -> assertThat(item.isSuspended()).isFalse());
  }

  @Test
  public void shouldNotRetrieveAnyTaskByIsSuspendedTrue() {
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.isSuspended(true)).send().join();
    assertThat(result.items()).isEmpty();
  }

  @Test
  public void shouldRetrieveTaskByTaskDefinitionId() {
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.elementId("test-2")).send().join();
    assertThat(result.items()).hasSize(1);
    result.items().forEach(item -> assertThat(item.getElementId()).isEqualTo("test-2"));
  }

  @Test
  public void shouldRetrieveTaskByBpmnProcessId() {
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process"))
            .send()
            .join();
    assertThat(result.items()).hasSize(2);
    result.items().forEach(item -> assertThat(item.getBpmnProcessId()).isEqualTo("process"));
  }

  @Test
  void shouldRetrieveTaskByBpmnProcessIdIn() {
    // when - "process-2" and "process-3" each have exactly one task
    final Consumer<StringProperty> inFilter = b -> b.in("process-2", "process-3");
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId(inFilter))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(2);
    result
        .items()
        .forEach(item -> assertThat(item.getBpmnProcessId()).isIn("process-2", "process-3"));
  }

  @Test
  void shouldRetrieveTaskByBpmnProcessIdLike() {
    // when - "process-?" matches "process-2" and "process-3" (single char after dash)
    final Consumer<StringProperty> likeFilter = b -> b.like("process-?");
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId(likeFilter))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(2);
    result.items().forEach(item -> assertThat(item.getBpmnProcessId()).startsWith("process-"));
  }

  @Test
  void shouldRetrieveTaskByProcessDefinitionKey() {
    // given - use a process with exactly one task to get an unambiguous processDefinitionKey
    final var taskSearch =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-2"))
            .send()
            .join();
    assertThat(taskSearch.items()).hasSize(1);
    final var processDefinitionKey = taskSearch.items().getFirst().getProcessDefinitionKey();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processDefinitionKey(processDefinitionKey))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    result
        .items()
        .forEach(
            item -> assertThat(item.getProcessDefinitionKey()).isEqualTo(processDefinitionKey));
  }

  @Test
  void shouldRetrieveTaskByProcessDefinitionKeyIn() {
    // given - "process-2" and "process-3" each have exactly one task
    final var key2 =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-2"))
            .send()
            .join()
            .items()
            .getFirst()
            .getProcessDefinitionKey();
    final var key3 =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-3"))
            .send()
            .join()
            .items()
            .getFirst()
            .getProcessDefinitionKey();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processDefinitionKey(b -> b.in(key2, key3)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(2);
    result.items().forEach(item -> assertThat(item.getProcessDefinitionKey()).isIn(key2, key3));
  }

  @Test
  void shouldRetrieveTaskByProcessInstanceKey() {
    // when - childProcessInstanceKey has exactly one user task
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceKey(childProcessInstanceKey))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getProcessInstanceKey())
        .isEqualTo(childProcessInstanceKey);
  }

  @Test
  void shouldRetrieveTaskByProcessInstanceKeyIn() {
    // given - "process-2" has exactly one task; childProcessInstanceKey also has exactly one task
    final var process2InstanceKey =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-2"))
            .send()
            .join()
            .items()
            .getFirst()
            .getProcessInstanceKey();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f -> f.processInstanceKey(b -> b.in(childProcessInstanceKey, process2InstanceKey)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(2);
    result
        .items()
        .forEach(
            item ->
                assertThat(item.getProcessInstanceKey())
                    .isIn(childProcessInstanceKey, process2InstanceKey));
  }

  @Test
  public void shouldRetrieveTaskByName() {
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.name("P2")).send().join();
    assertThat(result.items()).hasSize(1);
    result.items().forEach(item -> assertThat(item.getName()).isEqualTo("P2"));
  }

  @Test
  public void shouldRetrieveTaskByCandidateGroup() {
    final var expectedGroup = List.of("group");
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.candidateGroup("group"))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);

    result.items().forEach(item -> assertThat(item.getCandidateGroups()).isEqualTo(expectedGroup));
  }

  @Test
  public void shouldRetrieveTaskByCandidateGroupFilter() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.candidateGroup(b -> b.like("grou?")))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items()).extracting("candidateGroups").containsExactly(List.of("group"));
  }

  @Test
  public void shouldRetrieveTaskByCandidateUser() {
    final var expectedUser = List.of("user");
    final var result =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.candidateUser("user")).send().join();
    assertThat(result.items()).hasSize(1);

    result.items().forEach(item -> assertThat(item.getCandidateUsers()).isEqualTo(expectedUser));
  }

  @Test
  public void shouldRetrieveTaskByCandidateUserFilterIn() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.candidateUser(b -> b.in("not-found", "user")))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items()).extracting("candidateUsers").containsExactly(List.of("user"));
  }

  @Test
  public void shouldValidatePagination() {
    final var result = camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();
    assertThat(result.items()).hasSize(1);
    final var key = result.items().getFirst().getUserTaskKey();
    // apply searchAfter
    final var resultAfter =
        camundaClient
            .newUserTaskSearchRequest()
            .page(p -> p.after(result.page().endCursor()))
            .send()
            .join();

    assertThat(resultAfter.items()).hasSize(19);
    // apply searchBefore
    final var resultBefore =
        camundaClient
            .newUserTaskSearchRequest()
            .page(p -> p.before(resultAfter.page().startCursor()))
            .send()
            .join();
    assertThat(result.items()).hasSize(1);
    assertThat(resultBefore.items().getFirst().getUserTaskKey()).isEqualTo(key);
  }

  @Test
  public void shouldSortTasksByCreationDateASC() {
    final var result =
        camundaClient.newUserTaskSearchRequest().sort(s -> s.creationDate().asc()).send().join();

    assertThat(result.items()).hasSize(20);

    // Assert that the creation date of item 0 is before item 1, and item 1 is before item 2
    final UserTask firstItem = result.items().get(0);
    assertThat(firstItem.getCreationDate()).isBefore(result.items().get(1).getCreationDate());
    assertThat(result.items().get(1).getCreationDate())
        .isBefore(result.items().get(2).getCreationDate());
  }

  @Test
  public void shouldSortTasksByStartDateDESC() {
    final var result =
        camundaClient.newUserTaskSearchRequest().sort(s -> s.creationDate().desc()).send().join();

    assertThat(result.items()).hasSize(20);

    assertThat(result.items().get(0).getCreationDate())
        .isAfterOrEqualTo(result.items().get(1).getCreationDate());
    assertThat(result.items().get(1).getCreationDate())
        .isAfterOrEqualTo(result.items().get(2).getCreationDate());
    assertThat(result.items().get(2).getCreationDate())
        .isAfterOrEqualTo(result.items().get(3).getCreationDate());
  }

  @Test
  void shouldSortTasksByName() {
    // when
    final var resultAsc =
        camundaClient.newUserTaskSearchRequest().sort(s -> s.name().asc()).send().join();
    final var resultDesc =
        camundaClient.newUserTaskSearchRequest().sort(s -> s.name().desc()).send().join();
    assertSorted(resultAsc, resultDesc, UserTask::getName);
  }

  @Test
  public void shouldRetrieveTaskByTenantId() {
    final var resultDefaultTenant =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.tenantId("<default>")).send().join();
    assertThat(resultDefaultTenant.items()).hasSize(20);
    resultDefaultTenant
        .items()
        .forEach(item -> assertThat(item.getTenantId()).isEqualTo("<default>"));

    final var resultNonExistent =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.tenantId("<default123>"))
            .send()
            .join();
    assertThat(resultNonExistent.items()).isEmpty();
  }

  @Test
  public void retrievedTasksShouldIncludePriority() {
    final var resultDefaultPriority =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-2"))
            .send()
            .join();
    assertThat(resultDefaultPriority.items()).hasSize(1);
    assertThat(resultDefaultPriority.items().getFirst().getPriority()).isEqualTo(50);

    final var resultDefinedPriority =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process-3"))
            .send()
            .join();
    assertThat(resultDefinedPriority.items()).hasSize(1);
    assertThat(resultDefinedPriority.items().getFirst().getPriority()).isEqualTo(30);
  }

  @Test
  void shouldGetUserTaskByKey() {
    // given
    final var searchResult =
        camundaClient.newUserTaskSearchRequest().filter(f -> f.elementId("TaskSub")).send().join();
    assertThat(searchResult.items()).hasSize(1);
    final var expectedTask = searchResult.items().getFirst();

    // when - retrieve the subprocess task which is in an active state
    final var result = camundaClient.newUserTaskGetRequest(userTaskSubprocessKey).send().join();

    // then
    assertThat(result).usingRecursiveComparison().isEqualTo(expectedTask);
  }

  @Test
  void shouldReturnRootProcessInstanceKeyDifferentFromProcessInstanceKeyForChildProcess() {
    // when - get the child user task from a call activity
    final var childUserTask = camundaClient.newUserTaskGetRequest(childUserTaskKey).send().join();

    // then - for child process, rootProcessInstanceKey should be the parent process instance key
    assertThat(childUserTask.getProcessInstanceKey()).isEqualTo(childProcessInstanceKey);
    assertThat(childUserTask.getRootProcessInstanceKey()).isEqualTo(parentProcessInstanceKey);
    assertThat(childUserTask.getRootProcessInstanceKey())
        .isNotEqualTo(childUserTask.getProcessInstanceKey());
  }

  @Test
  void shouldRetrieveTasksByRootProcessInstanceKeyIncludingCalledProcessTasks() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.rootProcessInstanceKey(parentProcessInstanceKey))
            .send()
            .join();

    // then - the task of the called process is found by the key of the calling root process
    assertThat(result.items())
        .isNotEmpty()
        .extracting(UserTask::getRootProcessInstanceKey)
        .containsOnly(parentProcessInstanceKey);
    assertThat(result.items()).extracting(UserTask::getUserTaskKey).contains(childUserTaskKey);
  }

  @Test
  void shouldNotRetrieveTasksOfOtherRootsByRootProcessInstanceKey() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.rootProcessInstanceKey(childProcessInstanceKey))
            .send()
            .join();

    // then - childProcessInstanceKey is a child, never a root, so no task has it as its root
    assertThat(result.items()).isEmpty();
  }

  @Test
  void shouldExcludeTasksOfRootByNotEqualsRootProcessInstanceKey() {
    // given - the called process task belongs to the parent root, the "process-2" task to its own
    final var process2InstanceKey = processInstanceKeyOfProcess2();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceKey(b -> b.in(childProcessInstanceKey, process2InstanceKey))
                        .rootProcessInstanceKey(b -> b.neq(parentProcessInstanceKey)))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(UserTask::getProcessInstanceKey)
        .containsExactly(process2InstanceKey);
  }

  @Test
  void shouldExcludeTasksOfRootByNotInRootProcessInstanceKey() {
    // given
    final var process2InstanceKey = processInstanceKeyOfProcess2();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceKey(b -> b.in(childProcessInstanceKey, process2InstanceKey))
                        .rootProcessInstanceKey(b -> b.notIn(parentProcessInstanceKey)))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(UserTask::getProcessInstanceKey)
        .containsExactly(process2InstanceKey);
  }

  @Test
  void shouldFilterByRootProcessInstanceKeyExists() {
    // given
    final var process2InstanceKey = processInstanceKeyOfProcess2();

    // when
    final var withRootKey =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceKey(b -> b.in(childProcessInstanceKey, process2InstanceKey))
                        .rootProcessInstanceKey(b -> b.exists(true)))
            .send()
            .join();
    final var withoutRootKey =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.processInstanceKey(b -> b.in(childProcessInstanceKey, process2InstanceKey))
                        .rootProcessInstanceKey(b -> b.exists(false)))
            .send()
            .join();

    // then - every task created by this version carries a root key
    assertThat(withRootKey.items())
        .extracting(UserTask::getProcessInstanceKey)
        .containsExactlyInAnyOrder(childProcessInstanceKey, process2InstanceKey);
    assertThat(withoutRootKey.items()).isEmpty();
  }

  @Test
  void shouldReturnUserTaskVariablesWithRootProcessInstanceKey() {
    // when - get variables from child user task
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(childUserTaskKey)
            .sort(s -> s.name().asc())
            .send()
            .join();

    // then - all variables should have rootProcessInstanceKey pointing to parent process
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            variable -> {
              assertThat(variable.getRootProcessInstanceKey())
                  .as(
                      "Variable '%s' should have rootProcessInstanceKey pointing to parent process",
                      variable.getName())
                  .isEqualTo(parentProcessInstanceKey);
              assertThat(variable.getProcessInstanceKey())
                  .as(
                      "Variable '%s' should have processInstanceKey pointing to child process",
                      variable.getName())
                  .isEqualTo(childProcessInstanceKey);
            });
  }

  @Test
  void shouldReturnUserTaskBusinessIdInheritedFromOwningInstance() {
    // when - get the child user task from a call activity whose parent was started with a
    // businessId
    final var childUserTask = camundaClient.newUserTaskGetRequest(childUserTaskKey).send().join();

    // then - the child instance inherits the owning (parent) instance's businessId, and the user
    // task is stamped from its owning instance (mirroring rootProcessInstanceKey inheritance)
    assertThat(childUserTask.getBusinessId()).isEqualTo(CHILD_PARENT_BUSINESS_ID);
  }

  @Test
  void shouldRetrieveUserTaskByBusinessId() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(BUSINESS_ID_1))
            .send()
            .join();

    // then - only the "process" instance started with that businessId matches
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getBusinessId()).isEqualTo(BUSINESS_ID_1);
    assertThat(result.items().getFirst().getBpmnProcessId()).isEqualTo("process");
  }

  @Test
  void shouldRetrieveUserTaskByBusinessIdLike() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(b -> b.like("order-*")))
            .send()
            .join();

    // then - both "process" instances carry an "order-*" businessId
    assertThat(result.items()).hasSize(2);
    assertThat(result.items())
        .extracting(UserTask::getBusinessId)
        .containsExactlyInAnyOrder(BUSINESS_ID_1, BUSINESS_ID_2);
  }

  @Test
  void shouldSortUserTasksByBusinessId() {
    // when - filter to the in-process tasks carrying an "order-*" businessId (the rest are null,
    // which sorts inconsistently across backends) and order by businessId
    final var resultAsc =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(b -> b.like("order-*")))
            .sort(s -> s.businessId().asc())
            .send()
            .join();
    final var resultDesc =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(b -> b.like("order-*")))
            .sort(s -> s.businessId().desc())
            .send()
            .join();

    // then
    assertThat(resultAsc.items()).hasSize(2);
    assertThat(resultDesc.items()).hasSize(2);
    assertThat(resultAsc.items().getFirst().getBusinessId()).isEqualTo(BUSINESS_ID_1);
    assertThat(resultAsc.items().getLast().getBusinessId()).isEqualTo(BUSINESS_ID_2);
    assertThat(resultDesc.items().getFirst().getBusinessId()).isEqualTo(BUSINESS_ID_2);
    assertThat(resultDesc.items().getLast().getBusinessId()).isEqualTo(BUSINESS_ID_1);
  }

  @Test
  void shouldReturnEvaluatedDisplayName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(BUSINESS_ID_1))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getDisplayName()).isEqualTo(DISPLAY_NAME_1);
  }

  @Test
  void shouldGetUserTaskWithDisplayName() {
    // given
    final long userTaskKey =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.businessId(BUSINESS_ID_1))
            .send()
            .join()
            .items()
            .getFirst()
            .getUserTaskKey();

    // when
    final var userTask = camundaClient.newUserTaskGetRequest(userTaskKey).send().join();

    // then
    assertThat(userTask.getDisplayName()).isEqualTo(DISPLAY_NAME_1);
  }

  @Test
  void shouldRetrieveUserTaskByDisplayName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(DISPLAY_NAME_1))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getBusinessId()).isEqualTo(BUSINESS_ID_1);
  }

  @Test
  void shouldRetrieveUserTasksByDisplayNameLike() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.like("Order *")))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(UserTask::getDisplayName)
        .containsExactlyInAnyOrder(DISPLAY_NAME_1, DISPLAY_NAME_2);
  }

  @Test
  void shouldRetrieveUserTasksWithDisplayName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.exists(true)))
            .send()
            .join();

    // then
    assertThat(result.items())
        .extracting(UserTask::getDisplayName)
        .containsExactlyInAnyOrder(
            DISPLAY_NAME_1,
            DISPLAY_NAME_2,
            EXPECTED_TRUNCATED_DISPLAY_NAME,
            SORT_DISPLAY_NAME_A,
            SORT_DISPLAY_NAME_B);
  }

  @Test
  void shouldExcludeUserTasksWithoutDisplayNameFromNotEquals() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.neq(DISPLAY_NAME_1)))
            .send()
            .join();

    // then - the other named tasks, none of the tasks without a display name
    assertThat(result.items())
        .extracting(UserTask::getDisplayName)
        .containsExactlyInAnyOrder(
            DISPLAY_NAME_2,
            EXPECTED_TRUNCATED_DISPLAY_NAME,
            SORT_DISPLAY_NAME_A,
            SORT_DISPLAY_NAME_B);
  }

  @Test
  void shouldRetrieveUserTasksWithoutDisplayName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.exists(false)))
            .send()
            .join();

    // then - the tasks without a display name definition and those whose display name failed
    assertThat(result.items()).hasSize(15);
    assertThat(result.items()).extracting(UserTask::getDisplayName).containsOnlyNulls();
  }

  @Test
  void shouldSortUserTasksByDisplayName() {
    // when - only the sort pair, since stores place nulls differently
    final var resultAsc =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.like("Sort *")))
            .sort(s -> s.displayName().asc())
            .send()
            .join();
    final var resultDesc =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.displayName(b -> b.like("Sort *")))
            .sort(s -> s.displayName().desc())
            .send()
            .join();

    // then
    assertThat(resultAsc.items())
        .extracting(UserTask::getDisplayName)
        .containsExactly(SORT_DISPLAY_NAME_A, SORT_DISPLAY_NAME_B);
    assertThat(resultDesc.items())
        .extracting(UserTask::getDisplayName)
        .containsExactly(SORT_DISPLAY_NAME_B, SORT_DISPLAY_NAME_A);
  }

  @Test
  void shouldCreateUserTaskWithoutDisplayNameWhenEvaluationFails() {
    // when
    final var userTasks =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceKey(b -> b.in(failedDisplayNameProcessInstanceKeys)))
            .send()
            .join();
    final var incidents =
        camundaClient
            .newIncidentSearchRequest()
            .filter(f -> f.processInstanceKey(b -> b.in(failedDisplayNameProcessInstanceKeys)))
            .send()
            .join();

    // then
    assertThat(userTasks.items()).hasSize(failedDisplayNameProcessInstanceKeys.size());
    assertThat(userTasks.items()).extracting(UserTask::getDisplayName).containsOnlyNulls();
    assertThat(incidents.items()).isEmpty();
  }

  @Test
  void shouldTruncateLongDisplayName() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.processInstanceKey(longDisplayNameProcessInstanceKey))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getDisplayName())
        .isEqualTo(EXPECTED_TRUNCATED_DISPLAY_NAME);
  }

  @Test
  void shouldReturnSelectedVariablesOfEachUserTask() {
    // when
    final var tasks = searchSelectedVariablesTasks(r -> r.includeVariables("varA", "varB"));

    // then every task comes back, each with the names it has; short values come back whole
    assertThat(tasks).hasSize(3);
    final var both = variablesByName(tasks.get(instanceWithBothVariablesKey));
    assertThat(both).containsOnlyKeys("varA", "varB");
    assertThat(both.get("varA").getValue()).isEqualTo("\"a\"");
    assertThat(both.get("varA").isTruncated()).isFalse();
    assertThat(both.get("varB").getValue()).isEqualTo("\"b\"");
    assertThat(both.get("varB").isTruncated()).isFalse();
    assertThat(variablesByName(tasks.get(instanceWithVarAKey))).containsOnlyKeys("varA");
    assertThat(tasks.get(instanceWithNoVariablesKey).getVariables()).isEmpty();
  }

  @Test
  void shouldReturnInnermostValueOfSelectedVariables() {
    // when
    final var task =
        searchSelectedVariablesTasks(r -> r.includeVariables("orderId", "region"))
            .get(instanceWithBothVariablesKey);

    // then the task-local orderId wins over the process one, and region is found on the
    // enclosing subprocess
    final var variables = variablesByName(task);
    assertThat(variables).containsOnlyKeys("orderId", "region");
    assertThat(variables.get("orderId").getValue()).isEqualTo("\"local\"");
    assertThat(variables.get("orderId").isTruncated()).isFalse();
    assertThat(variables.get("orderId").getScopeKey()).isEqualTo(task.getElementInstanceKey());
    assertThat(variables.get("region").getValue()).isEqualTo("\"EMEA\"");
    assertThat(variables.get("region").isTruncated()).isFalse();
    assertThat(variables.get("region").getScopeKey())
        .isNotIn(task.getProcessInstanceKey(), task.getElementInstanceKey());
  }

  @Test
  void shouldReturnPreviewOfLargeSelectedVariable() {
    // when
    final var note =
        variablesByName(
                searchSelectedVariablesTasks(r -> r.includeVariables("note"))
                    .get(instanceWithBothVariablesKey))
            .get("note");

    // then the search returns the start of the value as a preview, never the full value. The
    // preview is 4,000 characters on Oracle and 8,191 on every other store.
    final var fullValue = "\"" + ONE_MB_NOTE + "\"";
    assertThat(note.isTruncated()).isTrue();
    assertThat(note.getValue())
        .hasSizeBetween(4_000, 8_191)
        .startsWith("\"" + ONE_MB_NOTE_START)
        .doesNotContain(ONE_MB_NOTE_END);
    assertThat(fullValue).startsWith(note.getValue());

    // and get variable returns the full value
    final var fetched = camundaClient.newVariableGetRequest(note.getVariableKey()).send().join();
    assertThat(fetched.isTruncated()).isFalse();
    assertThat(fetched.getValue()).isEqualTo(fullValue);
  }

  @Test
  void shouldReturnNoVariablesWithoutIncludeVariables() {
    // when
    final var tasks = searchSelectedVariablesTasks(r -> {});

    // then
    assertThat(tasks)
        .hasSize(3)
        .allSatisfy((key, task) -> assertThat(task.getVariables()).isEmpty());
  }

  @Test
  void shouldReturnNoVariablesWithEmptyIncludeVariables() {
    // when
    final var tasks = searchSelectedVariablesTasks(UserTaskSearchRequest::includeVariables);

    // then
    assertThat(tasks)
        .hasSize(3)
        .allSatisfy((key, task) -> assertThat(task.getVariables()).isEmpty());
  }

  @Test
  void shouldRejectSearchAboveIncludeVariablesLimits() {
    // when
    final var problemException =
        assertThatExceptionOfType(ProblemException.class)
            .isThrownBy(
                () ->
                    camundaClient
                        .newUserTaskSearchRequest()
                        .includeVariables(
                            "v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11")
                        .page(p -> p.limit(101))
                        .send()
                        .join())
            .actual();

    // then both limits are reported in one problem detail
    assertThat(problemException.code()).isEqualTo(400);
    assertThat(problemException.details().getTitle()).isEqualTo("INVALID_ARGUMENT");
    assertThat(problemException.details().getDetail())
        .contains("includeVariables names 11 variables, but at most 10 are allowed")
        .contains("page.limit is 101, but at most 100 are allowed when includeVariables is set");
  }

  @Test
  void shouldReturn404ForNotFoundUserTaskKey() {
    // when
    final long userTaskKey = new Random().nextLong();
    final var problemException =
        assertThatExceptionOfType(ProblemException.class)
            .isThrownBy(() -> camundaClient.newUserTaskGetRequest(userTaskKey).send().join())
            .actual();
    // then
    assertThat(problemException.code()).isEqualTo(404);
    assertThat(problemException.details().getDetail())
        .contains("User Task with key '%d' not found".formatted(userTaskKey));
  }

  @Test
  void shouldReturnEmptyCollectionsNotNullForUserTaskWithoutCandidates() {
    // given - find a task without candidate groups or users (process "simple.bpmn" has no
    // candidates)
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process"))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(2);
    assertThat(result.items())
        .allSatisfy(
            task -> {
              assertThat(task.getBpmnProcessId()).isEqualTo("process");
              assertThat(task.getCandidateGroups()).isEmpty();
              assertThat(task.getCandidateUsers()).isEmpty();
              assertThat(task.getCustomHeaders()).isEmpty();
              assertThat(task.getTags()).isEmpty();
            });
  }

  @Test
  void shouldReturnEmptyCollectionsNotNullWhenGettingUserTaskByKey() {
    // given - get task by key (process "simple.bpmn" has no candidates)
    final var searchResult =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process"))
            .send()
            .join();
    assertThat(searchResult.items()).hasSize(2);
    final var taskKey = searchResult.items().getFirst().getUserTaskKey();

    // when
    final var result = camundaClient.newUserTaskGetRequest(taskKey).send().join();

    // then
    assertThat(result.getUserTaskKey()).isEqualTo(taskKey);
    assertThat(result.getCandidateGroups()).isEmpty();
    assertThat(result.getCandidateUsers()).isEmpty();
    assertThat(result.getCustomHeaders()).isEmpty();
    assertThat(result.getTags()).isEmpty();
  }

  @Test
  void shouldReturnNullForOptionalTextFields() {
    // given - find a task without assignee, formKey, externalFormReference
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process").state(UserTaskState.CREATED))
            .send()
            .join();

    // then - assert optional text fields are null (not empty string)
    assertThat(result.items()).hasSize(1);
    final var task = result.items().getFirst();
    assertThat(task.getAssignee()).isNull();
    assertThat(task.getFormKey()).isNull();
    assertThat(task.getExternalFormReference()).isNull();
  }

  @Test
  void shouldReturnNullOrDefaultForOptionalDateFields() {
    // given
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId("process").state(UserTaskState.CREATED))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            task -> {
              assertThat(task.getCompletionDate()).isNull();
              assertThat(task.getDueDate()).isEqualTo(defaultProcessTaskDate);
              assertThat(task.getFollowUpDate()).isEqualTo(defaultProcessTaskDate);
            });
  }

  @Test
  void shouldReturnFormByUserTaskKey() {
    // when
    final var userTaskList = camundaClient.newUserTaskSearchRequest().send().join();

    // filter userTask form the list when form is not null
    final var userTaskKeyWithForm =
        userTaskList.items().stream().filter(item -> item.getFormKey() != null).findFirst().get();

    final var result =
        camundaClient.newUserTaskGetFormRequest(userTaskKeyWithForm.getUserTaskKey()).send().join();

    // assert that the form key is the same as the form key of the user task
    assertThat(result.getFormKey()).isEqualTo(userTaskKeyWithForm.getFormKey());
  }

  @Test
  void shouldReturnNotFoundByUserTaskKeyWithNoForm() {
    // when
    final var userTaskList = camundaClient.newUserTaskSearchRequest().send().join();

    // filter userTask form the list when form is not null
    final var userTaskKeyWithNoForm =
        userTaskList.items().stream().filter(item -> item.getFormKey() == null).findFirst().get();

    final var result =
        camundaClient
            .newUserTaskGetFormRequest(userTaskKeyWithNoForm.getUserTaskKey())
            .send()
            .join();
    // then
    assertThat(result).hasAllNullFieldsOrProperties();
  }

  @Test
  void shouldFilterByElementInstanceKey() {
    // when
    final var userTaskList = camundaClient.newUserTaskSearchRequest().send().join();

    final var userTaskElementInstanceKey =
        userTaskList.items().stream().findFirst().get().getElementInstanceKey();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.elementInstanceKey(userTaskElementInstanceKey))
            .send()
            .join();
    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getElementInstanceKey())
        .isEqualTo(userTaskElementInstanceKey);
  }

  @Test
  void shouldReturnUserTaskVariablesWithSubProcessVariables() {
    // when
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .sort(s -> s.name().asc())
            .send()
            .join();
    // then
    assertThat(result.items()).hasSize(4);
    assertThat(result.items().get(0).getName()).isEqualTo(LARGE_VAR_NAME);
    assertThat(result.items().get(1).getName()).isEqualTo("localVariable");
    assertThat(result.items().get(2).getName()).isEqualTo("processVariable");
    assertThat(result.items().get(3).getName()).isEqualTo("subProcessVariable");
  }

  @Test
  void shouldReturnUserTaskVariablesFilteredByNameEq() {
    // when
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .filter(f -> f.name(b -> b.eq("localVariable")))
            .send()
            .join();
    // then
    assertThat(result.items()).hasSize(1);
    assertThat(result.items().getFirst().getName()).isEqualTo("localVariable");
  }

  @Test
  void shouldReturnUserTaskVariablesFilteredByNameLike() {
    // When
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .filter(f -> f.name(b -> b.like("*rocess*")))
            .send()
            .join();

    // Then
    assertThat(result.items()).hasSize(2);
    assertThat(result.items().stream().map(Variable::getName))
        .containsExactlyInAnyOrder("processVariable", "subProcessVariable");
  }

  @Test
  void shouldReturnUserTaskVariablesFilteredByIn() {
    // When
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .filter(f -> f.name(b -> b.in(List.of("processVariable", "subProcessVariable"))))
            .send()
            .join();

    // Then
    assertThat(result.items()).hasSize(2);
    assertThat(result.items().stream().map(Variable::getName))
        .containsExactlyInAnyOrder("processVariable", "subProcessVariable");
  }

  @Test
  void shouldReturnLargeUserTaskVariableUntruncated() {
    // when
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .filter(f -> f.name(LARGE_VAR_NAME))
            .withFullValues()
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    final var resultVar = result.items().getFirst();
    assertThat(resultVar.getName()).isEqualTo(LARGE_VAR_NAME);
    assertThat(resultVar.isTruncated()).isFalse();
    assertThat(resultVar.getValue()).isEqualTo("\"" + LARGE_VALUE + "\"");
  }

  @Test
  void shouldReturnLargeUserTaskVariableTruncated() {
    // when
    final var result =
        camundaClient
            .newUserTaskVariableSearchRequest(userTaskSubprocessKey)
            .filter(f -> f.name(LARGE_VAR_NAME))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(1);
    final var resultVar = result.items().getFirst();
    assertThat(resultVar.getName()).isEqualTo(LARGE_VAR_NAME);
    assertThat(resultVar.isTruncated()).isTrue();
    assertThat(resultVar.getValue()).hasSizeLessThan(DEFAULT_VARIABLE_SIZE_THRESHOLD + 1);
  }

  @Test
  void shouldReturnEffectiveVariablesDeduplicatedByScope() {
    // given - the process has sharedVar at both process and subprocess scope
    // when - effective-variables endpoint should deduplicate, keeping innermost scope
    final var result =
        camundaClient
            .newUserTaskEffectiveVariableSearchRequest(userTaskOverlapKey)
            .sort(s -> s.name().asc())
            .send()
            .join();

    // then - 3 effective variables (sharedVar appears once with subprocess value)
    assertThat(result.items()).hasSize(3);
    assertThat(result.items().stream().map(Variable::getName))
        .containsExactly("processOnly", "sharedVar", "subOnly");
    // sharedVar should have the subprocess (innermost) value, not the process value
    final var sharedVar =
        result.items().stream().filter(v -> v.getName().equals("sharedVar")).findFirst().get();
    assertThat(sharedVar.getValue()).isEqualTo("\"subprocess\"");
  }

  @Test
  void shouldReturnUserTaskByCreationDateExists() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.exists(true)))
            .send()
            .join();

    // then
    assertThat(result.items()).hasSize(20);
  }

  @Test
  void shouldReturnUserTaskByCreationDateIn() {
    // given two user tasks and their exact creation dates
    final var userTasks =
        camundaClient
            .newUserTaskSearchRequest()
            .sort(s -> s.creationDate().asc())
            .page(p -> p.limit(2))
            .send()
            .join()
            .items();
    assertThat(userTasks).hasSize(2);
    final var creationDates = userTasks.stream().map(UserTask::getCreationDate).toList();

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.in(creationDates)))
            .send()
            .join();

    // then only user tasks created at one of those instants are returned
    assertThat(result.items())
        .extracting(UserTask::getUserTaskKey)
        .contains(userTasks.get(0).getUserTaskKey(), userTasks.get(1).getUserTaskKey());
    assertThat(result.items())
        .extracting(UserTask::getCreationDate)
        .allSatisfy(date -> assertThat(creationDates).contains(date));
  }

  @Test
  void shouldReturnUserTaskByCreationDateGt() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();

    final var userTaskCreationDateExample =
        userTaskList.items().stream().findFirst().get().getCreationDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.gt(userTaskCreationDateExample.minusSeconds(1))))
            .send()
            .join();

    // then all items the creation Date is greater than userTaskCreationDateExample - 1 second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var creationDate = item.getCreationDate();
              assertThat(creationDate).isAfter(userTaskCreationDateExample.minusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCreationDateLt() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();

    final var userTaskCreationDateExample =
        userTaskList.items().stream().findFirst().get().getCreationDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.lt(userTaskCreationDateExample.plusSeconds(1))))
            .send()
            .join();

    // then all items the creation Date is less than userTaskCreationDateExample + 1 second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var creationDate = item.getCreationDate();
              assertThat(creationDate).isBefore(userTaskCreationDateExample.plusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCreationDateGte() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();

    final var userTaskCreationDateExample =
        userTaskList.items().stream().findFirst().get().getCreationDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.gte(userTaskCreationDateExample.minusSeconds(1))))
            .send()
            .join();

    // then all items the creation Date is greater than or equal to userTaskCreationDateExample - 1
    // second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var creationDate = item.getCreationDate();
              assertThat(creationDate)
                  .isAfterOrEqualTo(userTaskCreationDateExample.minusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCreationDateLte() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();

    final var userTaskCreationDateExample =
        userTaskList.items().stream().findFirst().get().getCreationDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.lte(userTaskCreationDateExample.plusSeconds(1))))
            .send()
            .join();

    // then all items the creation Date is less than or equal to userTaskCreationDateExample + 1
    // second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var creationDate = item.getCreationDate();
              assertThat(creationDate)
                  .isBeforeOrEqualTo(userTaskCreationDateExample.plusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCreationDateEq() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();

    final var userTaskCreationDateExample =
        userTaskList.items().stream().findFirst().get().getCreationDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.creationDate(b -> b.eq(userTaskCreationDateExample)))
            .send()
            .join();

    // then all items have the exact creation Date
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var creationDate = item.getCreationDate();
              assertThat(creationDate).isEqualTo(userTaskCreationDateExample);
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGte() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f -> f.completionDate(b -> b.gte(userTaskCompletionDateExample.minusSeconds(1))))
            .send()
            .join();

    // then all items the completion Date is greater than or equal to userTaskCompletionDateExample
    // - 1 second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate)
                  .isAfterOrEqualTo(userTaskCompletionDateExample.minusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateLte() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.lte(userTaskCompletionDateExample.plusSeconds(1))))
            .send()
            .join();

    // then all items the completion Date is less than or equal to userTaskCompletionDateExample + 1
    // second
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate)
                  .isBeforeOrEqualTo(userTaskCompletionDateExample.plusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGteLte() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.completionDate(
                        b ->
                            b.gte(userTaskCompletionDateExample.minusDays(1))
                                .lte(userTaskCompletionDateExample.plusDays(1))))
            .send()
            .join();

    // then all items have the completion Date within the range
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate)
                  .isBetween(
                      userTaskCompletionDateExample.minusDays(1),
                      userTaskCompletionDateExample.plusDays(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGtLt() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.completionDate(
                        b ->
                            b.gt(userTaskCompletionDateExample.minusDays(1))
                                .lt(userTaskCompletionDateExample.plusDays(1))))
            .send()
            .join();

    // then all items have the completion Date strictly within the range (exclusive)
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate)
                  .isAfter(userTaskCompletionDateExample.minusDays(1))
                  .isBefore(userTaskCompletionDateExample.plusDays(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateExists() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.exists(true)))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              assertThat(item.getState()).isEqualTo(UserTaskState.COMPLETED);
              assertThat(item.getCompletionDate()).isNotNull();
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateNotExists() {
    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.exists(false)))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result.items().forEach(item -> assertThat(item.getCompletionDate()).isNull());
  }

  @Test
  void shouldReturnUserTaskByCompletionDateEq() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.eq(userTaskCompletionDateExample)))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate).isEqualTo(userTaskCompletionDateExample);
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGt() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.gt(userTaskCompletionDateExample.minusSeconds(1))))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate).isAfter(userTaskCompletionDateExample.minusSeconds(1));
            });
  }

  @Test
  void shouldReturnUserTaskByCompletionDateLt() {
    // when
    final var userTaskListComplete =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.state(UserTaskState.COMPLETED))
            .page(p -> p.limit(1))
            .send()
            .join();

    final var userTaskCompletionDateExample =
        userTaskListComplete.items().stream().findFirst().get().getCompletionDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.completionDate(b -> b.lt(userTaskCompletionDateExample.plusSeconds(1))))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var completionDate = item.getCompletionDate();
              assertThat(completionDate).isBefore(userTaskCompletionDateExample.plusSeconds(1));
            });
  }

  @Test
  void shouldSearchByFromWithLimit() {
    // when
    final var resultAll = camundaClient.newUserTaskSearchRequest().send().join();
    final var thirdKey = resultAll.items().get(2).getUserTaskKey();

    final var resultSearchFrom =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(2).from(2)).send().join();

    // then
    assertThat(resultSearchFrom.items()).hasSize(2);
    assertThat(resultSearchFrom.items().stream().findFirst().get().getUserTaskKey())
        .isEqualTo(thirdKey);
  }

  @Test
  void shouldRetrieveTaskByDueDateRange() {
    // when
    final var now = OffsetDateTime.now(ZoneId.of("UTC"));
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.dueDate(b -> b.gt(now.minusDays(2)).lt(now.plusDays(2))))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var dueDate = item.getDueDate();
              assertThat(dueDate).isAfter(now.minusDays(2)).isBefore(now.plusDays(2));
            });
  }

  @Test
  void shouldRetrieveTaskByDueDateEquals() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();
    final var dueDateExample = userTaskList.items().getFirst().getDueDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.dueDate(b -> b.eq(dueDateExample)))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var dueDate = item.getDueDate();
              assertThat(dueDate).isEqualTo(dueDateExample);
            });
  }

  @Test
  void shouldRetrieveTaskByFollowUpDateEquals() {
    // when
    final var userTaskList =
        camundaClient.newUserTaskSearchRequest().page(p -> p.limit(1)).send().join();
    final var followUpDateExample = userTaskList.items().get(0).getFollowUpDate();

    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.followUpDate(b -> b.eq(followUpDateExample)))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var followUpDate = item.getFollowUpDate();
              assertThat(followUpDate).isEqualTo(followUpDateExample);
            });
  }

  @Test
  void shouldRetrieveTaskByFollowUpDateRange() {
    // when
    final var now = OffsetDateTime.now(ZoneId.of("UTC"));
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.followUpDate(b -> b.gte(now.minusDays(5)).lte(now.plusDays(5))))
            .send()
            .join();

    // then
    assertThat(result.items()).isNotEmpty();
    result
        .items()
        .forEach(
            item -> {
              final var followUpDate = item.getFollowUpDate();
              assertThat(followUpDate)
                  .isAfterOrEqualTo(now.minusDays(5))
                  .isBeforeOrEqualTo(now.plusDays(5));
            });
  }

  private static OffsetDateTime deployProcess(
      final String processId,
      final String resourceName,
      final String userTaskName,
      final String candidateGroup,
      final String candidateUser) {
    return deployProcess(
        processId, resourceName, userTaskName, candidateGroup, candidateUser, t -> t);
  }

  private static OffsetDateTime deployProcess(
      final String processId,
      final String resourceName,
      final String userTaskName,
      final String candidateGroup,
      final String candidateUser,
      final UnaryOperator<UserTaskBuilder> userTaskCustomizer) {
    final DateTimeFormatter dateFormat =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
    final ZoneId utcZoneId = ZoneId.of("UTC");

    final LocalDateTime now = LocalDateTime.now(utcZoneId);
    final LocalDateTime dayBefore = now.minusDays(1);
    final String taskDate = dayBefore.format(dateFormat);

    camundaClient
        .newDeployResourceCommand()
        .addProcessModel(
            userTaskCustomizer
                .apply(
                    Bpmn.createExecutableProcess(processId)
                        .startEvent()
                        .userTask(userTaskName)
                        .zeebeUserTask()
                        .zeebeDueDate(taskDate)
                        .zeebeFollowUpDate(taskDate)
                        .zeebeCandidateGroups(candidateGroup)
                        .zeebeCandidateUsers(candidateUser))
                .endEvent()
                .done(),
            resourceName)
        .send()
        .join();

    return OffsetDateTime.parse(taskDate);
  }

  private static OffsetDateTime deployProcess(
      final String processId,
      final String resourceName,
      final String userTaskName,
      final String candidateGroup,
      final String candidateUser,
      final String priority) {
    final DateTimeFormatter dateFormat =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
    final ZoneId utcZoneId = ZoneId.of("UTC");

    final LocalDateTime now = LocalDateTime.now(utcZoneId);
    final LocalDateTime dayBefore = now.minusDays(1);
    final String taskDate = dayBefore.format(dateFormat);

    camundaClient
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(userTaskName)
                .zeebeTaskPriority(priority)
                .zeebeUserTask()
                .zeebeDueDate(taskDate)
                .zeebeFollowUpDate(taskDate)
                .zeebeCandidateGroups(candidateGroup)
                .zeebeCandidateUsers(candidateUser)
                .endEvent()
                .done(),
            resourceName)
        .send()
        .join();

    return OffsetDateTime.parse(taskDate);
  }

  private static void deployProcessFromResourcePath(
      final String resource, final String resourceName) {
    final InputStream process = UserTaskSearchIT.class.getResourceAsStream(resource);
    deployProcessAndWaitForIt(camundaClient, Bpmn.readModelFromStream(process), resourceName);
  }

  private static void startDisplayNameInstances() {
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess("displayNameProcess")
            .startEvent()
            .userTask("displayNameTask")
            // capitalised, so case-sensitive and case-insensitive collations sort it the same way
            .name("Display name task")
            .zeebeUserTask()
            .zeebeDisplayNameExpression("label")
            .endEvent()
            .done(),
        "display_name_process.bpmn");
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess("failingDisplayNameProcess")
            .startEvent()
            .userTask("failingDisplayNameTask")
            .name("Failing display name task")
            .zeebeUserTask()
            .zeebeDisplayNameExpression("unknownFunction()")
            .endEvent()
            .done(),
        "failing_display_name_process.bpmn");

    failedDisplayNameProcessInstanceKeys =
        List.of(
            // missing variable
            startProcessInstance(camundaClient, "displayNameProcess").getProcessInstanceKey(),
            // not a string
            startProcessInstance(camundaClient, "displayNameProcess", Map.of("label", 12))
                .getProcessInstanceKey(),
            startProcessInstance(
                    camundaClient, "displayNameProcess", Map.of("label", List.of(1, 2)))
                .getProcessInstanceKey(),
            // FEEL error at evaluation time
            startProcessInstance(camundaClient, "failingDisplayNameProcess")
                .getProcessInstanceKey());
    longDisplayNameProcessInstanceKey =
        startProcessInstance(
                camundaClient, "displayNameProcess", Map.of("label", LONG_DISPLAY_NAME))
            .getProcessInstanceKey();
    startProcessInstance(camundaClient, "displayNameProcess", Map.of("label", SORT_DISPLAY_NAME_B));
    startProcessInstance(camundaClient, "displayNameProcess", Map.of("label", SORT_DISPLAY_NAME_A));
  }

  private static void startSelectedVariablesInstances() {
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(SELECTED_VARIABLES_PROCESS_ID)
            .startEvent()
            .subProcess(
                "selectedVariablesSubProcess",
                subProcess ->
                    subProcess
                        .zeebeInputExpression("\"EMEA\"", "region")
                        .embeddedSubProcess()
                        .startEvent()
                        .userTask("selectedVariablesTask")
                        // capitalised, so case-sensitive and case-insensitive collations sort it
                        // the same way
                        .name("Selected variables task")
                        .zeebeUserTask()
                        // shadows the process variable orderId
                        .zeebeInputExpression("\"local\"", "orderId")
                        .endEvent())
            .endEvent()
            .done(),
        "selected_variables_process.bpmn");

    instanceWithBothVariablesKey =
        startProcessInstance(
                camundaClient,
                SELECTED_VARIABLES_PROCESS_ID,
                Map.of("varA", "a", "varB", "b", "orderId", "process", "note", ONE_MB_NOTE))
            .getProcessInstanceKey();
    instanceWithVarAKey =
        startProcessInstance(camundaClient, SELECTED_VARIABLES_PROCESS_ID, Map.of("varA", "a"))
            .getProcessInstanceKey();
    instanceWithNoVariablesKey =
        startProcessInstance(camundaClient, SELECTED_VARIABLES_PROCESS_ID).getProcessInstanceKey();
  }

  private static void waitForSelectedVariablesBeingExported() {
    // the task-local orderId and the subprocess region can become searchable after the task
    Awaitility.await("should export the variables of the selected variables process")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var tasks =
                  searchSelectedVariablesTasks(
                      r -> r.includeVariables("varA", "varB", "orderId", "region", "note"));
              assertThat(variablesByName(tasks.get(instanceWithBothVariablesKey)))
                  .containsOnlyKeys("varA", "varB", "orderId", "region", "note");
              assertThat(variablesByName(tasks.get(instanceWithVarAKey)))
                  .containsOnlyKeys("varA", "orderId", "region");
              assertThat(variablesByName(tasks.get(instanceWithNoVariablesKey)))
                  .containsOnlyKeys("orderId", "region");
              tasks
                  .values()
                  .forEach(
                      task ->
                          assertThat(variablesByName(task).get("orderId").getValue())
                              .isEqualTo("\"local\""));
            });
  }

  /** The user tasks of the selected variables process, by process instance key. */
  private static Map<Long, UserTask> searchSelectedVariablesTasks(
      final Consumer<UserTaskSearchRequest> request) {
    final var search =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(f -> f.bpmnProcessId(SELECTED_VARIABLES_PROCESS_ID));
    request.accept(search);
    return search.send().join().items().stream()
        .collect(Collectors.toMap(UserTask::getProcessInstanceKey, task -> task));
  }

  private static Map<String, Variable> variablesByName(final UserTask task) {
    return task.getVariables().stream()
        .collect(Collectors.toMap(Variable::getName, variable -> variable));
  }

  private static void waitForTasksBeingExported() {
    Awaitility.await("should receive data from ES")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions() // Ignore exceptions and continue retrying
        .untilAsserted(
            () -> {
              final var result = camundaClient.newUserTaskSearchRequest().send().join();
              assertThat(result.items()).hasSize(20);
              userTaskKeyTaskAssigned = result.items().getFirst().getUserTaskKey();
            });

    camundaClient
        .newAssignUserTaskCommand(userTaskKeyTaskAssigned)
        .assignee("demo")
        .action("assignee")
        .send()
        .join();

    camundaClient.newCompleteUserTaskCommand(userTaskKeyTaskAssigned).send().join();

    Awaitility.await("should export Assigned task and Completed to ElasticSearch")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions() // Ignore exceptions and continue retrying
        .untilAsserted(
            () -> {
              final var result =
                  camundaClient
                      .newUserTaskSearchRequest()
                      .filter(f -> f.assignee("demo"))
                      .send()
                      .join();
              assertThat(result.items()).hasSize(1);
              final var resultComplete =
                  camundaClient
                      .newUserTaskSearchRequest()
                      .filter(f -> f.state(UserTaskState.COMPLETED))
                      .send()
                      .join();
              assertThat(resultComplete.items()).hasSize(1);
            });
  }

  @Test
  public void shouldRetrieveTasksByOrFilter() {
    // given - two element ids identifying disjoint subsets of tasks
    final long element2Count = countUserTasks(f -> f.elementId("test-2"));
    final long element3Count = countUserTasks(f -> f.elementId("test-3"));

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.orFilters(
                        List.of(sub -> sub.elementId("test-2"), sub -> sub.elementId("test-3"))))
            .send()
            .join();

    // then - the union equals the sum of the two disjoint subsets
    assertThat(result.page().totalItems()).isPositive().isEqualTo(element2Count + element3Count);
    assertThat(result.items())
        .allMatch(ut -> "test-2".equals(ut.getElementId()) || "test-3".equals(ut.getElementId()));
  }

  @Test
  public void shouldCombineTopLevelFilterAndOrFilterWithAnd() {
    // given
    final long element2Count = countUserTasks(f -> f.elementId("test-2"));

    // when - the top-level element id excludes one of the two $or alternatives
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.elementId("test-2")
                        .orFilters(
                            List.of(
                                sub -> sub.elementId("test-2"), sub -> sub.elementId("test-3"))))
            .send()
            .join();

    // then
    assertThat(result.page().totalItems()).isEqualTo(element2Count);
    assertThat(result.items()).isNotEmpty().allMatch(ut -> "test-2".equals(ut.getElementId()));
  }

  @Test
  public void shouldRetrieveTasksByOrFilterOnLocalVariables() {
    // given - no single task carries both variables, see
    // shouldNotRetrieveTaskIfNotAllLocalVariablesMatch
    final long task02Count = countUserTasks(f -> f.localVariables(Map.of("task02", "1")));
    final long task01Count = countUserTasks(f -> f.localVariables(Map.of("task01", "\"test\"")));

    // when
    final var result =
        camundaClient
            .newUserTaskSearchRequest()
            .filter(
                f ->
                    f.orFilters(
                        List.of(
                            sub -> sub.localVariables(Map.of("task02", "1")),
                            sub -> sub.localVariables(Map.of("task01", "\"test\"")))))
            .send()
            .join();

    // then
    assertThat(task02Count).isPositive();
    assertThat(task01Count).isPositive();
    assertThat(result.page().totalItems()).isEqualTo(task02Count + task01Count);
  }

  private static long processInstanceKeyOfProcess2() {
    return camundaClient
        .newUserTaskSearchRequest()
        .filter(f -> f.bpmnProcessId("process-2"))
        .send()
        .join()
        .items()
        .getFirst()
        .getProcessInstanceKey();
  }

  private static long countUserTasks(final Consumer<UserTaskFilter> filter) {
    return camundaClient
        .newUserTaskSearchRequest()
        .filter(filter)
        .send()
        .join()
        .page()
        .totalItems();
  }

  /**
   * TODO: RDBMS returns the date as ISO String, there are ongoing discussion in which format the
   * sort value should be returned for dates.
   * https://camunda.slack.com/archives/C06UKS51QV9/p1738838925251429
   */
  private static String convertDateIfNeeded(final String millisOrIsoDate) {
    if (millisOrIsoDate.contains("T")) {
      return Long.toString(OffsetDateTime.parse(millisOrIsoDate).toInstant().toEpochMilli());
    } else {
      return millisOrIsoDate;
    }
  }
}

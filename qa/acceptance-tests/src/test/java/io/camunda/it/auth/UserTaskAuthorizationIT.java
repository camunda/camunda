/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth;

import static io.camunda.client.api.search.enums.PermissionType.*;
import static io.camunda.client.api.search.enums.ResourceType.AUTHORIZATION;
import static io.camunda.client.api.search.enums.ResourceType.PROCESS_DEFINITION;
import static io.camunda.client.api.search.enums.ResourceType.RESOURCE;
import static io.camunda.client.api.search.enums.ResourceType.USER_TASK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatExceptionOfType;
import static org.assertj.core.api.AssertionsForClassTypes.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ResourceType;
import io.camunda.client.api.search.response.Authorization;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.GroupDefinition;
import io.camunda.qa.util.auth.Membership;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestGroup;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

@MultiDbTest
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "AWS_OS")
class UserTaskAuthorizationIT {
  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withBasicAuth().withAuthorizationsEnabled();

  private static final String PROCESS_ID_1 = "bpmProcessVariable";
  private static final String PROCESS_ID_2 = "processWithForm";
  private static final String ADMIN = "admin";
  private static final String USER_WITHOUT_PERMISSIONS = "userWithoutPermissions";
  private static final String USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1 =
      "userWithProcessDefReadUserTaskProcess1";
  private static final String USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_2 =
      "userWithProcessDefReadUserTaskProcess2";
  private static final String USER_WITH_USER_TASK_READ_WILDCARD = "userWithUserTaskReadWildcard";
  private static final String USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK =
      "userWithUserTaskReadProcessId1FirstTask";
  private static final String USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY = "userAssignee";
  private static final String USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY =
      "userCandidateUser";
  private static final String USER_WITH_USER_TASK_READ_BY_CANDIDATE_GROUP_PROPERTY =
      "userCandidateGroup";
  private static final String GROUP_CANDIDATE_GROUP = "candidateGroup";

  // Task keys captured during setup for reuse in tests
  private static long processId1FirstTaskKey;
  private static long processId1SecondTaskKey;
  private static long processId2TaskKey;

  @UserDefinition
  private static final TestUser ADMIN_USER =
      new TestUser(
          ADMIN,
          "password",
          List.of(
              Permissions.withWildcard(AUTHORIZATION, CREATE),
              Permissions.withWildcard(AUTHORIZATION, READ),
              Permissions.withWildcard(RESOURCE, CREATE),
              Permissions.withWildcard(PROCESS_DEFINITION, CREATE_PROCESS_INSTANCE),
              Permissions.withWildcard(PROCESS_DEFINITION, READ_PROCESS_DEFINITION),
              Permissions.withWildcard(PROCESS_DEFINITION, READ_PROCESS_INSTANCE),
              Permissions.withWildcard(PROCESS_DEFINITION, READ_USER_TASK)));

  @UserDefinition
  private static final TestUser USER_WITHOUT_PERMISSIONS_USER =
      new TestUser(USER_WITHOUT_PERMISSIONS, "password", List.of());

  @UserDefinition
  private static final TestUser USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1_USER =
      new TestUser(
          USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1,
          "password",
          List.of(Permissions.withResourceId(PROCESS_DEFINITION, READ_USER_TASK, PROCESS_ID_1)));

  @UserDefinition
  private static final TestUser USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_2_USER =
      new TestUser(
          USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_2,
          "password",
          List.of(Permissions.withResourceId(PROCESS_DEFINITION, READ_USER_TASK, PROCESS_ID_2)));

  @UserDefinition
  private static final TestUser USER_WITH_USER_TASK_READ_WILDCARD_USER =
      new TestUser(
          USER_WITH_USER_TASK_READ_WILDCARD,
          "password",
          List.of(Permissions.withWildcard(USER_TASK, READ)));

  @UserDefinition
  private static final TestUser USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK_USER =
      new TestUser(
          USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK,
          "password",
          List.of()); // Empty permissions - will be added dynamically in @BeforeAll

  @UserDefinition
  private static final TestUser USER_WITH_ASSIGNEE_PROPERTY_USER =
      new TestUser(
          USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY,
          "password",
          List.of(Permissions.withPropertyName(USER_TASK, READ, "assignee")));

  @UserDefinition
  private static final TestUser USER_WITH_CANDIDATE_USER_PROPERTY_USER =
      new TestUser(
          USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY,
          "password",
          List.of(Permissions.withPropertyName(USER_TASK, READ, "candidateUsers")));

  @UserDefinition
  private static final TestUser USER_WITH_CANDIDATE_GROUP_PROPERTY_USER =
      new TestUser(
          USER_WITH_USER_TASK_READ_BY_CANDIDATE_GROUP_PROPERTY,
          "password",
          List.of(Permissions.withPropertyName(USER_TASK, READ, "candidateGroups")));

  @GroupDefinition
  private static final TestGroup CANDIDATE_GROUP =
      TestGroup.withoutPermissions(
          GROUP_CANDIDATE_GROUP,
          GROUP_CANDIDATE_GROUP,
          List.of(
              new Membership(
                  USER_WITH_USER_TASK_READ_BY_CANDIDATE_GROUP_PROPERTY, EntityType.USER)));

  @BeforeAll
  static void setUp(@Authenticated(ADMIN) final CamundaClient adminClient) {
    deployResource(adminClient, "process/bpm_variable_test.bpmn");
    deployResource(adminClient, "form/form.form");
    deployResource(adminClient, "process/process_with_form.bpmn");

    startProcessInstance(adminClient, PROCESS_ID_1);
    startProcessInstance(adminClient, PROCESS_ID_2, Map.of("orderNumber", "A12"));

    waitForProcessAndTasksBeingExported(adminClient);

    // Capture task keys for reuse in tests
    final var process1Tasks = getUserTaskKeys(adminClient, PROCESS_ID_1).toList();
    assertThat(process1Tasks).hasSize(2);
    processId1FirstTaskKey = process1Tasks.getFirst();
    processId1SecondTaskKey = process1Tasks.getLast();
    processId2TaskKey = getUserTaskKey(adminClient, PROCESS_ID_2);

    // Add USER_TASK[READ] permission for specific task key at runtime
    createAuthorizationAndWait(
        adminClient,
        USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK,
        USER_TASK,
        READ,
        String.valueOf(processId1FirstTaskKey));
  }

  @Test
  public void searchShouldReturnAuthorizedUserTasks(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then return only user tasks from process with id PROCESS_ID_1
    assertThat(result.items()).hasSize(2);
    assertThat(result.items().getFirst().getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
    assertThat(result.items().getLast().getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
  }

  @Test
  void getByKeyShouldReturnAuthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId1FirstTaskKey).send().join();
    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
  }

  @Test
  void getByKeyShouldReturnForbiddenForUnauthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when
    final ThrowingCallable executeGet =
        () -> camundaClient.newUserTaskGetRequest(processId2TaskKey).send().join();
    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeGet).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void lookupShouldReturnAuthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newLookupUserTaskCommand(processId1FirstTaskKey).send().join();

    // then
    assertThat(result.getUserTaskKey()).isEqualTo(processId1FirstTaskKey);
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
    assertThat(result.getVariablesAsMap()).isNotEmpty();
  }

  @Test
  void lookupShouldReturnForbiddenWithoutPermissions(
      @Authenticated(USER_WITHOUT_PERMISSIONS) final CamundaClient camundaClient) {
    // when
    final ThrowingCallable executeLookup =
        () -> camundaClient.newLookupUserTaskCommand(processId1FirstTaskKey).send().join();

    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeLookup).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            ("Command 'FETCH' rejected with code 'FORBIDDEN': Insufficient permissions to perform"
                    + " operation 'READ_USER_TASK' on resource 'PROCESS_DEFINITION', required"
                    + " resource identifiers are one of '[*, %s]'; and Insufficient permissions to"
                    + " perform operation 'READ' on resource 'USER_TASK', required resource"
                    + " identifiers are one of '[*, %d]'")
                .formatted(PROCESS_ID_1, processId1FirstTaskKey));
  }

  @Test
  void getUserTaskFormShouldReturnFormForAuthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_2)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetFormRequest(processId2TaskKey).send().join();
    // then
    assertThat(result).isNotNull();
    assertThat(result.getFormId()).isEqualTo("test");
  }

  @Test
  void getUserTaskFormShouldReturnForbiddenForUnauthorizedUserTask(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // given
    final var userTaskKey = getUserTaskKey(adminClient, PROCESS_ID_2);
    // when
    final ThrowingCallable executeGetForm =
        () -> camundaClient.newUserTaskGetFormRequest(userTaskKey).send().join();
    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeGetForm).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void searchUserTaskVariablesShouldReturnVariablesForAuthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when
    final var result =
        camundaClient.newUserTaskVariableSearchRequest(processId1FirstTaskKey).send().join();
    // then
    assertThat(result.items()).isNotEmpty();
  }

  @Test
  void searchUserTaskVariablesShouldReturnForbiddenForUnauthorizedUserTask(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_2)
          final CamundaClient camundaClient) {
    // when
    final ThrowingCallable executeSearchVariables =
        () -> camundaClient.newUserTaskVariableSearchRequest(processId1FirstTaskKey).send().join();
    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class)
            .isThrownBy(executeSearchVariables)
            .actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void searchShouldReturnAllUserTasksForWildcardUserTaskReadPermission(
      @Authenticated(USER_WITH_USER_TASK_READ_WILDCARD) final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return all created user tasks
    assertThat(result.items())
        .extracting(UserTask::getBpmnProcessId, UserTask::getUserTaskKey)
        .containsExactlyInAnyOrder(
            tuple(PROCESS_ID_1, processId1FirstTaskKey),
            tuple(PROCESS_ID_1, processId1SecondTaskKey),
            tuple(PROCESS_ID_2, processId2TaskKey));
  }

  @Test
  void getByKeyShouldReturnUserTaskForWildcardUserTaskReadPermission(
      @Authenticated(USER_WITH_USER_TASK_READ_WILDCARD) final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId1SecondTaskKey).send().join();
    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
  }

  @Test
  void searchShouldReturnOnlyAuthorizedUserTaskForSpecificKeyPermission(
      @Authenticated(USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK)
          final CamundaClient camundaClient) {
    // given - user has permission only for the first user task from PROCESS_ID_1

    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return only the authorized user task: 1 from PROCESS_ID_1
    assertThat(result.items())
        .extracting(UserTask::getBpmnProcessId, UserTask::getUserTaskKey)
        .containsExactly(tuple(PROCESS_ID_1, processId1FirstTaskKey));
  }

  @Test
  void getByKeyShouldReturnUserTaskForSpecificKeyPermission(
      @Authenticated(USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId1FirstTaskKey).send().join();

    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
    assertThat(result.getUserTaskKey()).isEqualTo(processId1FirstTaskKey);
  }

  @Test
  void getByKeyShouldReturnForbiddenForUnauthorizedUserTaskWithSpecificKeyPermission(
      @Authenticated(USER_WITH_USER_TASK_READ_PROCESS_1_FIRST_TASK)
          final CamundaClient camundaClient) {
    // when - try to access unauthorized task from PROCESS_ID_2
    final ThrowingCallable executeGet =
        () -> camundaClient.newUserTaskGetRequest(processId2TaskKey).send().join();

    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeGet).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void searchShouldReturnTaskForUserWithAssigneeProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return only task from PROCESS_ID_2(processWithForm) where assignee=userAssignee
    assertThat(result.items())
        .singleElement()
        .satisfies(
            task -> {
              assertThat(task.getBpmnProcessId()).isEqualTo(PROCESS_ID_2);
              assertThat(task.getAssignee())
                  .isEqualTo(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY);
            });
  }

  @Test
  void searchWithIncludeVariablesShouldReturnVariablesOnlyOfAuthorizedUserTasks(
      @Authenticated(USER_WITH_PROCESS_DEF_READ_USER_TASK_PROCESS_1)
          final CamundaClient camundaClient) {
    // when / then - orderNumber exists only on the PROCESS_ID_2 instance, which this user may not
    // read; retried because variables can become searchable after their tasks
    Awaitility.await()
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .untilAsserted(
            () -> {
              final var result =
                  camundaClient
                      .newUserTaskSearchRequest()
                      .includeVariables("process01", "task01", "task02", "orderNumber")
                      .send()
                      .join();
              assertThat(result.items())
                  .hasSize(2)
                  .allSatisfy(
                      task -> {
                        assertThat(task.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
                        assertThat(task.getVariables())
                            .extracting(Variable::getProcessInstanceKey)
                            .containsOnly(task.getProcessInstanceKey());
                      });
              final var byElement =
                  result.items().stream()
                      .collect(Collectors.toMap(UserTask::getElementId, task -> task));
              assertThat(variablesByName(byElement.get("p1")))
                  .containsOnlyKeys("process01", "task02");
              assertThat(variablesByName(byElement.get("p2")))
                  .containsOnlyKeys("process01", "task01", "task02");
            });
  }

  @Test
  void searchWithIncludeVariablesShouldReturnVariablesForUserWithAssigneeProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY)
          final CamundaClient camundaClient) {
    // when / then - the user may read only the task it is assigned to, and has no permission on
    // the process definition or instance: reading the task is enough to get its variables
    Awaitility.await()
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .untilAsserted(
            () -> {
              final var result =
                  camundaClient
                      .newUserTaskSearchRequest()
                      .includeVariables("orderNumber")
                      .send()
                      .join();
              assertThat(result.items())
                  .singleElement()
                  .satisfies(
                      task -> {
                        assertThat(task.getBpmnProcessId()).isEqualTo(PROCESS_ID_2);
                        assertThat(task.getVariables())
                            .singleElement()
                            .satisfies(
                                variable -> {
                                  assertThat(variable.getName()).isEqualTo("orderNumber");
                                  assertThat(variable.getValue()).isEqualTo("\"A12\"");
                                });
                      });
            });
  }

  @Test
  void getByKeyShouldReturnTaskForUserWithAssigneeProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId2TaskKey).send().join();

    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_2);
    assertThat(result.getAssignee()).isEqualTo(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY);
  }

  @Test
  void getByKeyShouldReturnForbiddenForUserWithAssigneePropertyAccessingUnauthorizedTask(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_ASSIGNEE_PROPERTY)
          final CamundaClient camundaClient) {
    // when - try to access task from PROCESS_ID_1 without assignee match
    final ThrowingCallable executeGet =
        () -> camundaClient.newUserTaskGetRequest(processId1FirstTaskKey).send().join();

    // then
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeGet).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void searchShouldReturnTaskForUserWithCandidateUserProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return only task from PROCESS_ID_1 where candidateUsers includes userCandidateUser
    assertThat(result.items())
        .singleElement()
        .satisfies(
            task -> {
              assertThat(task.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
              assertThat(task.getCandidateUsers())
                  .contains(USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY);
            });
  }

  @Test
  void getByKeyShouldReturnTaskForUserWithCandidateUserProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId1SecondTaskKey).send().join();

    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_1);
    assertThat(result.getCandidateUsers())
        .contains(USER_WITH_USER_TASK_READ_BY_CANDIDATE_USER_PROPERTY);
  }

  @Test
  void searchShouldReturnEmptyForUserBeingACandidateUserToTaskWithoutPermissions(
      @Authenticated(USER_WITHOUT_PERMISSIONS) final CamundaClient camundaClient) {
    // given - user is candidate user for form_process task in PROCESS_ID_2 but has no
    // USER_TASK[READ](by candidateUsers) permission

    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return empty list, being candidate user alone is insufficient without proper
    // permissions
    assertThat(result.items()).isEmpty();
  }

  @Test
  void getByKeyShouldReturnForbiddenForUserBeingACandidateUserToTaskWithoutPermissions(
      @Authenticated(USER_WITHOUT_PERMISSIONS) final CamundaClient camundaClient) {
    // given - user is candidate user for form_process task in PROCESS_ID_2 but has no
    // USER_TASK[READ](by candidateUsers) permission

    // when
    final ThrowingCallable executeGet =
        () -> camundaClient.newUserTaskGetRequest(processId2TaskKey).send().join();

    // then - return 403, being candidate user alone is insufficient without proper permissions
    final var problemException =
        assertThatExceptionOfType(ProblemException.class).isThrownBy(executeGet).actual();
    assertThat(problemException.code()).isEqualTo(403);
    assertThat(problemException.details().getDetail())
        .isEqualTo(
            "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'");
  }

  @Test
  void searchShouldReturnTaskForUserWithCandidateGroupProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_CANDIDATE_GROUP_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();

    // then - return only task from PROCESS_ID_2 where candidateGroups contains 'candidateGroup'
    assertThat(result.items())
        .singleElement()
        .satisfies(
            task -> {
              assertThat(task.getBpmnProcessId()).isEqualTo(PROCESS_ID_2);
              assertThat(task.getCandidateGroups()).contains(GROUP_CANDIDATE_GROUP);
            });
  }

  @Test
  void getByKeyShouldReturnTaskForUserWithCandidateGroupProperty(
      @Authenticated(USER_WITH_USER_TASK_READ_BY_CANDIDATE_GROUP_PROPERTY)
          final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskGetRequest(processId2TaskKey).send().join();

    // then
    assertThat(result).isNotNull();
    assertThat(result.getBpmnProcessId()).isEqualTo(PROCESS_ID_2);
    assertThat(result.getCandidateGroups()).contains(GROUP_CANDIDATE_GROUP);
  }

  private static long getUserTaskKey(final CamundaClient camundaClient, final String processId) {
    return getUserTaskKeys(camundaClient, processId).findFirst().orElseThrow();
  }

  private static Stream<Long> getUserTaskKeys(
      final CamundaClient camundaClient, final String processId) {
    return camundaClient
        .newUserTaskSearchRequest()
        .filter(f -> f.bpmnProcessId(processId))
        .send()
        .join()
        .items()
        .stream()
        .map(UserTask::getUserTaskKey);
  }

  private static void deployResource(final CamundaClient camundaClient, final String resourceName) {
    camundaClient.newDeployResourceCommand().addResourceFromClasspath(resourceName).send().join();
  }

  private static void startProcessInstance(
      final CamundaClient camundaClient, final String processId) {
    camundaClient.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
  }

  private static void startProcessInstance(
      final CamundaClient camundaClient,
      final String processId,
      final Map<String, Object> variables) {
    camundaClient
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(variables)
        .send()
        .join();
  }

  private static Map<String, Variable> variablesByName(final UserTask task) {
    return task.getVariables().stream()
        .collect(Collectors.toMap(Variable::getName, variable -> variable));
  }

  private static void waitForProcessAndTasksBeingExported(final CamundaClient camundaClient) {
    Awaitility.await("should receive data from ES")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions() // Ignore exceptions and continue retrying
        .untilAsserted(
            () -> {
              assertThat(
                      camundaClient
                          .newProcessDefinitionSearchRequest()
                          .filter(filter -> filter.processDefinitionId(PROCESS_ID_1))
                          .send()
                          .join()
                          .items())
                  .hasSize(1);
              assertThat(
                      camundaClient
                          .newProcessDefinitionSearchRequest()
                          .filter(filter -> filter.processDefinitionId(PROCESS_ID_2))
                          .send()
                          .join()
                          .items())
                  .hasSize(1);
              assertThat(
                      camundaClient
                          .newProcessInstanceSearchRequest()
                          .filter(
                              filter ->
                                  filter.processDefinitionId(
                                      fn -> fn.in(PROCESS_ID_1, PROCESS_ID_2)))
                          .send()
                          .join()
                          .items())
                  .hasSize(2);
              assertThat(camundaClient.newUserTaskSearchRequest().send().join().items()).hasSize(3);
            });
  }

  /**
   * Creates an authorization for a user and waits until it's visible in the system.
   *
   * @param adminClient the admin client to use for creating the authorization
   * @param username the username (owner ID) to grant the permission to
   * @param resourceType the resource type (e.g., USER_TASK, PROCESS_DEFINITION)
   * @param permissionType the permission type (e.g., READ, UPDATE)
   * @param resourceId the resource ID to grant permission for
   */
  private static void createAuthorizationAndWait(
      final CamundaClient adminClient,
      final String username,
      final ResourceType resourceType,
      final PermissionType permissionType,
      final String resourceId) {
    final long authorizationKey =
        adminClient
            .newCreateAuthorizationCommand()
            .ownerId(username)
            .ownerType(OwnerType.USER)
            .resourceId(resourceId)
            .resourceType(resourceType)
            .permissionTypes(permissionType)
            .send()
            .join()
            .getAuthorizationKey();

    Awaitility.await("authorization with key '" + authorizationKey + "' to be created")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                // Use `newAuthorizationSearchRequest` instead of `newAuthorizationGetRequest`
                // to ensure authorization is indexed and searchable.
                // Get request may return the authorization before it's available in search index,
                // causing test flakiness when tests subsequently search for user tasks.
                assertThat(
                        adminClient
                            .newAuthorizationSearchRequest()
                            .filter(
                                f ->
                                    f.resourceIds(resourceId)
                                        .resourceType(resourceType)
                                        .ownerId(username))
                            .execute()
                            .items())
                    .extracting(Authorization::getAuthorizationKey)
                    .contains(String.valueOf(authorizationKey)));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.TenantDefinition;
import io.camunda.qa.util.auth.TestTenant;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

@MultiDbTest
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "AWS_OS")
public class UserTaskTenancyIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withMultiTenancyEnabled()
          .withAuthenticatedAccess();

  private static final String ADMIN = "admin";
  private static final String USER1 = "user1";
  private static final String USER2 = "user2";
  private static final String TENANT_A = "tenantA";
  private static final String TENANT_B = "tenantB";
  private static final String PROCESS_ID = "bpmProcessVariable";

  @UserDefinition
  private static final TestUser ADMIN_USER = new TestUser(ADMIN, "password", List.of());

  @UserDefinition
  private static final TestUser USER1_USER = new TestUser(USER1, "password", List.of());

  @UserDefinition
  private static final TestUser USER2_USER = new TestUser(USER2, "password", List.of());

  @TenantDefinition
  private static final TestTenant A_TENANT =
      new TestTenant(TENANT_A).setName(TENANT_A).addUsers(ADMIN, USER1);

  @TenantDefinition
  private static final TestTenant B_TENANT =
      new TestTenant(TENANT_B).setName(TENANT_B).addUsers(ADMIN);

  @BeforeAll
  static void setUp(@Authenticated(ADMIN) final CamundaClient adminClient) {
    deployResource(adminClient, "process/bpm_variable_test.bpmn", TENANT_A);
    startProcessInstance(adminClient, PROCESS_ID, TENANT_A);

    deployResource(adminClient, "process/bpm_variable_test.bpmn", TENANT_B);
    startProcessInstance(adminClient, PROCESS_ID, TENANT_B);
    waitForUserTasksBeingExported(adminClient);
  }

  @Test
  public void shouldReturnAllUserTasksWithTenantAccess(
      @Authenticated(ADMIN) final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();
    // then
    assertThat(result.items()).hasSize(4);
    assertThat(result.items().stream().map(UserTask::getTenantId).collect(Collectors.toSet()))
        .containsExactlyInAnyOrder(TENANT_A, TENANT_B);
  }

  @Test
  public void shouldOnyTenantAUserTasks(@Authenticated(USER1) final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();
    // then
    assertThat(result.items()).hasSize(2);
    assertThat(result.items().stream().map(UserTask::getTenantId).collect(Collectors.toSet()))
        .containsExactlyInAnyOrder(TENANT_A);
  }

  @Test
  public void shouldNotReturnAnyUserTasksWithNoTenantAccess(
      @Authenticated(USER2) final CamundaClient camundaClient) {
    // when
    final var result = camundaClient.newUserTaskSearchRequest().send().join();
    // then
    assertThat(result.items()).hasSize(0);
  }

  @Test
  void shouldReturnSelectedVariablesOnlyOfTenantUserTasks(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER1) final CamundaClient user1Client) {
    // when / then - retried because variables can become searchable after their tasks
    Awaitility.await()
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .untilAsserted(
            () -> {
              final var user1Tasks =
                  user1Client
                      .newUserTaskSearchRequest()
                      .includeVariables("process01", "task01", "task02")
                      .send()
                      .join()
                      .items();
              assertThat(user1Tasks)
                  .hasSize(2)
                  .allSatisfy(task -> assertThat(task.getTenantId()).isEqualTo(TENANT_A))
                  .flatExtracting(UserTask::getVariables)
                  .hasSize(5)
                  .extracting(Variable::getTenantId)
                  .containsOnly(TENANT_A);

              final var adminTasks =
                  adminClient
                      .newUserTaskSearchRequest()
                      .includeVariables("process01", "task01", "task02")
                      .send()
                      .join()
                      .items();
              assertThat(adminTasks)
                  .flatExtracting(UserTask::getVariables)
                  .hasSize(10)
                  .extracting(Variable::getTenantId)
                  .containsOnly(TENANT_A, TENANT_B);
            });
  }

  @Test
  void getByKeyShouldReturnTenantOwnedUserTask(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER1) final CamundaClient camundaClient) {
    // given
    final var userTaskKey = getUserTaskKey(adminClient, PROCESS_ID, TENANT_A);
    // when
    final var result = camundaClient.newUserTaskGetRequest(userTaskKey).send().join();
    // then
    assertThat(result).isNotNull();
    assertThat(result.getUserTaskKey()).isEqualTo(userTaskKey);
    assertThat(result.getTenantId()).isEqualTo(TENANT_A);
  }

  @Test
  void getByKeyShouldThrowNotFoundException(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER2) final CamundaClient camundaClient) {
    // given
    final var userTaskKey = getUserTaskKey(adminClient, PROCESS_ID, TENANT_A);

    // when
    final var exception =
        assertThatExceptionOfType(ProblemException.class)
            .isThrownBy(() -> camundaClient.newUserTaskGetRequest(userTaskKey).send().join())
            .actual();

    // then
    assertThat(exception.getMessage()).startsWith("Failed with code 404");
    assertThat(exception.details()).isNotNull();
    assertThat(exception.details().getTitle()).isEqualTo("NOT_FOUND");
    assertThat(exception.details().getStatus()).isEqualTo(404);
    assertThat(exception.details().getDetail())
        .contains("User Task with key '%s' not found".formatted(userTaskKey));
  }

  @Test
  void lookupShouldReturnTenantOwnedUserTask(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER1) final CamundaClient camundaClient) {
    // given
    final var userTaskKey = getUserTaskKey(adminClient, PROCESS_ID, TENANT_A);

    // when
    final var result = camundaClient.newLookupUserTaskCommand(userTaskKey).send().join();

    // then
    assertThat(result.getUserTaskKey()).isEqualTo(userTaskKey);
    assertThat(result.getTenantId()).isEqualTo(TENANT_A);
  }

  @Test
  void lookupShouldReturnNotFoundForUserTaskOfOtherTenant(
      @Authenticated(ADMIN) final CamundaClient adminClient,
      @Authenticated(USER1) final CamundaClient camundaClient) {
    // given
    final var userTaskKey = getUserTaskKey(adminClient, PROCESS_ID, TENANT_B);

    // when
    final var problem =
        assertThatExceptionOfType(ProblemException.class)
            .isThrownBy(() -> camundaClient.newLookupUserTaskCommand(userTaskKey).send().join())
            .actual();

    // then
    assertThat(problem.code())
        .describedAs("a task of another tenant must look like it doesn't exist")
        .isEqualTo(404);
    assertThat(problem.details().getDetail())
        .isEqualTo(
            "Command 'FETCH' rejected with code 'NOT_FOUND': Expected to fetch user task with key"
                + " '%d', but no such user task was found".formatted(userTaskKey));
  }

  private static void deployResource(
      final CamundaClient camundaClient, final String resourceName, final String tenant) {
    camundaClient
        .newDeployResourceCommand()
        .addResourceFromClasspath(resourceName)
        .tenantId(tenant)
        .send()
        .join();
  }

  private static void startProcessInstance(
      final CamundaClient camundaClient, final String processId, final String tenant) {
    camundaClient
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .tenantId(tenant)
        .send()
        .join();
  }

  private static void waitForUserTasksBeingExported(final CamundaClient camundaClient) {
    Awaitility.await("should receive data from secondary storage")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions() // Ignore exceptions and continue retrying
        .untilAsserted(
            () -> {
              assertThat(camundaClient.newUserTaskSearchRequest().send().join().items()).hasSize(4);
            });
  }

  private long getUserTaskKey(
      final CamundaClient camundaClient, final String processId, final String tenantId) {
    return camundaClient
        .newUserTaskSearchRequest()
        .filter(f -> f.bpmnProcessId(processId).tenantId(tenantId))
        .send()
        .join()
        .items()
        .getFirst()
        .getUserTaskKey();
  }
}

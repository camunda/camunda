/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static io.camunda.search.query.SearchQueryBuilders.auditLogSearchQuery;
import static io.camunda.search.query.SearchQueryBuilders.variableSearchQuery;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.camunda.search.entities.AuditLogEntity;
import io.camunda.search.entities.FormEntity;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.entities.UserTaskEntity.UserTaskState;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.exception.CamundaSearchException;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.UserTaskFilter;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.SearchQueryResult.Builder;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.sort.UserTaskSort;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.UserTaskServices;
import io.camunda.service.exception.ErrorMapper;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.gateway.rest.RestControllerTest;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;

@WebMvcTest(value = UserTaskController.class)
public class UserTaskQueryControllerTest extends RestControllerTest {

  private static final Long VALID_USER_TASK_KEY = 0L;
  private static final Long INVALID_USER_TASK_KEY = 999L;

  private static final String EXPECTED_SEARCH_RESPONSE =
      """
            {
                "items": [
                    {
                        "tenantId": "t",
                        "userTaskKey": "0",
                        "processInstanceKey": "1",
                        "rootProcessInstanceKey": "37",
                        "businessId": "biz-77",
                        "displayName": "Review loan for Alice",
                        "processDefinitionKey": "2",
                        "processName": "ProcessName",
                        "elementInstanceKey": "3",
                        "processDefinitionId": "b",
                        "state": "CREATED",
                        "assignee": "a",
                        "candidateUsers": [],
                        "candidateGroups": [],
                        "formKey": "0",
                        "elementId": "e",
                        "name": "name",
                        "creationDate": "2020-11-11T00:00:00.000Z",
                        "completionDate": "2020-11-11T00:00:00.000Z",
                        "dueDate": "2020-11-11T00:00:00.000Z",
                        "followUpDate": "2020-11-11T00:00:00.000Z",
                        "externalFormReference": "efr",
                        "processDefinitionVersion": 1,
                        "customHeaders": {},
                        "priority": 50,
                        "isSuspended": false,
                        "tags": [],
                        "variables": []
                    }
                ],
                "page": {
                    "totalItems": 1,
                    "startCursor": "f",
                    "endCursor": "v",
                    "hasMoreTotalItems": false
                }
            }""";

  private static final String EXPECTED_VARIABLE_RESULT_JSON =
      """
            {
              "items": [
                {
                    "variableKey":"0",
                    "name":"name",
                    "value":"value",
                    "scopeKey":"1",
                    "processInstanceKey":"2",
                    "rootProcessInstanceKey":"3",
                    "tenantId":"<default>",
                    "isTruncated":false
                },
                {
                    "variableKey":"1",
                    "name":"name2",
                    "value":"value",
                    "scopeKey":"1",
                    "processInstanceKey":"2",
                    "rootProcessInstanceKey":"3",
                    "tenantId":"<default>",
                    "isTruncated":true
                }
              ],
              "page": {
                "totalItems": 2,
                "startCursor": "0",
                "endCursor": "1",
                "hasMoreTotalItems": false
              }
            }
            """;

  private static final String EXPECTED_UNTRUNCATED_VARIABLE_RESULT_JSON =
      """
      {
        "items": [
          {
              "variableKey":"0",
              "name":"name",
              "value":"value",
              "scopeKey":"1",
              "processInstanceKey":"2",
              "rootProcessInstanceKey":"3",
              "tenantId":"<default>",
              "isTruncated":false
          },
          {
              "variableKey":"1",
              "name":"name2",
              "value":"valueLong",
              "scopeKey":"1",
              "processInstanceKey":"2",
              "rootProcessInstanceKey":"3",
              "tenantId":"<default>",
              "isTruncated":false
          }
        ],
        "page": {
          "totalItems": 2,
          "startCursor": "0",
          "endCursor": "1",
          "hasMoreTotalItems": false
        }
      }
      """;

  private static final String EXPECTED_EFFECTIVE_VARIABLE_RESULT_JSON =
      """
      {
        "items": [
          {
              "variableKey":"0",
              "name":"name",
              "value":"value",
              "scopeKey":"1",
              "processInstanceKey":"2",
              "rootProcessInstanceKey":"3",
              "tenantId":"<default>",
              "isTruncated":false
          },
          {
              "variableKey":"1",
              "name":"name2",
              "value":"value",
              "scopeKey":"1",
              "processInstanceKey":"2",
              "rootProcessInstanceKey":"3",
              "tenantId":"<default>",
              "isTruncated":true
          }
        ],
        "page": {
          "totalItems": 2,
          "startCursor": null,
          "endCursor": null,
          "hasMoreTotalItems": false
        }
      }
      """;

  private static final String EXPECTED_AUDIT_LOG_RESULT_JSON =
      """
      {
        "items": [
          {
            "auditLogKey": "1",
            "actorId": "1",
            "actorType": null,
            "agentElementId": null,
            "batchOperationKey": null,
            "batchOperationType": null,
            "category": "USER_TASKS",
            "decisionDefinitionId": null,
            "decisionDefinitionKey": null,
            "decisionEvaluationKey": null,
            "decisionRequirementsId": null,
            "decisionRequirementsKey": null,
            "deploymentKey": null,
            "elementInstanceKey": null,
            "entityDescription": null,
            "entityKey": "u1",
            "entityType": "USER_TASK",
            "formKey": null,
            "jobKey": null,
            "operationType": "CREATE",
            "processDefinitionId": null,
            "processDefinitionKey": null,
            "processInstanceKey": null,
            "inboundChannelType": null,
            "inboundChannelToolName": null,
            "relatedEntityKey": null,
            "relatedEntityType": null,
            "resourceKey": null,
            "result": "SUCCESS",
            "rootProcessInstanceKey": null,
            "tenantId": null,
            "timestamp": "2025-01-01T00:00:00.000Z",
            "userTaskKey": null
          },
          {
            "auditLogKey": "2",
            "actorId": "2",
            "actorType": null,
            "agentElementId": null,
            "batchOperationKey": null,
            "batchOperationType": null,
            "category": "USER_TASKS",
            "decisionDefinitionId": null,
            "decisionDefinitionKey": null,
            "decisionEvaluationKey": null,
            "decisionRequirementsId": null,
            "decisionRequirementsKey": null,
            "deploymentKey": null,
            "elementInstanceKey": null,
            "entityDescription": null,
            "entityKey": "u2",
            "entityType": "USER_TASK",
            "formKey": null,
            "jobKey": null,
            "operationType": "UPDATE",
            "processDefinitionId": null,
            "processDefinitionKey": null,
            "processInstanceKey": null,
            "inboundChannelType": null,
            "inboundChannelToolName": null,
            "relatedEntityKey": null,
            "relatedEntityType": null,
            "resourceKey": null,
            "result": "SUCCESS",
            "rootProcessInstanceKey": null,
            "tenantId": null,
            "timestamp": "2025-01-01T00:00:00.000Z",
            "userTaskKey": null
          }
        ],
        "page": {
          "totalItems": 2,
          "hasMoreTotalItems": false,
          "startCursor": "0",
          "endCursor": "1"
        }
      }
      """;

  private static final String USER_TASK_ITEM_JSON =
      """
            {
                        "tenantId": "t",
                        "userTaskKey": "0",
                        "processInstanceKey": "1",
                        "rootProcessInstanceKey": "37",
                        "businessId": "biz-77",
                        "displayName": "Review loan for Alice",
                        "processDefinitionKey": "2",
                        "processName": "ProcessName",
                        "elementInstanceKey": "3",
                        "processDefinitionId": "b",
                        "state": "CREATED",
                        "assignee": "a",
                        "candidateUsers": [],
                        "candidateGroups": [],
                        "formKey": "0",
                        "elementId": "e",
                        "name": "name",
                        "creationDate": "2020-11-11T00:00:00.000Z",
                        "completionDate": "2020-11-11T00:00:00.000Z",
                        "dueDate": "2020-11-11T00:00:00.000Z",
                        "followUpDate": "2020-11-11T00:00:00.000Z",
                        "externalFormReference": "efr",
                        "processDefinitionVersion": 1,
                        "customHeaders": {},
                        "priority": 50,
                        "isSuspended": true,
                        "tags": [],
                        "variables": []
            }
            """;

  private static final Long VALID_FORM_KEY = 0L;
  private static final Long INVALID_FORM_KEY = 999L;
  private static final String FORM_ITEM_JSON =
      """
            {
              "formKey": "0",
              "tenantId": "tenant-1",
              "formId": "bpmn-1",
              "schema": "schema",
              "version": 1
            }
            """;
  private static final String USER_TASKS_SEARCH_URL = "/v2/user-tasks/search";
  private static final SearchQueryResult<UserTaskEntity> SEARCH_QUERY_RESULT =
      new Builder<UserTaskEntity>()
          .total(1L)
          .items(
              List.of(
                  new UserTaskEntity(
                      0L, // key
                      "e", // elementBpmnId
                      "name",
                      "b", // bpmnProcessId
                      "ProcessName",
                      OffsetDateTime.parse("2020-11-11T00:00:00.000Z"), // creationTime
                      OffsetDateTime.parse("2020-11-11T00:00:00.000Z"), // completionTime
                      "a", // assignee
                      UserTaskState.CREATED, // state
                      0L, // formKey (adjusted to match expected value)
                      2L, // processDefinitionId
                      1L, // processInstanceId
                      37L, // rootProcessInstanceId
                      "biz-77", // businessId
                      3L, // elementInstanceId
                      "t", // tenantId
                      OffsetDateTime.parse("2020-11-11T00:00:00.000Z"), // dueDate
                      OffsetDateTime.parse("2020-11-11T00:00:00.000Z"), // followUpDate
                      new ArrayList<>(), // candidateGroups
                      new ArrayList<>(), // candidateUsers
                      "efr", // externalFormReference
                      1, // processDefinitionVersion
                      Collections.emptyMap(), // customHeaders
                      50, // priority
                      Set.of(), // tags
                      false, // suspended
                      "Review loan for Alice", // displayName
                      List.of() // variables
                      )))
          .startCursor("f")
          .endCursor("v")
          .build();

  private static final SearchQueryResult<VariableEntity> SEARCH_VAR_QUERY_RESULT =
      new Builder<VariableEntity>()
          .total(2L)
          .items(
              List.of(
                  new VariableEntity(
                      0L, "name", "value", null, false, 1L, 2L, 3L, "bpid", "<default>"),
                  new VariableEntity(
                      1L, "name2", "value", "valueLong", true, 1L, 2L, 3L, "bpid", "<default>")))
          .startCursor("0")
          .endCursor("1")
          .build();

  private static final SearchQueryResult<VariableEntity> SEARCH_EFFECTIVE_VAR_QUERY_RESULT =
      new Builder<VariableEntity>()
          .total(2L)
          .items(
              List.of(
                  new VariableEntity(
                      0L, "name", "value", null, false, 1L, 2L, 3L, "bpid", "<default>"),
                  new VariableEntity(
                      1L, "name2", "value", "valueLong", true, 1L, 2L, 3L, "bpid", "<default>")))
          .build();

  private static final SearchQueryResult<AuditLogEntity> SEARCH_AUDIT_LOG_QUERY_RESULT =
      new Builder<AuditLogEntity>()
          .total(2L)
          .items(
              List.of(
                  new AuditLogEntity.Builder()
                      .auditLogKey("1")
                      .actorId("1")
                      .entityKey("u1")
                      .entityType(AuditLogEntity.AuditLogEntityType.USER_TASK)
                      .operationType(AuditLogEntity.AuditLogOperationType.CREATE)
                      .result(AuditLogEntity.AuditLogOperationResult.SUCCESS)
                      .category(AuditLogEntity.AuditLogOperationCategory.USER_TASKS)
                      .timestamp(OffsetDateTime.parse("2025-01-01T00:00:00Z"))
                      .build(),
                  new AuditLogEntity.Builder()
                      .auditLogKey("2")
                      .actorId("2")
                      .entityKey("u2")
                      .entityType(AuditLogEntity.AuditLogEntityType.USER_TASK)
                      .operationType(AuditLogEntity.AuditLogOperationType.UPDATE)
                      .result(AuditLogEntity.AuditLogOperationResult.SUCCESS)
                      .category(AuditLogEntity.AuditLogOperationCategory.USER_TASKS)
                      .timestamp(OffsetDateTime.parse("2025-01-01T00:00:00Z"))
                      .build()))
          .startCursor("0")
          .endCursor("1")
          .build();

  @MockitoBean UserTaskServices userTaskServices;
  @MockitoBean CamundaAuthenticationProvider authenticationProvider;
  @MockitoBean ServiceRegistry serviceRegistry;

  @BeforeEach
  void setupServices() throws IOException {
    when(serviceRegistry.userTaskServices(any())).thenReturn(userTaskServices);
    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_DEFAULT_TENANT);

    // Mock the behavior of userTaskServices for a valid key
    when(userTaskServices.getByKey(eq(VALID_USER_TASK_KEY), any()))
        .thenReturn(
            new UserTaskEntity(
                0L,
                "e",
                "name",
                "b",
                "ProcessName",
                OffsetDateTime.parse("2020-11-11T00:00:00.000Z"),
                OffsetDateTime.parse("2020-11-11T00:00:00.000Z"),
                "a",
                UserTaskState.CREATED,
                0L,
                2L,
                1L,
                37L,
                "biz-77",
                3L,
                "t",
                OffsetDateTime.parse("2020-11-11T00:00:00.000Z"),
                OffsetDateTime.parse("2020-11-11T00:00:00.000Z"),
                List.of(),
                List.of(),
                "efr",
                1,
                Map.of(),
                50,
                Set.of(),
                true,
                "Review loan for Alice",
                List.of()));
    // Mock the behavior for an invalid userTaskKey to throw NotFoundException
    when(userTaskServices.getByKey(eq(INVALID_USER_TASK_KEY), any()))
        .thenThrow(
            ErrorMapper.mapSearchError(
                new CamundaSearchException(
                    String.format("User Task with key %d not found", INVALID_USER_TASK_KEY),
                    CamundaSearchException.Reason.NOT_FOUND)));
  }

  @Test
  void shouldSearchUserTasksWithEmptyBody() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices).search(eq(new UserTaskQuery.Builder().build()), any());
  }

  @Test
  void shouldSearchUserTasksWithIncludeVariables() {
    // given
    final var variable =
        new VariableEntity(5L, "orderNumber", "\"A-1", null, true, 3L, 1L, 37L, "b", "t");
    final var result =
        new Builder<UserTaskEntity>()
            .total(1L)
            .items(List.of(SEARCH_QUERY_RESULT.items().getFirst().withVariables(List.of(variable))))
            .build();
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(result);
    final var request =
        """
        {
          "includeVariables": ["orderNumber", "customerName"]
        }
        """;

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(
            """
            {
              "items": [
                {
                  "userTaskKey": "0",
                  "variables": [
                    {
                      "variableKey": "5",
                      "name": "orderNumber",
                      "value": "\\"A-1",
                      "isTruncated": true,
                      "scopeKey": "3",
                      "processInstanceKey": "1",
                      "rootProcessInstanceKey": "37",
                      "tenantId": "t"
                    }
                  ]
                }
              ]
            }""",
            JsonCompareMode.LENIENT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .includeVariables(List.of("orderNumber", "customerName"))
                    .build()),
            any());
  }

  @Test
  void shouldAcceptIncludeVariablesAtTheLimits() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
        {
          "includeVariables": ["v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10"],
          "page": { "limit": 100 }
        }
        """;

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();
  }

  @Test
  void shouldRejectMoreThanTenIncludeVariables() {
    // given
    final var request =
        """
        {
          "includeVariables": ["v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11"]
        }
        """;

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .json(
            """
            {
              "type": "about:blank",
              "title": "INVALID_ARGUMENT",
              "status": 400,
              "detail": "includeVariables names 11 variables, but at most 10 are allowed.",
              "instance": "%s"
            }"""
                .formatted(USER_TASKS_SEARCH_URL),
            JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldRejectNullIncludeVariable() {
    // given
    final var request =
        """
        {
          "includeVariables": ["orderId", null]
        }
        """;

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .json(
            """
            {
              "type": "about:blank",
              "title": "INVALID_ARGUMENT",
              "status": 400,
              "detail": "includeVariables must not contain null values.",
              "instance": "%s"
            }"""
                .formatted(USER_TASKS_SEARCH_URL),
            JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{ \"limit\": 101 }",
        "{ \"from\": 0, \"limit\": 101 }",
        "{ \"after\": \"cursor\", \"limit\": 101 }",
        "{ \"before\": \"cursor\", \"limit\": 101 }"
      })
  void shouldRejectPageLimitAbove100WithIncludeVariables(final String page) {
    // given
    final var request =
        """
        {
          "includeVariables": ["orderNumber"],
          "page": %s
        }
        """
            .formatted(page);

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("page.limit is 101, but at most 100 are allowed when includeVariables is set.");

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldReportBothIncludeVariablesViolationsTogether() {
    // given
    final var request =
        """
        {
          "includeVariables": ["v1", "v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10", "v11"],
          "page": { "limit": 150 }
        }
        """;

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo(
            "includeVariables names 11 variables, but at most 10 are allowed. "
                + "page.limit is 150, but at most 100 are allowed when includeVariables is set.");

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "\"includeVariables\": [],"})
  void shouldNotLimitPageWithoutIncludeVariables(final String includeVariables) {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
        {
          %s
          "page": { "limit": 200 }
        }
        """
            .formatted(includeVariables);

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();
  }

  @Test
  void shouldSearchUserTasksWithEmptyQuery() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final String request = "{}";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices).search(eq(new UserTaskQuery.Builder().build()), any());
  }

  @Test
  void shouldSearchUserTasksWithOrFilter() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
            {
              "filter":{
                "assignee": "user1",
                "$or": [
                  { "candidateGroup": "groupA" },
                  { "candidateUser": "user2" }
                ]
              }
            }""";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .filter(
                        new UserTaskFilter.Builder()
                            .assigneeOperations(Operation.eq("user1"))
                            .addOrOperation(
                                new UserTaskFilter.Builder()
                                    .candidateGroupOperations(Operation.eq("groupA"))
                                    .build())
                            .addOrOperation(
                                new UserTaskFilter.Builder()
                                    .candidateUserOperations(Operation.eq("user2"))
                                    .build())
                            .build())
                    .build()),
            any());
  }

  @Test
  void shouldSearchUserTasksWithDisplayNameInOrFilter() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
            {
              "filter":{
                "$or": [
                  { "displayName": "Review loan for Alice" },
                  { "displayName": { "$like": "Review*" } }
                ]
              }
            }""";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .filter(
                        new UserTaskFilter.Builder()
                            .addOrOperation(
                                new UserTaskFilter.Builder()
                                    .displayNameOperations(Operation.eq("Review loan for Alice"))
                                    .build())
                            .addOrOperation(
                                new UserTaskFilter.Builder()
                                    .displayNameOperations(Operation.like("Review*"))
                                    .build())
                            .build())
                    .build()),
            any());
  }

  @Test
  void shouldSearchUserTasksByRootProcessInstanceKey() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
            {
              "filter": {
                "rootProcessInstanceKey": { "$in": ["37", "38"] },
                "$or": [
                  { "rootProcessInstanceKey": "39" }
                ]
              }
            }""";

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .filter(
                        new UserTaskFilter.Builder()
                            .rootProcessInstanceKeyOperations(Operation.in(37L, 38L))
                            .addOrOperation(
                                new UserTaskFilter.Builder().rootProcessInstanceKeys(39L).build())
                            .build())
                    .build()),
            any());
  }

  @Test
  void shouldReturnBadRequestForInvalidRootProcessInstanceKey() {
    // given
    final var request =
        """
            {
              "filter": {
                "rootProcessInstanceKey": "abc"
              }
            }""";

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.title")
        .isEqualTo("INVALID_ARGUMENT")
        .jsonPath("$.detail")
        .value(detail -> assertThat((String) detail).contains("rootProcessInstanceKey"));

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldReturnBadRequestForInvalidRootFilterWithValidOrClause() {
    // given
    final var request =
        """
            {
              "filter": {
                "userTaskKey": "abc",
                "$or": [
                  { "candidateGroup": "groupA" }
                ]
              }
            }""";
    final var expectedResponse =
        String.format(
            """
                {
                  "type": "about:blank",
                  "title": "INVALID_ARGUMENT",
                  "status": 400,
                  "detail": "The provided userTaskKey 'abc' is not a valid key. Expected a numeric value. Did you pass an entity id instead of an entity key?.",
                  "instance": "%s"
                }""",
            USER_TASKS_SEARCH_URL);

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldSearchUserTasksWithSorting() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
                {
                    "sort": [
                        {
                            "field": "creationDate",
                            "order": "desc"
                        },
                        {
                            "field": "completionDate",
                            "order": "asc"
                        }
                    ]
                }""";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .sort(
                        new UserTaskSort.Builder()
                            .creationDate()
                            .desc()
                            .completionDate()
                            .asc()
                            .build())
                    .build()),
            any());
  }

  @Test
  void shouldSearchUserTasksWithBusinessIdSorting() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
                {
                    "sort": [
                        {
                            "field": "businessId",
                            "order": "asc"
                        }
                    ]
                }""";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .sort(new UserTaskSort.Builder().businessId().asc().build())
                    .build()),
            any());
  }

  @Test
  void shouldSearchUserTasksWithDisplayNameSorting() {
    // given
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);
    final var request =
        """
                {
                    "sort": [
                        {
                            "field": "displayName",
                            "order": "desc"
                        }
                    ]
                }""";
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .search(
            eq(
                new UserTaskQuery.Builder()
                    .sort(new UserTaskSort.Builder().displayName().desc().build())
                    .build()),
            any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithEmptyLocalVariableFilter() {
    // given
    final var request =
        """
                {
                    "filter": {
                        "localVariables": [
                            {
                                "name": "creationDate",
                                "value": {}
                            }
                        ]
                    }
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "INVALID_ARGUMENT",
                          "status": 400,
                          "detail": "Variable value must not be null.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryMissingLocalVariableFilter() {
    // given
    final var request =
        """
                {
                    "filter": {
                        "localVariables": [
                            {
                                "name": "creationDate"
                            }
                        ]
                    }
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "INVALID_ARGUMENT",
                          "status": 400,
                          "detail": "Variable value must not be null.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithEmptyProcessInstanceVariableFilter() {
    // given
    final var request =
        """
                {
                    "filter": {
                        "processInstanceVariables": [
                            {
                                "name": "creationDate",
                                "value": {}
                            }
                        ]
                    }
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "INVALID_ARGUMENT",
                          "status": 400,
                          "detail": "Variable value must not be null.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryMissingProcessInstanceVariableFilter() {
    // given
    final var request =
        """
                {
                    "filter": {
                        "processInstanceVariables": [
                            {
                                "name": "creationDate"
                            }
                        ]
                    }
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "INVALID_ARGUMENT",
                          "status": 400,
                          "detail": "Variable value must not be null.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithBadSortOrder() {
    // given
    final var request =
        """
                {
                    "sort": [
                        {
                            "field": "creationDate",
                            "order": "dsc"
                        }
                    ]
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "Bad Request",
                          "status": 400,
                          "detail": "Unexpected value 'dsc' for enum field 'order'. Use any of the following values: [ASC, DESC]",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithBadSortField() {
    // given
    final var request =
        """
                {
                    "sort": [
                        {
                            "field": "unknownField",
                            "order": "ASC"
                        }
                    ]
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "Bad Request",
                          "status": 400,
                          "detail": "Unexpected value 'unknownField' for enum field 'field'. Use any of the following values: [creationDate, completionDate, followUpDate, dueDate, priority, name, businessId, displayName]",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithMissingSortField() {
    // given
    final var request =
        """
                {
                    "sort": [
                        {
                            "order": "ASC"
                        }
                    ]
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "INVALID_ARGUMENT",
                          "status": 400,
                          "detail": "Sort field must not be null.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  void shouldInvalidateUserTasksSearchQueryWithConflictingPagination() {
    // given
    final var request =
        """
                {
                    "page": {
                        "after": "a",
                        "before": "b"
                    }
                }""";
    final var expectedResponse =
        String.format(
            """
                        {
                          "type": "about:blank",
                          "title": "Bad Request",
                          "status": 400,
                          "detail": "Only one of [from, after, before] is allowed.",
                          "instance": "%s"
                        }""",
            USER_TASKS_SEARCH_URL);
    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(APPLICATION_JSON)
        .contentType(APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(userTaskServices, never()).search(any(UserTaskQuery.class), any());
  }

  @Test
  public void shouldReturnUserTaskForValidKey() {
    // when and then
    webClient
        .get()
        .uri("/v2/user-tasks/{userTaskKey}", VALID_USER_TASK_KEY)
        .accept(APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(USER_TASK_ITEM_JSON, JsonCompareMode.STRICT);

    // Verify that the service was called with the invalid userTaskKey
    verify(userTaskServices).getByKey(eq(VALID_USER_TASK_KEY), any());
  }

  @Test
  public void shouldReturn404ForInvalidUserTaskKey() {
    // when and then
    final String uri = "/v2/user-tasks/" + INVALID_USER_TASK_KEY;
    webClient
        .get()
        .uri(uri)
        .accept(APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectBody()
        .json(
            """
                                    {
                                      "type": "about:blank",
                                      "status": 404,
                                      "title": "NOT_FOUND",
                                      "detail": "User Task with key 999 not found",
                                      "instance": "%s"
                                    }
                                """
                .formatted(uri),
            JsonCompareMode.STRICT);

    // Verify that the service was called with the invalid userTaskKey
    verify(userTaskServices).getByKey(eq(INVALID_USER_TASK_KEY), any());
  }

  @Test
  public void shouldReturnFormItemForValidFormKey() {
    when(userTaskServices.getUserTaskForm(eq(VALID_FORM_KEY), any()))
        .thenReturn(Optional.of(new FormEntity(0L, "tenant-1", "bpmn-1", "schema", 1L)));

    webClient
        .get()
        .uri("/v2/user-tasks/{userTaskKey}/form", VALID_USER_TASK_KEY)
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(FORM_ITEM_JSON, JsonCompareMode.STRICT);

    verify(userTaskServices).getUserTaskForm(eq(VALID_FORM_KEY), any());
  }

  @Test
  public void shouldReturn404ForFormInvalidUserTaskKey() {
    // given
    when(userTaskServices.getUserTaskForm(eq(INVALID_USER_TASK_KEY), any()))
        .thenThrow(
            ErrorMapper.mapSearchError(
                new CamundaSearchException(
                    "User Task with key 999 not found", CamundaSearchException.Reason.NOT_FOUND)));
    final String formattedUri = "/v2/user-tasks/%s/form".formatted(INVALID_USER_TASK_KEY);
    final String expectedResponse =
        """
                {
                  "type": "about:blank",
                  "title": "NOT_FOUND",
                  "status": 404,
                  "detail": "User Task with key 999 not found",
                  "instance": "%s"
                }
                """
            .formatted(formattedUri);
    // when/then
    webClient
        .get()
        .uri(formattedUri)
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);
  }

  @Test
  public void shouldReturn500OnUnexpectedException() throws Exception {
    when(userTaskServices.getUserTaskForm(eq(VALID_FORM_KEY), any()))
        .thenThrow(new RuntimeException("Unexpected error"));

    webClient
        .get()
        .uri("/v2/user-tasks/{userTaskKey}/form", VALID_USER_TASK_KEY)
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .is5xxServerError()
        .expectBody()
        .json(
            """
                                {
                                  "type": "about:blank",
                                  "title": "java.lang.RuntimeException",
                                  "status": 500,
                                  "detail": "Unexpected error occurred during the request processing: Unexpected error",
                                  "instance": "/v2/user-tasks/0/form"
                                }
                                """,
            JsonCompareMode.STRICT);
  }

  @Test
  public void shouldReturnVariableForValidUserTaskKey() {
    final var request =
        """
                {
                    "filter":
                        {
                            "name": "varName"
                        }

                }""";

    when(userTaskServices.searchUserTaskVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any()))
        .thenReturn(SEARCH_VAR_QUERY_RESULT);
    // when and then
    webClient
        .post()
        .uri("/v2/user-tasks/" + VALID_USER_TASK_KEY + "/variables/search")
        .accept(APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(EXPECTED_VARIABLE_RESULT_JSON, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .searchUserTaskVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any());
  }

  @Test
  public void shouldReturnVariablesWithFullValues() {
    final var request =
        """
            {
                "filter":
                    {
                        "name": "varName"
                    }

            }""";

    when(userTaskServices.searchUserTaskVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any()))
        .thenReturn(SEARCH_VAR_QUERY_RESULT);
    // when and then
    webClient
        .post()
        .uri("/v2/user-tasks/" + VALID_USER_TASK_KEY + "/variables/search?truncateValues=false")
        .accept(APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(EXPECTED_UNTRUNCATED_VARIABLE_RESULT_JSON, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .searchUserTaskVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any());
  }

  @Test
  public void shouldReturnEffectiveVariableForValidUserTaskKey() {
    final var request =
        """
                {
                    "filter":
                        {
                            "name": "varName"
                        }

                }""";

    when(userTaskServices.searchUserTaskEffectiveVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any()))
        .thenReturn(SEARCH_EFFECTIVE_VAR_QUERY_RESULT);
    // when and then
    webClient
        .post()
        .uri("/v2/user-tasks/" + VALID_USER_TASK_KEY + "/effective-variables/search")
        .accept(APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(EXPECTED_EFFECTIVE_VARIABLE_RESULT_JSON, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .searchUserTaskEffectiveVariables(
            eq(VALID_USER_TASK_KEY),
            eq(
                variableSearchQuery()
                    .filter(f -> f.nameOperations(Operation.eq("varName")))
                    .build()),
            any());
  }

  private static Stream<Arguments> provideAdvancedSearchParameters() {
    final var streamBuilder = Stream.<Arguments>builder();

    integerOperationTestCases(
        streamBuilder,
        "priority",
        ops -> new UserTaskFilter.Builder().priorityOperations(ops).build());
    stringOperationTestCases(
        streamBuilder, "name", ops -> new UserTaskFilter.Builder().nameOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "candidateGroup",
        ops -> new UserTaskFilter.Builder().candidateGroupOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "candidateUser",
        ops -> new UserTaskFilter.Builder().candidateUserOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "assignee",
        ops -> new UserTaskFilter.Builder().assigneeOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "businessId",
        ops -> new UserTaskFilter.Builder().businessIdOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "displayName",
        ops -> new UserTaskFilter.Builder().displayNameOperations(ops).build());
    stringOperationTestCases(
        streamBuilder,
        "tenantId",
        ops -> new UserTaskFilter.Builder().tenantIdOperations(ops).build());

    return streamBuilder.build();
  }

  @ParameterizedTest
  @MethodSource("provideAdvancedSearchParameters")
  void shouldSearchTasksWithAdvancedFilter(final String filterString, final UserTaskFilter filter) {
    // given
    final var request =
        """
                {
                    "filter": %s
                }"""
            .formatted(filterString);
    System.out.println("request = " + request);
    when(userTaskServices.search(any(UserTaskQuery.class), any())).thenReturn(SEARCH_QUERY_RESULT);

    // when / then
    webClient
        .post()
        .uri(USER_TASKS_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_SEARCH_RESPONSE, JsonCompareMode.STRICT);

    verify(userTaskServices).search(eq(new UserTaskQuery.Builder().filter(filter).build()), any());
  }

  @Test
  public void shouldReturnAuditLogsForValidUserTaskKey() {
    final var request =
        """
                {
                    "filter":
                        {
                            "actorId": "1"
                        }

                }""";

    when(userTaskServices.searchUserTaskAuditLogs(
            eq(VALID_USER_TASK_KEY),
            eq(auditLogSearchQuery().filter(f -> f.actorIds("1")).build()),
            any()))
        .thenReturn(SEARCH_AUDIT_LOG_QUERY_RESULT);
    // when and then
    webClient
        .post()
        .uri("/v2/user-tasks/" + VALID_USER_TASK_KEY + "/audit-logs/search")
        .accept(APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(EXPECTED_AUDIT_LOG_RESULT_JSON, JsonCompareMode.STRICT);

    verify(userTaskServices)
        .searchUserTaskAuditLogs(
            eq(VALID_USER_TASK_KEY),
            eq(auditLogSearchQuery().filter(f -> f.actorIds("1")).build()),
            any());
  }
}

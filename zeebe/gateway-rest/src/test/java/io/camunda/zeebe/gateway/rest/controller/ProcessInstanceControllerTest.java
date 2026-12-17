/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.entities.IncidentEntity;
import io.camunda.search.entities.IncidentEntity.ErrorType;
import io.camunda.search.entities.IncidentEntity.IncidentState;
import io.camunda.search.entities.ProcessFlowNodeStatisticsEntity;
import io.camunda.search.entities.SequenceFlowEntity;
import io.camunda.search.entities.WaitStateStatisticsEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.ProcessInstanceFilter;
import io.camunda.search.query.IncidentQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.config.MultiTenancyConfiguration;
import io.camunda.service.ProcessInstanceServices;
import io.camunda.service.ProcessInstanceServices.AssignProcessInstanceBusinessIdRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceCancelRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceCreateRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceMigrateBatchOperationRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceMigrateRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceModifyBatchOperationRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceModifyRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceResumeRequest;
import io.camunda.service.ProcessInstanceServices.ProcessInstanceSuspendRequest;
import io.camunda.service.exception.ErrorMapper;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.gateway.rest.RestControllerTest;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.history.HistoryDeletionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBusinessIdRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationActivateInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationMoveInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationTerminateInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationVariableInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceResultRecord;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.HistoryDeletionType;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec;

@ExtendWith(MockitoExtension.class)
@WebMvcTest(value = ProcessInstanceController.class)
public class ProcessInstanceControllerTest extends RestControllerTest {

  static final String EXPECTED_START_RESPONSE =
      """
          {
             "processDefinitionKey":"123",
             "processDefinitionId":"bpmnProcessId",
             "processDefinitionVersion":-1,
             "processInstanceKey":"123",
             "tenantId":"tenantId",
             "variables":{},
             "tags":[],
             "businessId": null,
             "processName": ""
          }""";
  static final String PROCESS_INSTANCES_START_URL = "/v2/process-instances";
  static final String CANCEL_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/cancellation";
  static final String DELETE_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/deletion";
  static final String MIGRATE_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/migration";
  static final String MODIFY_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/modification";
  static final String ASSIGN_BUSINESS_ID_URL =
      PROCESS_INSTANCES_START_URL + "/%s/business-id-assignment";
  static final String SUSPEND_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/suspension";
  static final String RESUME_PROCESS_URL = PROCESS_INSTANCES_START_URL + "/%s/resumption";

  @Captor ArgumentCaptor<ProcessInstanceCreateRequest> createRequestCaptor;
  @Captor ArgumentCaptor<ProcessInstanceCancelRequest> cancelRequestCaptor;
  @Captor ArgumentCaptor<ProcessInstanceMigrateRequest> migrateRequestCaptor;
  @Captor ArgumentCaptor<AssignProcessInstanceBusinessIdRequest> assignBusinessIdRequestCaptor;
  @Captor ArgumentCaptor<ProcessInstanceModifyRequest> modifyRequestCaptor;
  @Captor ArgumentCaptor<ProcessInstanceSuspendRequest> suspendRequestCaptor;
  @Captor ArgumentCaptor<ProcessInstanceResumeRequest> resumeRequestCaptor;
  @MockitoBean ProcessInstanceServices processInstanceServices;
  @MockitoBean ServiceRegistry serviceRegistry;
  @MockitoBean MultiTenancyConfiguration multiTenancyCfg;
  @MockitoBean CamundaAuthenticationProvider authenticationProvider;

  @BeforeEach
  void setupServices() {
    Mockito.lenient()
        .when(serviceRegistry.processInstanceServices(any()))
        .thenReturn(processInstanceServices);
    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_DEFAULT_TENANT);
  }

  @Test
  void shouldCreateProcessInstancesWithProcessDefinitionKey() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
        {
            "processDefinitionKey": "123",
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.tenantId()).isEqualTo("tenantId");
  }

  @Test
  void shouldCreateProcessInstancesWithoutTenantId() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("<default>");

    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123"
            }""";
    final var expectedResponse =
        """
            {
              "processDefinitionKey":"123",
              "processDefinitionId":"bpmnProcessId",
              "processDefinitionVersion":-1,
              "processInstanceKey":"123",
              "tenantId":"<default>",
              "variables":{},
              "tags":[],
              "businessId": null,
              "processName": ""
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.tenantId()).isEqualTo("<default>");
  }

  @Test
  void shouldCreateProcessInstancesWithBpmnProcessIdAndVersion() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "processDefinitionVersion": 1,
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.version()).isEqualTo(1);
  }

  @Test
  void shouldCreateProcessInstancesWithBpmnProcessIdWithoutVersion() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
            "tenantId": "tenantId"
            }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.version()).isEqualTo(-1);
  }

  @Test
  void shouldCreateProcessInstancesWithBusinessId() {
    // given
    final var businessId = "order-12345";
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>")
            .setBusinessId(businessId);

    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123",
                "businessId": "order-12345"
            }""";

    final var expectedResponse =
        """
            {
              "processDefinitionKey":"123",
              "processDefinitionId":"bpmnProcessId",
              "processDefinitionVersion":-1,
              "processInstanceKey":"456",
              "tenantId":"<default>",
              "variables":{},
              "tags":[],
              "businessId":"order-12345",
              "processName": ""
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.businessId()).isEqualTo(businessId);
  }

  @Test
  void shouldRejectCreateProcessInstanceWhenBusinessIdAlreadyExists() {
    // given
    final var businessId = "order-12345";
    final var processDefinitionId = "bpmnProcessId";
    final var rejectionReason =
        "Expected to create instance of process with business id '%s', but an instance with this business id already exists for process definition '%s'"
            .formatted(businessId, processDefinitionId);
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ServiceException(rejectionReason, ServiceException.Status.ALREADY_EXISTS)));

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {
                "processDefinitionId": "bpmnProcessId",
                "businessId": "order-12345"
            }""")
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.CONFLICT)
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(
            """
            {
                "type":"about:blank",
                "title":"ALREADY_EXISTS",
                "status":409,
                "detail":"Expected to create instance of process with business id '%s', \
            but an instance with this business id already exists for process definition '%s'",
                "instance":"/v2/process-instances"
            }"""
                .formatted(businessId, processDefinitionId),
            JsonCompareMode.STRICT);
  }

  @Test
  void shouldCreateProcessInstanceWithRuntimeInstructionsByProcessDefinitionId() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>");

    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "startInstructions": [
                    { "elementId": "Activity_1" }
                ],
                "runtimeInstructions": [
                    { "afterElementId": "Activity_1", "type": "TERMINATE_PROCESS_INSTANCE" }
                ]
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.startInstructions()).hasSize(1);
    assertThat(capturedRequest.startInstructions().getFirst().getElementId())
        .isEqualTo("Activity_1");
    assertThat(capturedRequest.runtimeInstructions()).hasSize(1);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getAfterElementId())
        .isEqualTo("Activity_1");
  }

  @Test
  void shouldCreateProcessInstanceWithRuntimeInstructionsByProcessDefinitionKey() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>");

    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123",
                "startInstructions": [
                    { "elementId": "Activity_1" }
                ],
                "runtimeInstructions": [
                    { "afterElementId": "Activity_1", "type": "TERMINATE_PROCESS_INSTANCE" }
                ]
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.startInstructions()).hasSize(1);
    assertThat(capturedRequest.startInstructions().getFirst().getElementId())
        .isEqualTo("Activity_1");
    assertThat(capturedRequest.runtimeInstructions()).hasSize(1);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getAfterElementId())
        .isEqualTo("Activity_1");
  }

  @Test
  void shouldCreateProcessInstanceWithMultipleRuntimeInstructions() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>");

    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": [
                    { "afterElementId": "Activity_1", "type": "TERMINATE_PROCESS_INSTANCE" },
                    { "afterElementId": "Activity_2", "type": "TERMINATE_PROCESS_INSTANCE" }
                ]
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.runtimeInstructions()).hasSize(2);
    assertThat(capturedRequest.runtimeInstructions().get(0).getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(capturedRequest.runtimeInstructions().get(0).getAfterElementId())
        .isEqualTo("Activity_1");
    assertThat(capturedRequest.runtimeInstructions().get(1).getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(capturedRequest.runtimeInstructions().get(1).getAfterElementId())
        .isEqualTo("Activity_2");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("creationTargets")
  void shouldCreateProcessInstanceWithStubCallActivitiesInstruction(
      final String ignoredName, final String creationTarget) {
    // given
    givenProcessInstanceCreationSucceeds();
    final var request =
        """
            {
                %s,
                "runtimeInstructions": [
                    {
                        "type": "STUB_CALL_ACTIVITIES",
                        "processDefinitionIds": ["child-a", "child-b"]
                    }
                ]
            }"""
            .formatted(creationTarget);

    // when
    postCreateProcessInstance(request).expectStatus().isOk();

    // then
    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var runtimeInstructions = createRequestCaptor.getValue().runtimeInstructions();
    assertThat(runtimeInstructions).hasSize(1);
    assertThat(runtimeInstructions.getFirst().getType())
        .isEqualTo(RuntimeInstructionType.STUB_CALL_ACTIVITIES);
    assertThat(runtimeInstructions.getFirst().getBpmnProcessIds())
        .containsExactly("child-a", "child-b");
  }

  @Test
  void shouldKeepTerminateAndStubCallActivitiesInstructionsTogether() {
    // given
    givenProcessInstanceCreationSucceeds();
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": [
                    { "type": "TERMINATE_PROCESS_INSTANCE", "afterElementId": "Activity_1" },
                    { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["child-a"] }
                ]
            }""";

    // when
    postCreateProcessInstance(request).expectStatus().isOk();

    // then
    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var runtimeInstructions = createRequestCaptor.getValue().runtimeInstructions();
    assertThat(runtimeInstructions).hasSize(2);
    assertThat(runtimeInstructions.get(0).getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(runtimeInstructions.get(0).getAfterElementId()).isEqualTo("Activity_1");
    assertThat(runtimeInstructions.get(1).getType())
        .isEqualTo(RuntimeInstructionType.STUB_CALL_ACTIVITIES);
    assertThat(runtimeInstructions.get(1).getBpmnProcessIds()).containsExactly("child-a");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidStubCallActivitiesInstructions")
  void shouldRejectInvalidStubCallActivitiesInstruction(
      final String ignoredName, final String runtimeInstructions, final String expectedDetail) {
    // given
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": %s
            }"""
            .formatted(runtimeInstructions);

    // when / then
    postCreateProcessInstance(request)
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo(expectedDetail);
    verify(processInstanceServices, never()).createProcessInstance(any(), any());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("creationTargets")
  void shouldRejectStubCallActivitiesInstructionWithoutIdsForEveryCreationVariant(
      final String ignoredName, final String creationTarget) {
    // given
    final var request =
        """
            {
                %s,
                "runtimeInstructions": [ { "type": "STUB_CALL_ACTIVITIES" } ]
            }"""
            .formatted(creationTarget);

    // when / then
    postCreateProcessInstance(request)
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("No processDefinitionIds provided.");
    verify(processInstanceServices, never()).createProcessInstance(any(), any());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("creationTargets")
  void shouldRejectStubCallActivitiesInstructionWithAwaitCompletion(
      final String ignoredName, final String creationTarget) {
    // given
    final var request =
        """
            {
                %s,
                "awaitCompletion": true,
                "runtimeInstructions": [
                    { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["child-a"] }
                ]
            }"""
            .formatted(creationTarget);

    // when / then
    postCreateProcessInstance(request)
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo(
            "Runtime instruction of type STUB_CALL_ACTIVITIES is not supported when"
                + " awaitCompletion is true.");
    verify(processInstanceServices, never()).createProcessInstanceWithResult(any(), any());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        """
        { "afterElementId": "Activity_1" }""",
        """
        { "type": null, "afterElementId": "Activity_1" }"""
      })
  void shouldTreatRuntimeInstructionWithoutTypeAsTerminate(final String runtimeInstruction) {
    // given
    givenProcessInstanceCreationSucceeds();
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": [ %s ]
            }"""
            .formatted(runtimeInstruction);

    // when
    postCreateProcessInstance(request).expectStatus().isOk();

    // then
    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var runtimeInstructions = createRequestCaptor.getValue().runtimeInstructions();
    assertThat(runtimeInstructions).hasSize(1);
    assertThat(runtimeInstructions.getFirst().getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(runtimeInstructions.getFirst().getAfterElementId()).isEqualTo("Activity_1");
  }

  @Test
  void shouldRejectRuntimeInstructionWithUnknownType() {
    // given
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": [ { "type": "UNKNOWN_INSTRUCTION", "afterElementId": "a" } ]
            }""";

    // when / then
    postCreateProcessInstance(request)
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo(
            "Unsupported runtime instruction type 'UNKNOWN_INSTRUCTION'. Expected one of"
                + " [TERMINATE_PROCESS_INSTANCE, STUB_CALL_ACTIVITIES].");
    verify(processInstanceServices, never()).createProcessInstance(any(), any());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("runtimeInstructionsWithPropertyOfTheOtherVariant")
  void shouldRejectRuntimeInstructionWithPropertyOfTheOtherVariant(
      final String ignoredName, final String runtimeInstruction, final String offendingProperty) {
    // given
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "runtimeInstructions": [ %s ]
            }"""
            .formatted(runtimeInstruction);

    // when / then
    postCreateProcessInstance(request)
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .value(String.class, detail -> assertThat(detail).contains(offendingProperty));
    verify(processInstanceServices, never()).createProcessInstance(any(), any());
  }

  static Stream<Arguments> creationTargets() {
    return Stream.of(
        Arguments.of("by id", "\"processDefinitionId\": \"bpmnProcessId\""),
        Arguments.of("by key", "\"processDefinitionKey\": \"123\""),
        Arguments.of(
            "by version tag",
            "\"processDefinitionId\": \"bpmnProcessId\","
                + " \"processDefinitionVersionTag\": \"release-1\""));
  }

  static Stream<Arguments> invalidStubCallActivitiesInstructions() {
    final var illegalIdDetail =
        "The provided processDefinitionIds contains illegal characters. It must match the pattern"
            + " '^[\\p{L}_][\\p{L}\\p{N}_\\-.]*$'.";
    return Stream.of(
        Arguments.of(
            "missing processDefinitionIds",
            """
            [ { "type": "STUB_CALL_ACTIVITIES" } ]""",
            "No processDefinitionIds provided."),
        Arguments.of(
            "empty processDefinitionIds",
            """
            [ { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": [] } ]""",
            "No processDefinitionIds provided."),
        Arguments.of(
            "blank id",
            """
            [ { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["a", " "] } ]""",
            illegalIdDetail),
        Arguments.of(
            "id that breaks the process definition id pattern",
            """
            [ { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["1abc"] } ]""",
            illegalIdDetail),
        Arguments.of(
            "two stub instructions",
            """
            [ { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["a"] },
              { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["b"] } ]""",
            "Only one runtime instruction of type STUB_CALL_ACTIVITIES is allowed, but got 2."));
  }

  static Stream<Arguments> runtimeInstructionsWithPropertyOfTheOtherVariant() {
    return Stream.of(
        Arguments.of(
            "stub carrying afterElementId",
            """
            { "type": "STUB_CALL_ACTIVITIES", "processDefinitionIds": ["child-a"],
              "afterElementId": "Activity_1" }""",
            "afterElementId"),
        Arguments.of(
            "terminate carrying processDefinitionIds",
            """
            { "type": "TERMINATE_PROCESS_INSTANCE", "afterElementId": "Activity_1",
              "processDefinitionIds": ["child-a"] }""",
            "processDefinitionIds"));
  }

  private void givenProcessInstanceCreationSucceeds() {
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>");
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));
  }

  private ResponseSpec postCreateProcessInstance(final String request) {
    return webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange();
  }

  @Test
  void shouldCreateProcessInstancesWithResultWithProcessDefinitionKey() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123",
                "awaitCompletion": true,
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.awaitCompletion()).isTrue();
  }

  @Test
  void shouldCreateProcessInstancesWithResultWithBpmnProcessIdAndVersion() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "processDefinitionVersion": 1,
                "awaitCompletion": true,
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.version()).isEqualTo(1);
  }

  @Test
  void shouldCreateProcessInstancesWithResultWithBpmnProcessIdWithoutVersion() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "awaitCompletion": true,
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.version()).isEqualTo(-1);
  }

  @Test
  void shouldCreateProcessInstancesWithResultAndCustomRequestTimeout() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123",
                "awaitCompletion": true,
                "requestTimeout": 600000,
                "tenantId": "tenantId"
            }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.awaitCompletion()).isTrue();
    assertThat(capturedRequest.requestTimeout()).isEqualTo(600000L);
  }

  @Test
  void shouldCreateProcessInstancesWithResultAndBusinessId() {
    // given
    final var businessId = "order-12345";
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(456L)
            .setTenantId("<default>")
            .setBusinessId(businessId);

    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {
                "processDefinitionKey": "123",
                "awaitCompletion": true,
                "businessId": "order-12345"
            }""")
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
            {
                "processDefinitionKey":"123",
                "processDefinitionId":"bpmnProcessId",
                "processDefinitionVersion":-1,
                "processInstanceKey":"456",
                "tenantId":"<default>",
                "variables":{},
                "tags":[],
                "businessId":"order-12345",
                "processName": ""
            }""",
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(123L);
    assertThat(capturedRequest.awaitCompletion()).isTrue();
    assertThat(capturedRequest.businessId()).isEqualTo(businessId);
  }

  @Test
  void shouldRejectCreateProcessInstanceWithResultWhenBusinessIdAlreadyExists() {
    // given
    final var businessId = "order-12345";
    final var processDefinitionId = "bpmnProcessId";
    final var rejectionReason =
        "Expected to create instance of process with business id '%s', but an instance with this business id already exists for process definition '%s'"
            .formatted(businessId, processDefinitionId);
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ServiceException(rejectionReason, ServiceException.Status.ALREADY_EXISTS)));

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {
              "processDefinitionId": "bpmnProcessId",
              "awaitCompletion": true,
              "businessId": "order-12345"
            }""")
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.CONFLICT)
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(
            """
            {
                "type":"about:blank",
                "title":"ALREADY_EXISTS",
                "status":409,
                "detail":"Expected to create instance of process with business id '%s', \
            but an instance with this business id already exists for process definition '%s'",
                "instance":"/v2/process-instances"
            }"""
                .formatted(businessId, processDefinitionId),
            JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCreateProcessInstancesIfNoBpmnProcessIdOrProcessDefinitionKeyAreProvided() {
    // given
    final var request =
        """
            {
                "processDefinitionVersion": 1,
                "awaitCompletion": true
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"At least one of [processDefinitionId, processDefinitionKey] is required",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCreateProcessInstancesIfBothBpmnProcessIdOrProcessDefinitionKeyAreProvided() {
    // given
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "processDefinitionKey": "123",
                "processDefinitionVersion": 1
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Only one of [processDefinitionId, processDefinitionKey] is allowed",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldPassAllFieldsOfCreationByVersionTagToService() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("<default>");
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "processDefinitionVersionTag": "release-1",
                "variables": { "foo": "bar" },
                "operationReference": 123,
                "startInstructions": [
                    { "elementId": "Activity_1" }
                ],
                "runtimeInstructions": [
                    { "afterElementId": "Activity_2", "type": "TERMINATE_PROCESS_INSTANCE" }
                ],
                "awaitCompletion": false,
                "fetchVariables": ["foo"],
                "requestTimeout": 456,
                "tags": ["tag1"],
                "businessId": "business-1"
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.versionTag()).isEqualTo("release-1");
    assertThat(capturedRequest.version()).isEqualTo(-1);
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(-1L);
    assertThat(capturedRequest.variables()).isEqualTo(Map.of("foo", "bar"));
    assertThat(capturedRequest.tenantId()).isEqualTo("<default>");
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
    assertThat(capturedRequest.startInstructions()).hasSize(1);
    assertThat(capturedRequest.startInstructions().getFirst().getElementId())
        .isEqualTo("Activity_1");
    assertThat(capturedRequest.runtimeInstructions()).hasSize(1);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getType())
        .isEqualTo(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);
    assertThat(capturedRequest.runtimeInstructions().getFirst().getAfterElementId())
        .isEqualTo("Activity_2");
    assertThat(capturedRequest.awaitCompletion()).isFalse();
    assertThat(capturedRequest.fetchVariables()).containsExactly("foo");
    assertThat(capturedRequest.requestTimeout()).isEqualTo(456L);
    assertThat(capturedRequest.tags()).containsExactly("tag1");
    assertThat(capturedRequest.businessId()).isEqualTo("business-1");
  }

  @Test
  void shouldCreateProcessInstancesWithVersionTagForTenant() {
    // given
    when(multiTenancyCfg.isChecksEnabled()).thenReturn(true);
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("tenantId");

    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_NON_DEFAULT_TENANT);
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
        {
            "processDefinitionId": "bpmnProcessId",
            "processDefinitionVersionTag": "release-1",
            "tenantId": "tenantId"
        }""";

    // when / then
    final ResponseSpec response =
        webClient
            .post()
            .uri(PROCESS_INSTANCES_START_URL)
            .accept(MediaType.APPLICATION_JSON)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request)
            .exchange()
            .expectStatus()
            .isOk();

    response
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(EXPECTED_START_RESPONSE, JsonCompareMode.STRICT);

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.versionTag()).isEqualTo("release-1");
    assertThat(capturedRequest.version()).isEqualTo(-1);
    assertThat(capturedRequest.processDefinitionKey()).isEqualTo(-1L);
    assertThat(capturedRequest.tenantId()).isEqualTo("tenantId");
  }

  @Test
  void shouldCreateProcessInstancesWithResultWithBpmnProcessIdAndVersionTag() {
    // given
    final var mockResponse =
        new ProcessInstanceResultRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("<default>");
    when(processInstanceServices.createProcessInstanceWithResult(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "processDefinitionVersionTag": "release-1",
                "awaitCompletion": true
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .createProcessInstanceWithResult(createRequestCaptor.capture(), any());
    final var capturedRequest = createRequestCaptor.getValue();
    assertThat(capturedRequest.bpmnProcessId()).isEqualTo("bpmnProcessId");
    assertThat(capturedRequest.versionTag()).isEqualTo("release-1");
    assertThat(capturedRequest.version()).isEqualTo(-1);
  }

  @Test
  void shouldCreateProcessInstancesWithProcessDefinitionKeyAndIgnoredVersion() {
    // given
    final var mockResponse =
        new ProcessInstanceCreationRecord()
            .setProcessDefinitionKey(123L)
            .setBpmnProcessId("bpmnProcessId")
            .setProcessInstanceKey(123L)
            .setTenantId("<default>");
    when(processInstanceServices.createProcessInstance(
            any(ProcessInstanceCreateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(mockResponse));

    final var request =
        """
            {
                "processDefinitionKey": "123",
                "processDefinitionVersion": 1
            }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices).createProcessInstance(createRequestCaptor.capture(), any());
    assertThat(createRequestCaptor.getValue().processDefinitionKey()).isEqualTo(123L);
    assertThat(createRequestCaptor.getValue().versionTag()).isNull();
  }

  @ParameterizedTest
  @MethodSource("invalidVersionTagRequests")
  void shouldRejectCreateProcessInstancesWithInvalidVersionTagCombination(
      final String request, final String expectedDetail) {
    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo(expectedDetail);
  }

  static Stream<Arguments> invalidVersionTagRequests() {
    return Stream.of(
        Arguments.of(
            """
            {"processDefinitionKey": "123", "processDefinitionVersionTag": "release-1"}""",
            "Only one of [processDefinitionKey, processDefinitionVersionTag] is allowed"),
        Arguments.of(
            """
            {"processDefinitionId": "bpmnProcessId", "processDefinitionVersion": 1,
             "processDefinitionVersionTag": "release-1"}""",
            "Only one of [processDefinitionVersion, processDefinitionVersionTag] is allowed"),
        Arguments.of(
            """
            {"processDefinitionVersionTag": "release-1"}""",
            "processDefinitionVersionTag can only be set when using processDefinitionId"),
        Arguments.of(
            """
            {"processDefinitionId": "bpmnProcessId", "processDefinitionVersionTag": ""}""",
            "No processDefinitionVersionTag provided."),
        Arguments.of(
            """
            {"processDefinitionId": "bpmnProcessId", "processDefinitionVersionTag": "  "}""",
            "No processDefinitionVersionTag provided."));
  }

  @Test
  void shouldRejectCreateProcessInstancesIfOperationReferenceIsNotValid() {
    // given
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "operationReference": -1
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-1' but must be > 0.",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldCancelProcessInstance() {
    // given
    when(processInstanceServices.cancelProcessInstance(
            any(ProcessInstanceCancelRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    final var request =
        """
            {
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(CANCEL_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .cancelProcessInstance(cancelRequestCaptor.capture(), any());
    final var capturedRequest = cancelRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldCancelProcessInstanceWithNoBody() {
    // given
    when(processInstanceServices.cancelProcessInstance(
            any(ProcessInstanceCancelRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    // when/then
    webClient
        .post()
        .uri(CANCEL_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .cancelProcessInstance(cancelRequestCaptor.capture(), any());
    final var capturedRequest = cancelRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isNull();
  }

  @Test
  void shouldDeleteResourceWithEmptyBody() {
    // given
    when(processInstanceServices.cancelProcessInstance(
            any(ProcessInstanceCancelRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    final var request =
        """
            {}""";

    // when/then
    webClient
        .post()
        .uri(CANCEL_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .cancelProcessInstance(cancelRequestCaptor.capture(), any());
    final var capturedRequest = cancelRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isNull();
  }

  @Test
  void shouldRejectCancelProcessInstanceWithOperationReferenceNotValid() {
    // given
    final var request =
        """
            {
              "operationReference": -123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-123' but must be > 0.",
                "instance":"/v2/process-instances/1/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri(CANCEL_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldSuspendProcessInstance() {
    // given
    when(processInstanceServices.suspendProcessInstance(
            any(ProcessInstanceSuspendRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    final var request =
        """
            {
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(SUSPEND_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .suspendProcessInstance(suspendRequestCaptor.capture(), any());
    final var capturedRequest = suspendRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldSuspendProcessInstanceWithNoBody() {
    // given
    when(processInstanceServices.suspendProcessInstance(
            any(ProcessInstanceSuspendRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    // when/then
    webClient
        .post()
        .uri(SUSPEND_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .suspendProcessInstance(suspendRequestCaptor.capture(), any());
    final var capturedRequest = suspendRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isNull();
  }

  @Test
  void shouldRejectSuspendProcessInstanceWithOperationReferenceNotValid() {
    // given
    final var request =
        """
            {
              "operationReference": -123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-123' but must be > 0.",
                "instance":"/v2/process-instances/1/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri(SUSPEND_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldResumeProcessInstance() {
    // given
    when(processInstanceServices.resumeProcessInstance(
            any(ProcessInstanceResumeRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    final var request =
        """
            {
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(RESUME_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .resumeProcessInstance(resumeRequestCaptor.capture(), any());
    final var capturedRequest = resumeRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldResumeProcessInstanceWithNoBody() {
    // given
    when(processInstanceServices.resumeProcessInstance(
            any(ProcessInstanceResumeRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceRecord()));

    // when/then
    webClient
        .post()
        .uri(RESUME_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .resumeProcessInstance(resumeRequestCaptor.capture(), any());
    final var capturedRequest = resumeRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.operationReference()).isNull();
  }

  @Test
  void shouldRejectResumeProcessInstanceWithOperationReferenceNotValid() {
    // given
    final var request =
        """
            {
              "operationReference": -123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-123' but must be > 0.",
                "instance":"/v2/process-instances/1/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri(RESUME_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldReturnGatewayTimeoutWhenCancelProcessInstanceTimesOut() {
    // given
    when(processInstanceServices.cancelProcessInstance(
            any(ProcessInstanceCancelRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                ErrorMapper.mapError(new TimeoutException("Task listener blocked cancellation"))));

    // when / then
    webClient
        .post()
        .uri(CANCEL_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.title")
        .isEqualTo("DEADLINE_EXCEEDED")
        .jsonPath("$.detail")
        .isEqualTo("Expected to handle request, but request timed out between gateway and broker")
        .jsonPath("$.status")
        .isEqualTo(504);
  }

  @Test
  void shouldMigrateProcessInstance() {
    // given
    when(processInstanceServices.migrateProcessInstance(
            any(ProcessInstanceMigrateRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceMigrationRecord()));

    final var request =
        """
            {
              "targetProcessDefinitionKey": "123456",
              "mappingInstructions": [
                {
                  "sourceElementId": "sourceElementId1",
                  "targetElementId": "targetElementId1"
                },
                {
                  "sourceElementId": "sourceElementId2",
                  "targetElementId": "targetElementId2"
                }
              ],
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .migrateProcessInstance(migrateRequestCaptor.capture(), any());
    final var capturedRequest = migrateRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.targetProcessDefinitionKey()).isEqualTo(123456);
    assertThat(capturedRequest.mappingInstructions()).isNotEmpty();
    assertThat(capturedRequest.mappingInstructions().size()).isEqualTo(2);
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldRejectMigrateProcessInstanceWithTargetProcessDefinitionKey() {
    // given
    final var request =
        """
            {
              "mappingInstructions": [
                {
                  "sourceElementId": "sourceElementId1",
                  "targetElementId": "targetElementId1"
                },
                {
                  "sourceElementId": "sourceElementId2",
                  "targetElementId": "targetElementId2"
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No targetProcessDefinitionKey provided.",
                "instance":"/v2/process-instances/1/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstanceWithMappingInstructionsNull() {
    // given
    final var request =
        """
            {
              "targetProcessDefinitionKey": "123456",
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No mappingInstructions provided.",
                "instance":"/v2/process-instances/1/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldAssignProcessInstanceBusinessId() {
    // given
    when(processInstanceServices.assignProcessInstanceBusinessId(
            any(AssignProcessInstanceBusinessIdRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceBusinessIdRecord()));

    final var request =
        """
            {
              "businessId": "order-12345"
            }""";

    // when/then
    webClient
        .post()
        .uri(ASSIGN_BUSINESS_ID_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .assignProcessInstanceBusinessId(assignBusinessIdRequestCaptor.capture(), any());
    final var capturedRequest = assignBusinessIdRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.businessId()).isEqualTo("order-12345");
  }

  @Test
  void shouldRejectAssignProcessInstanceBusinessIdWithoutBusinessId() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No businessId provided.",
                "instance":"/v2/process-instances/1/business-id-assignment"
             }""";

    // when / then
    webClient
        .post()
        .uri(ASSIGN_BUSINESS_ID_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectAssignProcessInstanceBusinessIdWithBlankBusinessId() {
    // given
    final var request =
        """
            {
              "businessId": "   "
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No businessId provided.",
                "instance":"/v2/process-instances/1/business-id-assignment"
             }""";

    // when / then
    webClient
        .post()
        .uri(ASSIGN_BUSINESS_ID_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldMapNotFoundWhenAssigningBusinessIdToUnknownProcessInstance() {
    // given
    final var rejectionReason =
        "Expected to assign a business id to process instance with key '1', but no such process instance was found";
    when(processInstanceServices.assignProcessInstanceBusinessId(
            any(AssignProcessInstanceBusinessIdRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ServiceException(rejectionReason, ServiceException.Status.NOT_FOUND)));

    final var request =
        """
            {
              "businessId": "order-12345"
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"NOT_FOUND",
                "status":404,
                "detail":"%s",
                "instance":"/v2/process-instances/1/business-id-assignment"
             }"""
            .formatted(rejectionReason);

    // when / then
    webClient
        .post()
        .uri(ASSIGN_BUSINESS_ID_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldMapConflictWhenProcessInstanceNotEligibleForBusinessIdAssignment() {
    // given
    final var rejectionReason =
        "Expected to assign a business id to process instance with key '1', but it already has a business id assigned";
    when(processInstanceServices.assignProcessInstanceBusinessId(
            any(AssignProcessInstanceBusinessIdRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ServiceException(rejectionReason, ServiceException.Status.INVALID_STATE)));

    final var request =
        """
            {
              "businessId": "order-12345"
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_STATE",
                "status":409,
                "detail":"%s",
                "instance":"/v2/process-instances/1/business-id-assignment"
             }"""
            .formatted(rejectionReason);

    // when / then
    webClient
        .post()
        .uri(ASSIGN_BUSINESS_ID_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.CONFLICT)
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstanceWithMappingInstructionsEmpty() {
    // given
    final var request =
        """
            {
              "targetProcessDefinitionKey": "123456",
              "mappingInstructions": [],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No mappingInstructions provided.",
                "instance":"/v2/process-instances/1/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstanceWithMappingInstructionsNotValid() {
    // given
    final var request =
        """
            {
              "targetProcessDefinitionKey": "123456",
              "mappingInstructions": [
                {
                  "sourceElementId": "sourceElementId1",
                  "targetElementId": "targetElementId1"
                },
                {
                  "sourceElementId": "sourceElementId2"
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"All [sourceElementId, targetElementId] are required.",
                "instance":"/v2/process-instances/1/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstanceWithOperationReferenceNotValid() {
    // given
    final var request =
        """
            {
              "targetProcessDefinitionKey": "123456",
              "mappingInstructions": [
                {
                  "sourceElementId": "sourceElementId1",
                  "targetElementId": "targetElementId1"
                },
                {
                  "sourceElementId": "sourceElementId2",
                  "targetElementId": "targetElementId2"
                }
              ],
              "operationReference": -123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-123' but must be > 0.",
                "instance":"/v2/process-instances/1/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri(MIGRATE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldModifyProcessInstance() {
    // given
    when(processInstanceServices.modifyProcessInstance(
            any(ProcessInstanceModifyRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceModificationRecord()));

    final var variables = new UnsafeBuffer(MsgPackConverter.convertToMsgPack(Map.of("foo", "bar")));
    final var expectedMappedRequest =
        new ProcessInstanceModifyRequest(
            1L,
            List.of(
                new ProcessInstanceModificationActivateInstruction()
                    .setElementId("elementId")
                    .setAncestorScopeKey(123456L)
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)
                            .setElementId("variableScopeId"))
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)),
                new ProcessInstanceModificationActivateInstruction()
                    .setElementId("elementId2")
                    .setAncestorScopeKey(654321L),
                new ProcessInstanceModificationActivateInstruction()
                    .setElementId("elementId3")
                    .setAncestorScopeKey(-1L)
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)
                            .setElementId("variableScopeId"))
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)),
                new ProcessInstanceModificationActivateInstruction()
                    .setElementId("elementId4")
                    .setAncestorScopeKey(-1L)),
            List.of(
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId")
                    .setTargetElementId("targetElementId")
                    .setAncestorScopeKey(123456L)
                    .setInferAncestorScopeFromSourceHierarchy(false)
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)
                            .setElementId("variableScopeId"))
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId2")
                    .setTargetElementId("targetElementId2")
                    .setAncestorScopeKey(654321L)
                    .setInferAncestorScopeFromSourceHierarchy(false),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId3")
                    .setTargetElementId("targetElementId3")
                    .setAncestorScopeKey(-1L)
                    .setInferAncestorScopeFromSourceHierarchy(false),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId4")
                    .setTargetElementId("targetElementId4")
                    .setAncestorScopeKey(-1L)
                    .setInferAncestorScopeFromSourceHierarchy(true),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId4b")
                    .setTargetElementId("targetElementId4b")
                    .setAncestorScopeKey(-1L)
                    .setUseSourceParentKeyAsAncestorScopeKey(true),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId5")
                    .setTargetElementId("targetElementId5")
                    .setAncestorScopeKey(-1L)
                    .setInferAncestorScopeFromSourceHierarchy(false),
                new ProcessInstanceModificationMoveInstruction()
                    .setSourceElementId("sourceElementId6")
                    .setTargetElementId("targetElementId6")
                    .setAncestorScopeKey(-1L)
                    .setInferAncestorScopeFromSourceHierarchy(false)
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables)
                            .setElementId("variableScopeId"))
                    .addVariableInstruction(
                        new ProcessInstanceModificationVariableInstruction()
                            .setVariables(variables))),
            List.of(
                new ProcessInstanceModificationTerminateInstruction()
                    .setElementInstanceKey(123456L),
                new ProcessInstanceModificationTerminateInstruction().setElementId("elementId")),
            123L);

    final var request =
        """
            {
              "activateInstructions": [
                {
                  "elementId": "elementId",
                  "ancestorElementInstanceKey": "123456",
                  "variableInstructions": [
                    {
                      "variables": {
                        "foo": "bar"
                      },
                      "scopeId": "variableScopeId"
                    },
                    {
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ]
                },
                {
                  "elementId": "elementId2",
                  "ancestorElementInstanceKey": "654321"
                },
                {
                  "elementId": "elementId3",
                  "variableInstructions": [
                    {
                      "variables": {
                        "foo": "bar"
                      },
                      "scopeId": "variableScopeId"
                    },
                    {
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ]
                },
                {
                  "elementId": "elementId4"
                }
              ],
              "moveInstructions": [
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId"
                  },
                  "targetElementId": "targetElementId",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "direct",
                    "ancestorElementInstanceKey": "123456"
                  },
                  "variableInstructions": [
                    {
                      "variables": {
                        "foo": "bar"
                      },
                      "scopeId": "variableScopeId"
                    },
                    {
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ]
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId2"
                  },
                  "targetElementId": "targetElementId2",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "direct",
                    "ancestorElementInstanceKey": "654321"
                  }
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId3"
                  },
                  "targetElementId": "targetElementId3",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "direct"
                  }
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId4"
                  },
                  "targetElementId": "targetElementId4",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "inferred"
                  }
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId4b"
                  },
                  "targetElementId": "targetElementId4b",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "sourceParent"
                  }
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId5"
                  },
                  "targetElementId": "targetElementId5"
                },
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "sourceElementId6"
                  },
                  "targetElementId": "targetElementId6",
                  "variableInstructions": [
                    {
                      "variables": {
                        "foo": "bar"
                      },
                      "scopeId": "variableScopeId"
                    },
                    {
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ]
                }
              ],
              "terminateInstructions": [
                {
                  "elementInstanceKey": "123456"
                },
                {
                  "elementId": "elementId"
                }
              ],
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .modifyProcessInstance(modifyRequestCaptor.capture(), any());
    assertThat(modifyRequestCaptor.getValue()).isEqualTo(expectedMappedRequest);
  }

  @Test
  void shouldModifyProcessInstanceWithOnlyTerminateInstructions() {
    // given
    when(processInstanceServices.modifyProcessInstance(
            any(ProcessInstanceModifyRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceModificationRecord()));

    final var request =
        """
            {
              "terminateInstructions": [
                {
                  "elementInstanceKey": "123456"
                },
                {
                  "elementId": "elementId"
                }
              ],
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .modifyProcessInstance(modifyRequestCaptor.capture(), any());
    final var capturedRequest = modifyRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.activateInstructions()).isEmpty();
    assertThat(capturedRequest.moveInstructions()).isEmpty();
    assertThat(capturedRequest.terminateInstructions()).hasSize(2);
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldModifyProcessInstanceWithOnlyActivateInstructions() {
    // given
    when(processInstanceServices.modifyProcessInstance(
            any(ProcessInstanceModifyRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceModificationRecord()));

    final var request =
        """
            {
              "activateInstructions": [
                {
                  "elementId": "elementId",
                  "ancestorElementInstanceKey": "123456"
                },
                {
                  "elementId": "elementId2",
                  "ancestorElementInstanceKey": "654321"
                }
              ],
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .modifyProcessInstance(modifyRequestCaptor.capture(), any());
    final var capturedRequest = modifyRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.activateInstructions()).hasSize(2);
    assertThat(capturedRequest.moveInstructions()).isEmpty();
    assertThat(capturedRequest.terminateInstructions()).isEmpty();
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldModifyProcessInstanceWithOnlyMoveInstructions() {
    // given
    when(processInstanceServices.modifyProcessInstance(
            any(ProcessInstanceModifyRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(new ProcessInstanceModificationRecord()));

    final var request =
        """
            {
              "moveInstructions": [
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "elementId"
                  },
                  "targetElementId": "elementId2"
                }
              ],
              "operationReference": 123
            }""";

    // when/then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();

    Mockito.verify(processInstanceServices)
        .modifyProcessInstance(modifyRequestCaptor.capture(), any());
    final var capturedRequest = modifyRequestCaptor.getValue();
    assertThat(capturedRequest.processInstanceKey()).isEqualTo(1);
    assertThat(capturedRequest.activateInstructions()).isEmpty();
    assertThat(capturedRequest.moveInstructions()).hasSize(1);
    assertThat(capturedRequest.terminateInstructions()).isEmpty();
    assertThat(capturedRequest.operationReference()).isEqualTo(123L);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithActivateInstructionsElementNull() {
    // given
    final var request =
        """
            {
              "activateInstructions": [
                {
                  "ancestorElementInstanceKey": "123456"
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No elementId provided.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithVariableInstructionsElementNull() {
    // given
    final var request =
        """
            {
              "activateInstructions": [
                {
                  "elementId": "elementId",
                  "variableInstructions": [
                    {
                      "scopeId": "scopeId"
                    }
                  ]
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No variables provided.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithVariableInstructionsElementNullOnMove() {
    // given
    final var request =
        """
            {
              "moveInstructions": [
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "elementId"
                  },
                  "targetElementId": "elementId2",
                  "variableInstructions": [
                    {
                      "scopeId": "scopeId"
                    }
                  ]
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No variables provided.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithTerminateInstructionsNoElement() {
    // given
    final var request =
        """
            {
              "terminateInstructions": [
                {}
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"At least one of [elementId, elementInstanceKey] is required.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithTerminateInstructionsTooManyElements() {
    // given
    final var request =
        """
            {
              "terminateInstructions": [
                {
                  "elementId": "elementId",
                  "elementInstanceKey": "123456"
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Only one of [elementId, elementInstanceKey] is allowed.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithMoveInstructionsUnexpectedAncestorScopeType() {
    // given
    final var request =
        """
            {
              "moveInstructions": [
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "elementId"
                  },
                  "targetElementId": "elementId2",
                  "ancestorScopeInstruction": {
                    "ancestorScopeType": "unknown"
                  }
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail": "Cannot map value 'unknown' for type 'ancestorScopeInstruction'. \
            Use any of the following values: [direct, inferred, sourceParent]",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithMoveInstructionsTargetElementNull() {
    // given
    final var request =
        """
            {
              "moveInstructions": [
                {
                  "sourceElementInstruction": {
                    "sourceType": "byId",
                    "sourceElementId": "elementId"
                  }
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail": "No targetElementId provided.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithMoveInstructionsSourceElementNull() {
    // given
    final var request =
        """
            {
              "moveInstructions": [
                {
                  "targetElementId": "elementId"
                }
              ],
              "operationReference": 123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail": "No sourceElementInstruction provided.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstanceWithOperationReferenceNotValid() {
    // given
    final var request =
        """
            {
              "activateInstructions": [
                {
                  "elementId": "elementId",
                  "variableInstructions": [
                    {
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ],
                  "ancestorElementInstanceKey": "123456"
                },
                {
                  "elementId": "elementId2",
                  "ancestorElementInstanceKey": "654321"
                }
              ],
              "terminateInstructions": [
                {
                  "elementInstanceKey": "123456"
                },
                {
                  "elementInstanceKey": "654321"
                }
              ],
              "operationReference": -123
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for operationReference is '-123' but must be > 0.",
                "instance":"/v2/process-instances/1/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri(MODIFY_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldResolveProcessInstanceIncidentsWithoutContentType() {
    // given
    final long processInstanceKey = 123L;
    final var record =
        new BatchOperationCreationRecord()
            .setBatchOperationKey(456L)
            .setBatchOperationType(BatchOperationType.RESOLVE_INCIDENT);

    when(processInstanceServices.resolveProcessInstanceIncidents(eq(processInstanceKey), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/{processInstanceKey}/incident-resolution", processInstanceKey)
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
                {"batchOperationKey":"456","batchOperationType":"RESOLVE_INCIDENT"}
              """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices).resolveProcessInstanceIncidents(eq(processInstanceKey), any());
  }

  @Test
  void shouldCancelProcessInstanceBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);

    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter":
               {
                  "processDefinitionId": "test-process-definition-id"
                }
            }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"CANCEL_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldSuspendProcessInstancesBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.SUSPEND_PROCESS_INSTANCE);

    when(processInstanceServices.suspendProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter":
               {
                  "processDefinitionId": "test-process-definition-id"
                }
            }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"SUSPEND_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .suspendProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldResumeProcessInstancesBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(456L);
    record.setBatchOperationType(BatchOperationType.RESUME_PROCESS_INSTANCE);

    when(processInstanceServices.resumeProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter":
               {
                  "processDefinitionId": "test-process-definition-id"
                }
            }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"456","batchOperationType":"RESUME_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .resumeProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldModifyProcessInstanceBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MODIFY_PROCESS_INSTANCE);

    when(processInstanceServices.modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter": {
                "processDefinitionId": "test-process-definition-id"
              },
              "moveInstructions": [
                {
                  "sourceElementId": "source1",
                  "targetElementId": "target1"
                }
              ]
            }
            """;

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"MODIFY_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any());
  }

  @Test
  void shouldAcceptModifyProcessInstanceBatchOperationWithNonActiveStateInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MODIFY_PROCESS_INSTANCE);

    when(processInstanceServices.modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter": {
                "$or": [
                  {"state": "SUSPENDED"},
                  {"state": "COMPLETED", "hasIncident": true}
                ]
              },
              "moveInstructions": [
                {
                  "sourceElementId": "source1",
                  "targetElementId": "target1"
                }
              ]
            }
            """;

    // when / then - states in $or branches are narrowed, not validated
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any());
  }

  @Test
  void shouldRejectModifyProcessInstanceBatchOperationWithNonActiveState() {
    // given
    final var request =
        """
            {
              "filter": {
                "state": "COMPLETED"
              },
              "moveInstructions": [
                {
                  "sourceElementId": "source1",
                  "targetElementId": "target1"
                }
              ]
            }
            """;

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any());
  }

  @Test
  void shouldRejectModifyProcessInstanceBatchOperationWithNonActiveStateInListButNotInOrFilter() {
    // given
    final var request =
        """
            {
              "filter": {
                "state": {"$in": ["ACTIVE", "TERMINATED"]},
                "$or": [
                  {"state": "SUSPENDED"},
                  {"state": "COMPLETED", "hasIncident": true}
                ]
              },
              "moveInstructions": [
                {
                  "sourceElementId": "source1",
                  "targetElementId": "target1"
                }
              ]
            }
            """;

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'TERMINATED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .modifyProcessInstancesBatchOperation(
            any(ProcessInstanceModifyBatchOperationRequest.class), any());
  }

  @Test
  public void shouldGetElementStatistics() {
    // given
    final long processInstanceKey = 1L;
    final var stats = List.of(new ProcessFlowNodeStatisticsEntity("node1", 1L, 1L, 1L, 1L));
    when(processInstanceServices.elementStatistics(eq(processInstanceKey), any()))
        .thenReturn(stats);
    final var response =
        """
            {"items":[
              {
                "elementId": "node1",
                "active": 1,
                "canceled": 1,
                "incidents": 1,
                "completed": 1
              }
            ]}""";

    // when / then
    webClient
        .get()
        .uri(
            "%s/%d/statistics/element-instances"
                .formatted(PROCESS_INSTANCES_START_URL, processInstanceKey))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(response, JsonCompareMode.STRICT);

    verify(processInstanceServices).elementStatistics(eq(processInstanceKey), any());
  }

  @Test
  void shouldResolveIncidentsBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.RESOLVE_INCIDENT);

    when(processInstanceServices.resolveIncidentsBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter":
               {
                  "processDefinitionId": "test-process-definition-id"
                }
            }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"RESOLVE_INCIDENT"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .resolveIncidentsBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptResolveIncidentsBatchOperationWithNonActiveStateInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.RESOLVE_INCIDENT);

    when(processInstanceServices.resolveIncidentsBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter": {
                "$or": [
                  {"state": "COMPLETED"},
                  {"state": "SUSPENDED", "hasIncident": true}
                ]
              }
            }""";

    // when / then - states in $or branches are narrowed, not validated
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .resolveIncidentsBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldRejectResolveIncidentsBatchOperationWithNonActiveState() {
    // given
    final var request =
        """
            {
              "filter": {
                "state": {"$in": ["ACTIVE", "COMPLETED"]}
              }
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/incident-resolution"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .resolveIncidentsBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldMigrateProcessInstancesBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MIGRATE_PROCESS_INSTANCE);

    when(processInstanceServices.migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
           {
            "filter": {
              "processDefinitionId": "test-process-definition-id"
            },
            "migrationPlan": {
                "targetProcessDefinitionKey": "123",
                "mappingInstructions": [
                  {
                    "sourceElementId": "a",
                    "targetElementId": "b"
                  }
                ]
              }
           }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"MIGRATE_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any());
  }

  @Test
  void shouldAcceptMigrateProcessInstancesBatchOperationWithNonActiveStateInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MIGRATE_PROCESS_INSTANCE);

    when(processInstanceServices.migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
           {
            "filter": {
              "$or": [
                {"state": "SUSPENDED"},
                {"state": "COMPLETED", "hasIncident": true}
              ]
            },
            "migrationPlan": {
                "targetProcessDefinitionKey": "123",
                "mappingInstructions": [
                  {
                    "sourceElementId": "a",
                    "targetElementId": "b"
                  }
                ]
              }
           }""";

    // when / then - states in $or branches are narrowed, not validated
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any());
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithNonActiveState() {
    // given
    final var request =
        """
           {
            "filter": {
              "state": "COMPLETED"
            },
            "migrationPlan": {
                "targetProcessDefinitionKey": "123",
                "mappingInstructions": [
                  {
                    "sourceElementId": "a",
                    "targetElementId": "b"
                  }
                ]
              }
           }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any());
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithNonActiveStateInListButNotInOrFilter() {
    // given
    final var request =
        """
           {
            "filter": {
              "state": {"$in": ["ACTIVE", "TERMINATED"]},
              "$or": [
                {"state": "SUSPENDED"},
                {"state": "COMPLETED", "hasIncident": true}
              ]
            },
            "migrationPlan": {
                "targetProcessDefinitionKey": "123",
                "mappingInstructions": [
                  {
                    "sourceElementId": "a",
                    "targetElementId": "b"
                  }
                ]
              }
           }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'TERMINATED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any());
  }

  @Test
  public void shouldGetSequenceFlows() {
    // given
    final long processInstanceKey = 1L;
    final var sequenceFlows =
        List.of(
            new SequenceFlowEntity("pi1_sequenceFlow1", "node1", 1L, 37L, 1L, "pd1", "<default>"));
    when(processInstanceServices.sequenceFlows(eq(processInstanceKey), any()))
        .thenReturn(sequenceFlows);
    final var response =
        """
            {"items":[
              {
                "sequenceFlowId": "pi1_sequenceFlow1",
                "processInstanceKey": "1",
                "rootProcessInstanceKey": "37",
                "processDefinitionKey": "1",
                "processDefinitionId": "pd1",
                "elementId": "node1",
                "tenantId": "<default>"
              }
            ]}""";

    // when / then
    webClient
        .get()
        .uri("%s/%d/sequence-flows".formatted(PROCESS_INSTANCES_START_URL, processInstanceKey))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(response, JsonCompareMode.STRICT);

    verify(processInstanceServices).sequenceFlows(eq(processInstanceKey), any());
  }

  @Test
  public void shouldReturnWaitStateStatistics() {
    // given
    final long processInstanceKey = 1L;
    when(processInstanceServices.waitStateStatistics(eq(processInstanceKey), any()))
        .thenReturn(List.of(new WaitStateStatisticsEntity("task-a", 7L)));
    final var response =
        """
            {"items":[
              {
                "elementId": "task-a",
                "waitingCount": 7
              }
            ]}""";

    // when / then
    webClient
        .get()
        .uri(
            "%s/%d/statistics/wait-states"
                .formatted(PROCESS_INSTANCES_START_URL, processInstanceKey))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(response, JsonCompareMode.STRICT);

    verify(processInstanceServices).waitStateStatistics(eq(processInstanceKey), any());
  }

  @Test
  public void shouldReturn404ForUnknownProcessInstanceWaitStateStatistics() {
    // given
    final long processInstanceKey = 1L;
    when(processInstanceServices.waitStateStatistics(eq(processInstanceKey), any()))
        .thenThrow(
            new ServiceException(
                "Process Instance with key '1' not found", ServiceException.Status.NOT_FOUND));

    final var expectedBody =
        """
            {
                "type": "about:blank",
                "title": "NOT_FOUND",
                "status": 404,
                "detail": "Process Instance with key '1' not found",
                "instance": "/v2/process-instances/1/statistics/wait-states"
            }""";

    // when / then
    webClient
        .get()
        .uri(
            "%s/%d/statistics/wait-states"
                .formatted(PROCESS_INSTANCES_START_URL, processInstanceKey))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  public void shouldGetProcessInstanceIncidents() {
    // given
    final long processInstanceKey = 1L;
    final var queryResult =
        new SearchQueryResult.Builder<IncidentEntity>()
            .total(1)
            .items(
                List.of(
                    new IncidentEntity(
                        2251799814751259L,
                        2251799814751221L,
                        "def_id",
                        2251799814751255L,
                        3751799814751237L,
                        ErrorType.FORM_NOT_FOUND,
                        "Form not found",
                        "Activity_07rrek1",
                        2251799814751258L,
                        OffsetDateTime.parse("2025-05-23T17:41:24.406Z"),
                        IncidentState.ACTIVE,
                        1L,
                        "<default>",
                        1001)))
            .startCursor("<cursor before>")
            .endCursor("<cursor after>")
            .build();
    final var query = new IncidentQuery.Builder().build();
    when(processInstanceServices.searchIncidents(eq(processInstanceKey), eq(query), any()))
        .thenReturn(queryResult);
    final var expectedResponse =
        """
    {
        "items": [
            {
                "processDefinitionId": "def_id",
                "errorType": "FORM_NOT_FOUND",
                "errorMessage": "Form not found",
                "elementId": "Activity_07rrek1",
                "creationTime": "2025-05-23T17:41:24.406Z",
                "state": "ACTIVE",
                "tenantId": "<default>",
                "incidentKey": "2251799814751259",
                "processDefinitionKey": "2251799814751221",
                "processInstanceKey": "2251799814751255",
                "rootProcessInstanceKey": "3751799814751237",
                "elementInstanceKey": "2251799814751258",
                "jobKey": "1",
                "storageOrdinal": 1001
            }
        ],
        "page": {
            "totalItems": 1,
            "startCursor": "<cursor before>",
            "endCursor": "<cursor after>",
            "hasMoreTotalItems": false
        }
    }""";

    // when / then
    webClient
        .post()
        .uri("%s/%d/incidents/search".formatted(PROCESS_INSTANCES_START_URL, processInstanceKey))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(expectedResponse, JsonCompareMode.STRICT);

    verify(processInstanceServices).searchIncidents(eq(processInstanceKey), eq(query), any());
  }

  @Test
  void shouldRejectCancelProcessInstanceBatchOperationWithNoRequestBody() {
    // given
    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Required request body is missing",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCancelProcessInstanceBatchOperationWithEmptyRequestBody() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @ValueSource(strings = {"[{}]", "[null]", "[{}, null]", "[{}, {}]"})
  void shouldRejectCancelProcessInstanceBatchOperationWhenOrHasNoBranchWithCriteria(
      final String orBranches) {
    // given - an OR without any criterion matches every instance, like an empty filter does
    final var request =
        """
        {
          "filter": { "$or": %s }
        }"""
            .formatted(orBranches);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCancelProcessInstanceBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {}
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"cancellation", "suspension", "resumption", "incident-resolution", "deletion"})
  void shouldRejectProcessInstanceBatchOperationWhenFilterHasOnlyAnEmptyInList(
      final String operation) {
    // given - an empty $in list is dropped on mapping, leaving a filter without criteria
    final var request =
        """
        {
          "filter": {
            "processDefinitionKey": { "$in": [] }
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processDefinitionKey' must contain at least one value.",
                "instance":"/v2/process-instances/%s"
             }"""
            .formatted(operation);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/" + operation)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @MethodSource("keyFiltersWithoutUsableOperator")
  void shouldRejectProcessInstanceBatchOperationWhenAKeyFilterHasNoUsableValue(
      final String keyFilter) {
    // given - the mapping drops an empty list, which would widen the batch
    final var request =
        """
        {
          "filter": {
            "processDefinitionKey": %s
          }
        }"""
            .formatted(keyFilter);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processDefinitionKey' must contain at least one value.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "tenantId",
        "state",
        "startDate",
        "processDefinitionVersion",
        "processDefinitionId"
      })
  void shouldRejectProcessInstanceBatchOperationWhenAnotherFilterPropertyHasNoUsableValue(
      final String property) {
    // given - the empty list is dropped for any property type, also next to a valid property
    final var request =
        """
        {
          "filter": {
            "processInstanceKey": { "$eq": "1" },
            "%s": { "$in": [] }
          }
        }"""
            .formatted(property);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property '%s' must contain at least one value.",
                "instance":"/v2/process-instances/cancellation"
             }"""
            .formatted(property);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectProcessInstanceBatchOperationWhenAnOrBranchHasAnEmptyInList() {
    // given - "by definition OR by instance" with nothing selected in either list; the empty
    // branches would be dropped and every active instance would be selected
    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "$or": [
              { "processDefinitionKey": { "$in": [] } },
              { "processInstanceKey": { "$in": [] } }
            ]
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processDefinitionKey' must contain at least one value. The filter property 'processInstanceKey' must contain at least one value.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectProcessInstanceBatchOperationWhenAnEmptyInListSitsNextToOtherCriteria() {
    // given - the empty $in list would be dropped, widening the batch to every active instance
    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "processInstanceKey": { "$in": [] }
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processInstanceKey' must contain at least one value.",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @MethodSource("keyFiltersHoldingNull")
  void shouldRejectProcessInstanceBatchOperationWhenAKeyListHoldsNull(final String keyFilter) {
    // given - a null drops the whole list on mapping, so the sibling operator alone would select
    // every instance (an $exists: true matches all, a $neq all but one)
    final var request =
        """
        {
          "filter": {
            "processInstanceKey": %s
          }
        }"""
            .formatted(keyFilter);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(
            """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processInstanceKey' must not contain null values.",
                "instance":"/v2/process-instances/cancellation"
             }""",
            JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @MethodSource("keyFiltersWithoutUsableOperator")
  void shouldRejectProcessInstanceBatchOperationWhenAnOrBranchKeyFilterHasNoUsableValue(
      final String keyFilter) {
    // given - the empty list is dropped in a branch too, which would widen the batch
    final var request =
        """
        {
          "filter": {
            "$or": [
              { "processInstanceKey": %s }
            ]
          }
        }"""
            .formatted(keyFilter);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("The filter property 'processInstanceKey' must contain at least one value.");
  }

  @ParameterizedTest
  @MethodSource("keyFiltersHoldingNull")
  void shouldRejectProcessInstanceBatchOperationWhenAnOrBranchKeyListHoldsNull(
      final String keyFilter) {
    // given - the null drops the list in a branch too, which would widen the batch
    final var request =
        """
        {
          "filter": {
            "$or": [
              { "processInstanceKey": %s }
            ]
          }
        }"""
            .formatted(keyFilter);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("The filter property 'processInstanceKey' must not contain null values.");
  }

  private static Stream<String> keyFiltersWithoutUsableOperator() {
    return Stream.of("{\"$in\": []}", "{\"$notIn\": []}", "{\"$in\": [], \"$notIn\": []}");
  }

  private static Stream<String> keyFiltersHoldingNull() {
    return Stream.of(
        "{\"$in\": [null]}",
        "{\"$notIn\": [null]}",
        "{\"$in\": [null], \"$notIn\": [null]}",
        "{\"$in\": [null], \"$notIn\": []}",
        "{\"$in\": [null, \"123\"], \"$notIn\": []}",
        "{\"$in\": [], \"$notIn\": [null]}",
        "{\"$in\": [], \"$notIn\": [null, \"123\"]}",
        "{\"$in\": [null, \"1\"], \"$eq\": \"2\"}",
        "{\"$in\": [null, \"1\"], \"$neq\": \"2\"}",
        "{\"$in\": [null, \"1\"], \"$exists\": true}",
        "{\"$notIn\": [\"1\", null], \"$eq\": \"2\"}",
        "{\"$notIn\": [\"1\", null], \"$exists\": true}");
  }

  @ParameterizedTest
  @MethodSource("variableValuesHoldingNull")
  void shouldRejectProcessInstanceBatchOperationWhenAVariableValueHoldsNull(
      final String variableValue) {
    // given - the mapping drops a list with null, so the variable would not narrow the selection
    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "variables": [
              { "name": "selected", "value": %s }
            ]
          }
        }"""
            .formatted(variableValue);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(
            """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'variables[0].value' must not contain null values.",
                "instance":"/v2/process-instances/cancellation"
             }""",
            JsonCompareMode.STRICT);
  }

  @ParameterizedTest
  @MethodSource("variableValuesHoldingNull")
  void shouldRejectProcessInstanceBatchOperationWhenAnOrBranchVariableValueHoldsNull(
      final String variableValue) {
    // given - the null drops the list in a branch too, which would widen the batch
    final var request =
        """
        {
          "filter": {
            "$or": [
              { "variables": [
                { "name": "other", "value": "x" },
                { "name": "selected", "value": %s }
              ] }
            ]
          }
        }"""
            .formatted(variableValue);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("The filter property 'variables[1].value' must not contain null values.");
  }

  @ParameterizedTest
  @MethodSource("variableValuesWithoutUsableOperator")
  void shouldRejectProcessInstanceBatchOperationWhenAVariableValueHasNoUsableValue(
      final String variableValue) {
    // given
    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "variables": [
              { "name": "selected", "value": %s }
            ]
          }
        }"""
            .formatted(variableValue);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("Variable value must not be null.");
  }

  @ParameterizedTest
  @MethodSource("variableValuesWithUsableCondition")
  void shouldAcceptProcessInstanceBatchOperationWhenAVariableValueHasAUsableCondition(
      final String variableValue) {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);
    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "variables": [
              { "name": "selected", "value": %s }
            ]
          }
        }"""
            .formatted(variableValue);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();
  }

  private static Stream<String> variableValuesWithUsableCondition() {
    return Stream.of(
        "\"1\"",
        "{\"$eq\": \"1\"}",
        "{\"$in\": [\"1\", \"2\"]}",
        "{\"$notIn\": [\"1\"]}",
        "{\"$in\": [\"1\"], \"$notIn\": [\"2\"]}",
        "{\"$exists\": false}",
        // an empty list next to another operator cannot be told from an absent one and is dropped
        "{\"$eq\": \"1\", \"$in\": []}",
        "{\"$neq\": \"1\", \"$notIn\": []}",
        "{\"$notIn\": [\"1\"], \"$in\": []}");
  }

  @ParameterizedTest
  @MethodSource("variablesWithoutNameOrValue")
  void shouldRejectProcessInstanceBatchOperationWhenAVariableEntryIsIncomplete(
      final String variables, final String expectedDetail) {
    // given - the variable value check leaves a missing name or value to the existing validation
    final var request =
        """
        {
          "filter": {
            "state": "ACTIVE",
            "variables": %s
          }
        }"""
            .formatted(variables);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .jsonPath("$.title")
        .isEqualTo("INVALID_ARGUMENT")
        .jsonPath("$.detail")
        .isEqualTo(expectedDetail);
  }

  private static Stream<Arguments> variablesWithoutNameOrValue() {
    return Stream.of(
        Arguments.of("[{ \"name\": \"selected\" }]", "Variable value must not be null."),
        Arguments.of("[{ \"value\": \"1\" }]", "Variable name must not be null."),
        Arguments.of("[{}]", "Variable name must not be null. Variable value must not be null."));
  }

  private static Stream<String> variableValuesHoldingNull() {
    return Stream.of(
        "{\"$in\": [null]}",
        "{\"$notIn\": [null]}",
        "{\"$in\": [null], \"$notIn\": []}",
        "{\"$in\": [null, \"1\"], \"$exists\": true}",
        "{\"$in\": [null], \"$notIn\": [null]}",
        "{\"$in\": [], \"$notIn\": [null, \"1\"]}",
        "{\"$notIn\": [\"1\", null], \"$eq\": \"2\"}",
        "{\"$notIn\": [null], \"$eq\": \"2\"}",
        "{\"$in\": [null, \"1\"], \"$neq\": \"2\"}");
  }

  private static Stream<String> variableValuesWithoutUsableOperator() {
    return Stream.of(
        "{}",
        "{\"$in\": []}",
        "{\"$notIn\": []}",
        "{\"$eq\": null}",
        "{\"$in\": [], \"$notIn\": []}");
  }

  @Test
  void shouldRejectCancelProcessInstanceBatchOperationWithNonCancellableState() {
    // given
    final var request =
        """
        {
          "filter": {
            "state": "COMPLETED"
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [ACTIVE, SUSPENDED].",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldRejectCancelProcessInstanceBatchOperationWithNonCancellableStatesInTopLevelList() {
    // given
    final var request =
        """
        {
          "filter": {
            "state": {"$in": ["ACTIVE", "TERMINATED"]},
            "$or": [
              {"state": "SUSPENDED"},
              {"state": "COMPLETED", "hasIncident": true}
            ]
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'TERMINATED' but must be one of [ACTIVE, SUSPENDED].",
                "instance":"/v2/process-instances/cancellation"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldCancelProcessInstanceBatchOperationWithCancellableStateFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);
    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "state": "SUSPENDED",
            "processDefinitionId": "test-process-definition-id"
          }
        }""";

    // when
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    // then
    final var filterCaptor = ArgumentCaptor.forClass(ProcessInstanceFilter.class);
    verify(processInstanceServices)
        .cancelProcessInstanceBatchOperationWithResult(filterCaptor.capture(), any());
    assertThat(filterCaptor.getValue().stateOperations())
        .containsExactly(Operation.eq("SUSPENDED"));
  }

  @Test
  void shouldAcceptCancelProcessInstanceBatchOperationWithNonCancellableStateOnlyInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);
    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "$or": [
              {"state": "COMPLETED"},
              {"state": "ACTIVE"}
            ]
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"$or\": [{\"state\": \"ACTIVE\"}, {}]}",
        "{\"$or\": [null, {\"state\": \"ACTIVE\"}]}",
        "{\"state\": \"ACTIVE\", \"$or\": [{}]}",
        "{\"state\": \"ACTIVE\", \"$or\": [null]}"
      })
  void shouldAcceptCancelProcessInstanceBatchOperationWhenACriterionSitsNextToAnEmptyOrBranch(
      final String filter) {
    // given - only an $or without any criterion at all is rejected
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);
    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request = "{\"filter\": %s}".formatted(filter);

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptCancelProcessInstanceBatchOperationWithParentProcessInstanceKeyFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE);
    when(processInstanceServices.cancelProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "parentProcessInstanceKey": "123"
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/cancellation")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .cancelProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"COMPLETED\"", "{\"$eq\": \"COMPLETED\"}"})
  void shouldRejectSuspendProcessInstancesBatchOperationWithNonActiveState(
      final String stateFilter) {
    // given
    final var request =
        """
        {
          "filter": {
            "state": %s
          }
        }"""
            .formatted(stateFilter);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .suspendProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldRejectSuspendProcessInstancesBatchOperationWithNonActiveStatesInTopLevelList() {
    // given
    final var request =
        """
        {
          "filter": {
            "state": {"$in": ["ACTIVE", "SUSPENDED"]}
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'SUSPENDED' but must be one of [ACTIVE].",
                "instance":"/v2/process-instances/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .suspendProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptSuspendProcessInstancesBatchOperationWithNonActiveStateOnlyInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.SUSPEND_PROCESS_INSTANCE);
    when(processInstanceServices.suspendProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "$or": [
              {"state": "COMPLETED"},
              {"processInstanceKey": "42"}
            ]
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .suspendProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptSuspendProcessInstancesBatchOperationWithParentProcessInstanceKeyFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.SUSPEND_PROCESS_INSTANCE);
    when(processInstanceServices.suspendProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "parentProcessInstanceKey": "123"
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    final var filterCaptor = ArgumentCaptor.forClass(ProcessInstanceFilter.class);
    verify(processInstanceServices)
        .suspendProcessInstanceBatchOperationWithResult(filterCaptor.capture(), any());
    assertThat(filterCaptor.getValue().parentProcessInstanceKeyOperations())
        .containsExactly(Operation.eq(123L));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"ACTIVE\"", "{\"$eq\": \"ACTIVE\"}"})
  void shouldRejectResumeProcessInstancesBatchOperationWithNonSuspendedState(
      final String stateFilter) {
    // given
    final var request =
        """
        {
          "filter": {
            "state": %s
          }
        }"""
            .formatted(stateFilter);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'ACTIVE' but must be one of [SUSPENDED].",
                "instance":"/v2/process-instances/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .resumeProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldRejectResumeProcessInstancesBatchOperationWithNonSuspendedStatesInTopLevelList() {
    // given
    final var request =
        """
        {
          "filter": {
            "state": {"$in": ["SUSPENDED", "COMPLETED"]}
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The value for state is 'COMPLETED' but must be one of [SUSPENDED].",
                "instance":"/v2/process-instances/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);

    verify(processInstanceServices, never())
        .resumeProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptResumeProcessInstancesBatchOperationWithNonSuspendedStateOnlyInOrFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(456L);
    record.setBatchOperationType(BatchOperationType.RESUME_PROCESS_INSTANCE);
    when(processInstanceServices.resumeProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "$or": [
              {"state": "ACTIVE"},
              {"processInstanceKey": "42"}
            ]
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    verify(processInstanceServices)
        .resumeProcessInstanceBatchOperationWithResult(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldAcceptResumeProcessInstancesBatchOperationWithParentProcessInstanceKeyFilter() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(456L);
    record.setBatchOperationType(BatchOperationType.RESUME_PROCESS_INSTANCE);
    when(processInstanceServices.resumeProcessInstanceBatchOperationWithResult(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {
          "filter": {
            "parentProcessInstanceKey": "123"
          }
        }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk();

    final var filterCaptor = ArgumentCaptor.forClass(ProcessInstanceFilter.class);
    verify(processInstanceServices)
        .resumeProcessInstanceBatchOperationWithResult(filterCaptor.capture(), any());
    assertThat(filterCaptor.getValue().parentProcessInstanceKeyOperations())
        .containsExactly(Operation.eq(123L));
  }

  @Test
  void shouldRejectSuspendProcessInstancesBatchOperationWithNoRequestBody() {
    // given
    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Required request body is missing",
                "instance":"/v2/process-instances/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectSuspendProcessInstancesBatchOperationWithEmptyRequestBody() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectSuspendProcessInstancesBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {}
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/suspension"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/suspension")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResumeProcessInstancesBatchOperationWithNoRequestBody() {
    // given
    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Required request body is missing",
                "instance":"/v2/process-instances/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResumeProcessInstancesBatchOperationWithEmptyRequestBody() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResumeProcessInstancesBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {}
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/resumption"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/resumption")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResolveIncidentsBatchOperationWithNoRequestBody() {
    // given
    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Required request body is missing",
                "instance":"/v2/process-instances/incident-resolution"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResolveIncidentsBatchOperationWithEmptyRequestBody() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/incident-resolution"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectResolveIncidentsBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {}
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/incident-resolution"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/incident-resolution")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithNoFilter() {
    // given
    final var request =
        """
        {
          "migrationPlan": {
            "targetProcessDefinitionKey": "123",
            "mappingInstructions": [
              {
                "sourceElementId": "a",
                "targetElementId": "b"
              }
            ]
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWhenFilterHasOnlyAnEmptyInList() {
    // given
    final var request =
        """
        {
          "filter": { "processDefinitionKey": { "$in": [] } },
          "migrationPlan": {
            "targetProcessDefinitionKey": "123",
            "mappingInstructions": [
              {
                "sourceElementId": "a",
                "targetElementId": "b"
              }
            ]
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processDefinitionKey' must contain at least one value.",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {},
          "migrationPlan": {
            "targetProcessDefinitionKey": "123",
            "mappingInstructions": [
              {
                "sourceElementId": "a",
                "targetElementId": "b"
              }
            ]
          }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithNoMigrationPlan() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MIGRATE_PROCESS_INSTANCE);

    when(processInstanceServices.migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
           {
            "filter": {
              "processDefinitionId": "test-process-definition-id"
            }
           }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No migrationPlan provided.",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectMigrateProcessInstancesBatchOperationWithEmptyMigrationPlan() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.MIGRATE_PROCESS_INSTANCE);

    when(processInstanceServices.migrateProcessInstancesBatchOperation(
            any(ProcessInstanceMigrateBatchOperationRequest.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
           {
            "filter": {
              "processDefinitionId": "test-process-definition-id"
            },
            "migrationPlan": {}
           }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No targetProcessDefinitionKey provided. No mappingInstructions provided.",
                "instance":"/v2/process-instances/migration"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/migration")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstancesBatchOperationWithNoFilter() {
    // given
    final var request =
        """
        {
          "moveInstructions": [
            {
              "sourceElementId": "source1",
              "targetElementId": "target1"
            }
          ]
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstancesBatchOperationWhenFilterHasOnlyAnEmptyInList() {
    // given
    final var request =
        """
        {
          "filter": { "processDefinitionKey": { "$in": [] } },
          "moveInstructions": [
            {
              "sourceElementId": "source1",
              "targetElementId": "target1"
            }
          ]
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The filter property 'processDefinitionKey' must contain at least one value.",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstancesBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {},
          "moveInstructions": [
            {
              "sourceElementId": "source1",
              "targetElementId": "target1"
            }
          ]
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstancesBatchOperationWithNoMoveInstructions() {
    // given
    final var request =
        """
        {
          "filter": {
              "processDefinitionId": "test-process-definition-id"
            }
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No moveInstructions provided.",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectModifyProcessInstancesBatchOperationWithEmptyMoveInstructions() {
    // given
    final var request =
        """
        {
          "filter": {
              "processDefinitionId": "test-process-definition-id"
            },
          "moveInstructions": []
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No moveInstructions provided.",
                "instance":"/v2/process-instances/modification"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/modification")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldDeleteProcessInstanceBatchOperation() {
    // given
    final var record = new BatchOperationCreationRecord();
    record.setBatchOperationKey(123L);
    record.setBatchOperationType(BatchOperationType.DELETE_PROCESS_INSTANCE);

    when(processInstanceServices.deleteProcessInstancesBatchOperation(
            any(ProcessInstanceFilter.class), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "filter":
               {
                  "processDefinitionId": "test-process-definition-id"
                }
            }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/deletion")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(
            """
          {"batchOperationKey":"123","batchOperationType":"DELETE_PROCESS_INSTANCE"}
        """,
            JsonCompareMode.STRICT);

    verify(processInstanceServices)
        .deleteProcessInstancesBatchOperation(any(ProcessInstanceFilter.class), any());
  }

  @Test
  void shouldRejectDeleteProcessInstanceBatchOperationWithNoRequestBody() {
    // given
    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"Bad Request",
                "status":400,
                "detail":"Required request body is missing",
                "instance":"/v2/process-instances/deletion"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/deletion")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectDeleteProcessInstanceBatchOperationWithEmptyRequestBody() {
    // given
    final var request = "{}";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"No filter provided.",
                "instance":"/v2/process-instances/deletion"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/deletion")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectDeleteProcessInstanceBatchOperationWithEmptyFilter() {
    // given
    final var request =
        """
        {
          "filter": {}
        }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"At least one of filter criteria is required.",
                "instance":"/v2/process-instances/deletion"
             }""";

    // when / then
    webClient
        .post()
        .uri("/v2/process-instances/deletion")
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldDeleteProcessInstance() {
    // given
    final var record = new HistoryDeletionRecord();
    record.setResourceKey(123L);
    record.setResourceType(HistoryDeletionType.PROCESS_INSTANCE);

    when(processInstanceServices.deleteProcessInstance(eq(1L), eq(123L), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
            {
              "operationReference": 123
            }""";

    // when / then
    webClient
        .post()
        .uri(DELETE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();
  }

  @Test
  void shouldDeleteProcessInstanceWithNoBody() {
    // given
    final var record = new HistoryDeletionRecord();
    record.setResourceKey(123L);
    record.setResourceType(HistoryDeletionType.PROCESS_INSTANCE);

    when(processInstanceServices.deleteProcessInstance(eq(1L), isNull(), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    // when / then
    webClient
        .post()
        .uri(DELETE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNoContent();
  }

  @Test
  void shouldDeleteProcessInstanceWithEmptyBody() {
    // given
    final var record = new HistoryDeletionRecord();
    record.setResourceKey(123L);
    record.setResourceType(HistoryDeletionType.PROCESS_INSTANCE);

    when(processInstanceServices.deleteProcessInstance(eq(1L), isNull(), any()))
        .thenReturn(CompletableFuture.completedFuture(record));

    final var request =
        """
        {}""";

    // when / then
    webClient
        .post()
        .uri(DELETE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isNoContent();
  }

  @Test
  void shouldRejectDeleteProcessInstanceOnProcessInstanceNotFound() {
    // given
    when(processInstanceServices.deleteProcessInstance(eq(1L), isNull(), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new io.camunda.service.exception.ServiceException(
                    "Process Instance with key '1' not found",
                    io.camunda.service.exception.ServiceException.Status.NOT_FOUND)));

    final var expectedBody =
        """
            {
                "type": "about:blank",
                "title": "NOT_FOUND",
                "status": 404,
                "detail": "Process Instance with key '1' not found",
                "instance": "/v2/process-instances/1/deletion"
            }""";

    // when / then
    webClient
        .post()
        .uri(DELETE_PROCESS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCreateProcessInstanceWithInvalidProcessDefinitionId() {
    // given — processDefinitionId starting with a digit violates BPMN identifier pattern
    final var request =
        """
            {
                "processDefinitionId": "9invalid"
            }""";

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The provided processDefinitionId contains illegal characters. It must match the pattern '^[\\\\p{L}_][\\\\p{L}\\\\p{N}_\\\\-.]*$'.",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCreateProcessInstanceByIdWithBusinessIdExceedingMaxLength() {
    // given — businessId exceeds 256 characters
    final var tooLongBusinessId = "a".repeat(257);
    final var request =
        """
            {
                "processDefinitionId": "bpmnProcessId",
                "businessId": "%s"
            }"""
            .formatted(tooLongBusinessId);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The provided businessId exceeds the limit of 256 characters.",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }

  @Test
  void shouldRejectCreateProcessInstanceByKeyWithBusinessIdExceedingMaxLength() {
    // given — businessId exceeds 256 characters
    final var tooLongBusinessId = "a".repeat(257);
    final var request =
        """
            {
                "processDefinitionKey": "123",
                "businessId": "%s"
            }"""
            .formatted(tooLongBusinessId);

    final var expectedBody =
        """
            {
                "type":"about:blank",
                "title":"INVALID_ARGUMENT",
                "status":400,
                "detail":"The provided businessId exceeds the limit of 256 characters.",
                "instance":"/v2/process-instances"
             }""";

    // when / then
    webClient
        .post()
        .uri(PROCESS_INSTANCES_START_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(request)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .json(expectedBody, JsonCompareMode.STRICT);
  }
}

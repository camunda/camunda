/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.gateway.protocol.model.AgentDefinitionTypeEnum;
import io.camunda.gateway.protocol.model.AgentInstanceDocumentContent;
import io.camunda.gateway.protocol.model.AgentInstanceDocumentDeliveryEnum;
import io.camunda.gateway.protocol.model.BatchOperationItemResponse;
import io.camunda.gateway.protocol.model.BatchOperationItemResponse.StateEnum;
import io.camunda.gateway.protocol.model.BatchOperationResponse;
import io.camunda.gateway.protocol.model.BatchOperationStateEnum;
import io.camunda.gateway.protocol.model.BatchOperationTypeEnum;
import io.camunda.gateway.protocol.model.CaseStageResult;
import io.camunda.gateway.protocol.model.CaseStageStateEnum;
import io.camunda.gateway.protocol.model.CaseStateEnum;
import io.camunda.gateway.protocol.model.ClusterVariableKindEnum;
import io.camunda.gateway.protocol.model.ConditionWaitStateDetails;
import io.camunda.gateway.protocol.model.ElementInstanceWaitStateResult;
import io.camunda.gateway.protocol.model.IncidentErrorTypeEnum;
import io.camunda.gateway.protocol.model.IncidentStateEnum;
import io.camunda.gateway.protocol.model.JobListenerEventTypeEnum;
import io.camunda.gateway.protocol.model.JobSearchQueryResult;
import io.camunda.gateway.protocol.model.JobWaitStateDetails;
import io.camunda.gateway.protocol.model.ProcessInstanceWaitStateStatisticsResult;
import io.camunda.gateway.protocol.model.VariableSearchResult;
import io.camunda.search.entities.AgentDefinitionEntity;
import io.camunda.search.entities.AgentInstanceEntity;
import io.camunda.search.entities.AgentInstanceHistoryEntity;
import io.camunda.search.entities.AgentInstanceHistoryEntity.AgentInstanceHistoryCommitStatus;
import io.camunda.search.entities.AgentInstanceHistoryEntity.AgentInstanceHistoryRole;
import io.camunda.search.entities.AgentInstanceHistoryEntity.Limits;
import io.camunda.search.entities.AgentInstanceHistoryEntity.Metrics;
import io.camunda.search.entities.AgentInstanceHistoryEntity.Tool;
import io.camunda.search.entities.AgentInstanceHistoryEntity.ToolCall;
import io.camunda.search.entities.AuditLogEntity;
import io.camunda.search.entities.AuditLogEntity.AuditLogActorType;
import io.camunda.search.entities.AuditLogEntity.AuditLogEntityType;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationCategory;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationResult;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationType;
import io.camunda.search.entities.BatchOperationEntity;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationItemEntity;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationItemState;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationState;
import io.camunda.search.entities.BatchOperationType;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.entities.ClusterVariableEntity;
import io.camunda.search.entities.ClusterVariableEntity.MetadataEntry;
import io.camunda.search.entities.ClusterVariableKind;
import io.camunda.search.entities.ClusterVariableScope;
import io.camunda.search.entities.ContentItem;
import io.camunda.search.entities.ContentItem.ContentType;
import io.camunda.search.entities.CorrelatedMessageSubscriptionEntity;
import io.camunda.search.entities.DecisionInstanceEntity;
import io.camunda.search.entities.DecisionInstanceEntity.DecisionDefinitionType;
import io.camunda.search.entities.DecisionInstanceEntity.DecisionInstanceState;
import io.camunda.search.entities.DocumentMetadata;
import io.camunda.search.entities.DocumentReference;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.FlowNodeInstanceEntity.FlowNodeState;
import io.camunda.search.entities.FlowNodeInstanceEntity.FlowNodeType;
import io.camunda.search.entities.IncidentEntity;
import io.camunda.search.entities.IncidentEntity.ErrorType;
import io.camunda.search.entities.IncidentEntity.IncidentState;
import io.camunda.search.entities.JobEntity;
import io.camunda.search.entities.JobEntity.JobKind;
import io.camunda.search.entities.JobEntity.JobState;
import io.camunda.search.entities.JobEntity.ListenerEventType;
import io.camunda.search.entities.MessageSubscriptionEntity;
import io.camunda.search.entities.MessageSubscriptionEntity.MessageSubscriptionState;
import io.camunda.search.entities.ProcessInstanceEntity;
import io.camunda.search.entities.ProcessInstanceEntity.ProcessInstanceState;
import io.camunda.search.entities.SequenceFlowEntity;
import io.camunda.search.entities.TenantEntity;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.entities.UserTaskEntity.UserTaskState;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.entities.WaitStateConditionDetails;
import io.camunda.search.entities.WaitStateDetails;
import io.camunda.search.entities.WaitStateEntity;
import io.camunda.search.entities.WaitStateJobDetails;
import io.camunda.search.entities.WaitStateMessageDetails;
import io.camunda.search.entities.WaitStateSignalDetails;
import io.camunda.search.entities.WaitStateStatisticsEntity;
import io.camunda.search.entities.WaitStateTimerDetails;
import io.camunda.search.entities.WaitStateUserTaskDetails;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.model.user.CamundaUserDTO;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class SearchQueryResponseMapperTest {

  @Test
  void shouldConvertBatchOperationItemEntity() {
    // given
    final BatchOperationItemEntity item =
        new BatchOperationItemEntity(
            "batchOperationKey",
            BatchOperationType.MIGRATE_PROCESS_INSTANCE,
            1234L,
            4321L,
            4320L,
            BatchOperationItemState.COMPLETED,
            OffsetDateTime.parse("2025-01-15T11:53:00Z"),
            "errorMessage");

    // when
    final BatchOperationItemResponse response =
        SearchQueryResponseMapper.toBatchOperationItem(item);

    // then
    assertThat(response.getBatchOperationKey()).isEqualTo("batchOperationKey");
    assertThat(response.getOperationType())
        .isEqualTo(BatchOperationTypeEnum.MIGRATE_PROCESS_INSTANCE);
    assertThat(response.getItemKey()).isEqualTo("1234");
    assertThat(response.getProcessInstanceKey()).isEqualTo("4321");
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("4320");
    assertThat(response.getState()).isEqualTo(StateEnum.COMPLETED);
    assertThat(response.getProcessedDate()).isEqualTo("2025-01-15T11:53:00.000Z");
    assertThat(response.getErrorMessage()).isEqualTo("errorMessage");
  }

  @Test
  void shouldHandleNullOptionalFieldsInBatchOperationItemEntity() {
    // given — all optional fields null, required fields populated per OpenAPI contract
    final BatchOperationItemEntity item =
        new BatchOperationItemEntity(
            "batch-1",
            BatchOperationType.CANCEL_PROCESS_INSTANCE,
            123L,
            456L,
            null, // rootProcessInstanceKey is optional
            BatchOperationItemState.ACTIVE,
            null, // processedDate is optional
            null); // errorMessage is optional

    // when
    final BatchOperationItemResponse response =
        SearchQueryResponseMapper.toBatchOperationItem(item);

    // then — optional fields remain null
    assertThat(response.getRootProcessInstanceKey()).isNull();
    assertThat(response.getProcessedDate()).isNull();
    assertThat(response.getErrorMessage()).isNull();
    // required fields carry through
    assertThat(response.getBatchOperationKey()).isEqualTo("batch-1");
    assertThat(response.getItemKey()).isEqualTo("123");
    assertThat(response.getProcessInstanceKey()).isEqualTo("456");
  }

  @Test
  void shouldConvertBatchOperationEntity() {
    // given
    final var entity =
        new BatchOperationEntity(
            "batch-1",
            BatchOperationState.COMPLETED,
            BatchOperationType.CANCEL_PROCESS_INSTANCE,
            OffsetDateTime.parse("2025-01-15T11:53:00Z"),
            OffsetDateTime.parse("2025-01-15T12:53:00Z"),
            AuditLogActorType.USER,
            "actor-1",
            10,
            2,
            8,
            List.of());

    // when
    final BatchOperationResponse response = SearchQueryResponseMapper.toBatchOperation(entity);

    // then
    assertThat(response.getBatchOperationKey()).isEqualTo("batch-1");
    assertThat(response.getState()).isEqualTo(BatchOperationStateEnum.COMPLETED);
    assertThat(response.getBatchOperationType())
        .isEqualTo(BatchOperationTypeEnum.CANCEL_PROCESS_INSTANCE);
    assertThat(response.getOperationsTotalCount()).isEqualTo(10);
    assertThat(response.getOperationsFailedCount()).isEqualTo(2);
    assertThat(response.getOperationsCompletedCount()).isEqualTo(8);
  }

  @Test
  void shouldMapNullBatchOperationTypeInsteadOfFailingWholeResponse() {
    // given — a batch operation whose type was never recorded in secondary storage
    final var untyped =
        new BatchOperationEntity(
            "batch-untyped",
            BatchOperationState.COMPLETED,
            null, // operationType
            null,
            null,
            null,
            null,
            1,
            0,
            1,
            List.of());
    final var typed =
        new BatchOperationEntity(
            "batch-typed",
            BatchOperationState.ACTIVE,
            BatchOperationType.RESOLVE_INCIDENT,
            null,
            null,
            null,
            null,
            1,
            0,
            0,
            List.of());

    // when
    final var response =
        SearchQueryResponseMapper.toBatchOperationSearchQueryResult(
            new SearchQueryResult<>(2, false, List.of(untyped, typed), null, null));

    // then — the untyped item maps to null rather than taking down its siblings
    assertThat(response.getItems())
        .extracting(
            BatchOperationResponse::getBatchOperationKey,
            BatchOperationResponse::getBatchOperationType)
        .containsExactly(
            tuple("batch-untyped", null),
            tuple("batch-typed", BatchOperationTypeEnum.RESOLVE_INCIDENT));
  }

  @Test
  void shouldMapRootProcessInstanceKeyForProcessInstance() {
    // given
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.ACTIVE, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            null); // businessId

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForProcessInstance() {
    // given
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            null, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.ACTIVE, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            null); // businessId

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapSuspendedDateForProcessInstance() {
    // given
    final var suspendedDate = OffsetDateTime.parse("2025-01-15T11:53:00Z");
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.SUSPENDED, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            null, // businessId
            suspendedDate, // suspendedDate
            null); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getSuspendedDate()).isEqualTo("2025-01-15T11:53:00.000Z");
  }

  @Test
  void shouldMapNullSuspendedDateForProcessInstance() {
    // given
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.ACTIVE, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            null, // businessId
            null, // suspendedDate
            null); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getSuspendedDate()).isNull();
  }

  @Test
  void shouldMapStorageOrdinalForProcessInstance() {
    // given
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.ACTIVE, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            Set.of(), // tags
            null, // businessId
            null, // suspendedDate
            1001); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getStorageOrdinal()).isEqualTo(1001);
  }

  @Test
  void shouldMapNullStorageOrdinalForProcessInstance() {
    // given
    final var entity =
        new ProcessInstanceEntity(
            123L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "demoProcess", // processDefinitionId
            "Demo Process", // processDefinitionName
            1, // processDefinitionVersion
            null, // processDefinitionVersionTag
            456L, // processDefinitionKey
            null, // parentProcessInstanceKey
            null, // parentFlowNodeInstanceKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            ProcessInstanceState.ACTIVE, // state
            false, // hasIncident
            "tenant", // tenantId
            null, // treePath
            Set.of(), // tags
            null, // businessId
            null, // suspendedDate
            null); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toProcessInstance(entity);

    // then
    assertThat(response.getStorageOrdinal()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForUserTask() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "business-1", // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            false, // suspended
            null, // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
    assertThat(response.getBusinessId()).isEqualTo("business-1");
  }

  @Test
  void shouldMapVariablesOfUserTaskAsPreviews() {
    // given
    final var truncated =
        new VariableEntity(
            1L,
            "orderId",
            "\"preview",
            "\"preview and the rest\"",
            true,
            111L,
            456L,
            null,
            null,
            "tenant");
    final var complete =
        new VariableEntity(
            2L, "amount", "42", null, false, 456L, 456L, 999L, "processId", "tenant");
    final var entity = userTaskEntity().withVariables(List.of(truncated, complete));

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getVariables())
        .extracting(
            VariableSearchResult::getVariableKey,
            VariableSearchResult::getName,
            VariableSearchResult::getValue,
            VariableSearchResult::getIsTruncated,
            VariableSearchResult::getScopeKey,
            VariableSearchResult::getProcessInstanceKey,
            VariableSearchResult::getRootProcessInstanceKey,
            VariableSearchResult::getTenantId)
        .containsExactly(
            tuple("1", "orderId", "\"preview", true, "111", "456", null, "tenant"),
            tuple("2", "amount", "42", false, "456", "456", "999", "tenant"));
  }

  @Test
  void shouldMapUserTaskWithoutVariablesToEmptyVariables() {
    // given
    final var entity = userTaskEntity();

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getVariables()).isEmpty();
  }

  private static UserTaskEntity userTaskEntity() {
    return new UserTaskEntity(
        123L, // userTaskKey
        "userTask1", // elementId
        "User Task", // name
        "processId", // processDefinitionId
        "Process Name", // processName
        OffsetDateTime.now(), // creationDate
        null, // completionDate
        null, // assignee
        UserTaskState.CREATED, // state
        null, // formKey
        789L, // processDefinitionKey
        456L, // processInstanceKey
        999L, // rootProcessInstanceKey
        null, // businessId
        111L, // elementInstanceKey
        "tenant", // tenantId
        null, // dueDate
        null, // followUpDate
        null, // candidateGroups
        null, // candidateUsers
        null, // externalFormReference
        1, // processDefinitionVersion
        null, // customHeaders
        50, // priority
        null, // tags
        false, // suspended
        null, // displayName
        List.of()); // variables
  }

  @Test
  void shouldMapDisplayNameForUserTask() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "business-1", // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            false, // suspended
            "Review loan for Alice", // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getDisplayName()).isEqualTo("Review loan for Alice");
  }

  @Test
  void shouldMapMissingDisplayNameForUserTaskToNull() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "business-1", // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            false, // suspended
            null, // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getDisplayName()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForIncident() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            ErrorType.JOB_NO_RETRIES, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            IncidentState.ACTIVE, // state
            222L, // jobKey
            "tenant", // tenantId
            null // storageOrdinal
            );

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapStorageOrdinalForIncident() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            ErrorType.JOB_NO_RETRIES, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            IncidentState.ACTIVE, // state
            222L, // jobKey
            "tenant", // tenantId
            1001); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getStorageOrdinal()).isEqualTo(1001);
  }

  @Test
  void shouldMapNullStorageOrdinalForIncident() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            ErrorType.JOB_NO_RETRIES, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            IncidentState.ACTIVE, // state
            222L, // jobKey
            "tenant", // tenantId
            null); // storageOrdinal

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getStorageOrdinal()).isNull();
  }

  @Test
  void shouldHandleNullIncidentState() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            ErrorType.JOB_NO_RETRIES, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            null, // state
            222L, // jobKey
            "tenant", // tenantId
            null // storageOrdinal
            );

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getState()).isEqualTo(IncidentStateEnum.UNKNOWN);
  }

  @Test
  void shouldHandleNullIncidentErrorType() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            null, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            IncidentState.ACTIVE, // state
            222L, // jobKey
            "tenant", // tenantId
            null // storageOrdinal
            );

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getErrorType()).isEqualTo(IncidentErrorTypeEnum.UNKNOWN);
  }

  @Test
  void shouldMapRootProcessInstanceKeyForElementInstance() {
    // given
    final var entity =
        new FlowNodeInstanceEntity(
            123L, // flowNodeInstanceKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            789L, // processDefinitionKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            "flowNodeId", // flowNodeId
            "Flow Node Name", // flowNodeName
            null, // treePath
            FlowNodeType.SERVICE_TASK, // type
            FlowNodeState.ACTIVE, // state
            false, // hasIncident
            null, // incidentKey
            "processId", // processDefinitionId
            "tenant", // tenantId
            null); // level

    // when
    final var response = SearchQueryResponseMapper.toElementInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapRootProcessInstanceKeyForDecisionInstance() {
    // given
    final var entity =
        new DecisionInstanceEntity.Builder()
            .decisionInstanceKey(123L)
            .decisionInstanceId("decision-id")
            .state(DecisionInstanceState.EVALUATED)
            .evaluationDate(OffsetDateTime.now())
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .flowNodeInstanceKey(111L)
            .decisionDefinitionKey(222L)
            .decisionDefinitionId("decisionId")
            .decisionDefinitionName("Decision Name")
            .decisionDefinitionVersion(1)
            .decisionDefinitionType(DecisionDefinitionType.DECISION_TABLE)
            .rootDecisionDefinitionKey(333L)
            .result("result")
            .tenantId("tenant")
            .businessId("business-1")
            .storageOrdinal(1001)
            .build();

    // when
    final var response = SearchQueryResponseMapper.toDecisionInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
    assertThat(response.getBusinessId()).isEqualTo("business-1");
    assertThat(response.getStorageOrdinal()).isEqualTo(1001);
  }

  @Test
  void shouldMapRootProcessInstanceKeyForVariableItem() {
    // given
    final var entity =
        new VariableEntity(
            123L, // variableKey
            "varName", // name
            "value", // value
            null, // fullValue
            false, // isPreview
            456L, // scopeKey
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "processDefinitionId", // processDefinitionId
            "tenant"); // tenantId

    // when
    final var response = SearchQueryResponseMapper.toVariableItem(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapRootProcessInstanceKeyForJob() {
    // given
    final var entity =
        new JobEntity.Builder()
            .jobKey(123L)
            .type("test-type")
            .worker("test-worker")
            .state(JobState.CREATED)
            .kind(JobKind.BPMN_ELEMENT)
            .listenerEventType(ListenerEventType.UNSPECIFIED)
            .retries(3)
            .isDenied(false)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .elementId("serviceTask1")
            .elementInstanceKey(111L)
            .tenantId("tenant")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();

    // when
    final var jobs =
        SearchQueryResponseMapper.toJobSearchQueryResponse(
            new SearchQueryResult<JobEntity>(1, false, List.of(entity), null, null));

    // then
    assertThat(jobs.getItems().getFirst().getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForJob() {
    // given
    final var entity =
        new JobEntity.Builder()
            .jobKey(123L)
            .type("test-type")
            .worker("test-worker")
            .state(JobState.CREATED)
            .kind(JobKind.BPMN_ELEMENT)
            .listenerEventType(ListenerEventType.UNSPECIFIED)
            .retries(1)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .elementId("serviceTask1")
            .elementInstanceKey(111L)
            .rootProcessInstanceKey(null)
            .tenantId("tenant")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();

    // when
    final var jobs =
        SearchQueryResponseMapper.toJobSearchQueryResponse(
            new SearchQueryResult<JobEntity>(1, false, List.of(entity), null, null));

    // then
    assertThat(jobs.getItems().getFirst().getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapBusinessIdForJob() {
    // given
    final var entity =
        new JobEntity.Builder()
            .jobKey(123L)
            .type("test-type")
            .worker("test-worker")
            .state(JobState.CREATED)
            .kind(JobKind.BPMN_ELEMENT)
            .listenerEventType(ListenerEventType.UNSPECIFIED)
            .retries(3)
            .isDenied(false)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .businessId("business-1")
            .storageOrdinal(1001)
            .elementId("serviceTask1")
            .elementInstanceKey(111L)
            .tenantId("tenant")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();

    // when
    final var jobs =
        SearchQueryResponseMapper.toJobSearchQueryResponse(
            new SearchQueryResult<JobEntity>(1, false, List.of(entity), null, null));

    // then
    assertThat(jobs.getItems().getFirst().getBusinessId()).isEqualTo("business-1");
    assertThat(jobs.getItems().getFirst().getStorageOrdinal()).isEqualTo(1001);
  }

  @Test
  void shouldMapNullBusinessIdForJob() {
    // given
    final var entity =
        new JobEntity.Builder()
            .jobKey(123L)
            .type("test-type")
            .worker("test-worker")
            .state(JobState.CREATED)
            .kind(JobKind.BPMN_ELEMENT)
            .listenerEventType(ListenerEventType.UNSPECIFIED)
            .retries(1)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .businessId(null)
            .elementId("serviceTask1")
            .elementInstanceKey(111L)
            .tenantId("tenant")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();

    // when
    final var jobs =
        SearchQueryResponseMapper.toJobSearchQueryResponse(
            new SearchQueryResult<JobEntity>(1, false, List.of(entity), null, null));

    // then
    assertThat(jobs.getItems().getFirst().getBusinessId()).isNull();
    assertThat(jobs.getItems().getFirst().getStorageOrdinal()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForMessageSubscription() {
    // given
    final var entity =
        MessageSubscriptionEntity.builder()
            .messageSubscriptionKey(123L)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .flowNodeId("messageCatch")
            .flowNodeInstanceKey(111L)
            .messageSubscriptionState(MessageSubscriptionState.CREATED)
            .dateTime(OffsetDateTime.now())
            .messageName("testMessage")
            .correlationKey("corrKey")
            .tenantId("tenant")
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<MessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForMessageSubscription() {
    // given
    final var entity =
        MessageSubscriptionEntity.builder()
            .messageSubscriptionKey(123L)
            .processDefinitionId("processId")
            .flowNodeId("flowNode")
            .messageName("testMessage")
            .processInstanceKey(789L)
            .rootProcessInstanceKey(null)
            .messageSubscriptionState(MessageSubscriptionState.CREATED)
            .dateTime(OffsetDateTime.now())
            .tenantId("tenant")
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<MessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForCorrelatedMessageSubscription() {
    // given
    final var entity =
        CorrelatedMessageSubscriptionEntity.builder()
            .correlationKey("corrKey")
            .correlationTime(OffsetDateTime.now())
            .flowNodeId("messageCatch")
            .flowNodeInstanceKey(111L)
            .messageKey(222L)
            .messageName("testMessage")
            .partitionId(1)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .subscriptionKey(333L)
            .tenantId("tenant")
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toCorrelatedMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<CorrelatedMessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForCorrelatedMessageSubscription() {
    // given
    final var entity =
        CorrelatedMessageSubscriptionEntity.builder()
            .correlationKey("corrKey")
            .correlationTime(OffsetDateTime.now())
            .flowNodeId("flowNode")
            .messageKey(222L)
            .messageName("testMessage")
            .partitionId(1)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(null)
            .subscriptionKey(333L)
            .tenantId("tenant")
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toCorrelatedMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<CorrelatedMessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapBusinessIdForCorrelatedMessageSubscription() {
    // given
    final var entity =
        CorrelatedMessageSubscriptionEntity.builder()
            .correlationKey("corrKey")
            .correlationTime(OffsetDateTime.now())
            .flowNodeId("messageCatch")
            .flowNodeInstanceKey(111L)
            .messageKey(222L)
            .messageName("testMessage")
            .partitionId(1)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .subscriptionKey(333L)
            .tenantId("tenant")
            .businessId("order-12345")
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toCorrelatedMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<CorrelatedMessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getBusinessId()).isEqualTo("order-12345");
  }

  @Test
  void shouldMapNullBusinessIdForCorrelatedMessageSubscription() {
    // given
    final var entity =
        CorrelatedMessageSubscriptionEntity.builder()
            .correlationKey("corrKey")
            .correlationTime(OffsetDateTime.now())
            .flowNodeId("flowNode")
            .messageKey(222L)
            .messageName("testMessage")
            .partitionId(1)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .subscriptionKey(333L)
            .tenantId("tenant")
            .businessId(null)
            .build();

    // when
    final var subscriptions =
        SearchQueryResponseMapper.toCorrelatedMessageSubscriptionSearchQueryResponse(
            new SearchQueryResult<CorrelatedMessageSubscriptionEntity>(
                1, false, List.of(entity), null, null));

    // then
    assertThat(subscriptions.getItems().getFirst().getBusinessId()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForSequenceFlow() {
    // given
    final var entity =
        new SequenceFlowEntity.Builder()
            .sequenceFlowId("flow1")
            .flowNodeId("task1")
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .processDefinitionKey(456L)
            .processDefinitionId("processId")
            .tenantId("tenant")
            .build();

    // when
    final var sequenceFlows = SearchQueryResponseMapper.toSequenceFlowsResult(List.of(entity));

    // then
    assertThat(sequenceFlows.getItems().getFirst().getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapWaitStateStatistics() {
    // given
    final var entities =
        List.of(
            new WaitStateStatisticsEntity("task-a", 1L),
            new WaitStateStatisticsEntity("task-b", 500L));

    // when
    final var result =
        SearchQueryResponseMapper.toProcessInstanceWaitStateStatisticsResult(entities);

    // then
    assertThat(result.getItems())
        .extracting(
            ProcessInstanceWaitStateStatisticsResult::getElementId,
            ProcessInstanceWaitStateStatisticsResult::getWaitingCount)
        .containsExactly(tuple("task-a", 1L), tuple("task-b", 500L));
  }

  @Test
  void shouldMapRootProcessInstanceKeyForAuditLog() {
    // given
    final var entity =
        new AuditLogEntity.Builder()
            .auditLogKey("audit-123")
            .entityKey("entity-456")
            .entityType(AuditLogEntityType.PROCESS_INSTANCE)
            .operationType(AuditLogOperationType.CREATE)
            .timestamp(OffsetDateTime.now())
            .actorId("user1")
            .actorType(AuditLogActorType.USER)
            .tenantId("tenant")
            .result(AuditLogOperationResult.SUCCESS)
            .category(AuditLogOperationCategory.DEPLOYED_RESOURCES)
            .processDefinitionId("processId")
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(999L)
            .build();

    // when
    final var response = SearchQueryResponseMapper.toAuditLog(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForAuditLog() {
    // given
    final var entity =
        new AuditLogEntity.Builder()
            .auditLogKey("audit-123")
            .entityKey("entity-456")
            .entityType(AuditLogEntityType.PROCESS_INSTANCE)
            .operationType(AuditLogOperationType.CREATE)
            .result(AuditLogOperationResult.SUCCESS)
            .category(AuditLogOperationCategory.DEPLOYED_RESOURCES)
            .timestamp(OffsetDateTime.now())
            .processInstanceKey(789L)
            .rootProcessInstanceKey(null)
            .build();

    // when
    final var response = SearchQueryResponseMapper.toAuditLog(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapRequestSourceFieldsForAuditLog() {
    // given
    final var entity =
        new AuditLogEntity.Builder()
            .auditLogKey("audit-123")
            .entityKey("entity-456")
            .entityType(AuditLogEntityType.PROCESS_INSTANCE)
            .operationType(AuditLogOperationType.CREATE)
            .result(AuditLogOperationResult.SUCCESS)
            .category(AuditLogOperationCategory.DEPLOYED_RESOURCES)
            .timestamp(OffsetDateTime.now())
            .inboundChannelType("MCP")
            .inboundChannelToolName("myTool")
            .build();

    // when
    final var response = SearchQueryResponseMapper.toAuditLog(entity);

    // then
    assertThat(response.getInboundChannelType()).isEqualTo("MCP");
    assertThat(response.getInboundChannelToolName()).isEqualTo("myTool");
  }

  @Test
  void shouldMapNullRequestSourceFieldsForAuditLog() {
    // given
    final var entity =
        new AuditLogEntity.Builder()
            .auditLogKey("audit-123")
            .entityKey("entity-456")
            .entityType(AuditLogEntityType.PROCESS_INSTANCE)
            .operationType(AuditLogOperationType.CREATE)
            .result(AuditLogOperationResult.SUCCESS)
            .category(AuditLogOperationCategory.DEPLOYED_RESOURCES)
            .timestamp(OffsetDateTime.now())
            .inboundChannelType(null)
            .inboundChannelToolName(null)
            .build();

    // when
    final var response = SearchQueryResponseMapper.toAuditLog(entity);

    // then
    assertThat(response.getInboundChannelType()).isNull();
    assertThat(response.getInboundChannelToolName()).isNull();
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForUserTask() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            null, // rootProcessInstanceKey
            null, // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            false, // suspended
            null, // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapIsSuspendedForUserTask() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "business-1", // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            true, // suspended
            null, // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getIsSuspended()).isTrue();
  }

  @Test
  void shouldMapIsSuspendedFalseForUserTask() {
    // given
    final var entity =
        new UserTaskEntity(
            123L, // userTaskKey
            "userTask1", // elementId
            "User Task", // name
            "processId", // processDefinitionId
            "Process Name", // processName
            OffsetDateTime.now(), // creationDate
            null, // completionDate
            null, // assignee
            UserTaskState.CREATED, // state
            null, // formKey
            789L, // processDefinitionKey
            456L, // processInstanceKey
            999L, // rootProcessInstanceKey
            "business-1", // businessId
            111L, // elementInstanceKey
            "tenant", // tenantId
            null, // dueDate
            null, // followUpDate
            null, // candidateGroups
            null, // candidateUsers
            null, // externalFormReference
            1, // processDefinitionVersion
            null, // customHeaders
            50, // priority
            null, // tags
            false, // suspended
            null, // displayName
            List.of()); // variables

    // when
    final var response = SearchQueryResponseMapper.toUserTask(entity);

    // then
    assertThat(response.getIsSuspended()).isFalse();
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForIncident() {
    // given
    final var entity =
        new IncidentEntity(
            123L, // incidentKey
            456L, // processDefinitionKey
            "processId", // processDefinitionId
            789L, // processInstanceKey
            null, // rootProcessInstanceKey
            ErrorType.JOB_NO_RETRIES, // errorType
            "Error message", // errorMessage
            "flowNodeId", // flowNodeId
            111L, // flowNodeInstanceKey
            OffsetDateTime.now(), // creationTime
            IncidentState.ACTIVE, // state
            222L, // jobKey
            "tenant", // tenantId
            null // storageOrdinal
            );

    // when
    final var response = SearchQueryResponseMapper.toIncident(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForElementInstance() {
    // given
    final var entity =
        new FlowNodeInstanceEntity(
            123L, // flowNodeInstanceKey
            456L, // processInstanceKey
            null, // rootProcessInstanceKey
            789L, // processDefinitionKey
            OffsetDateTime.now(), // startDate
            null, // endDate
            "flowNodeId", // flowNodeId
            "Flow Node Name", // flowNodeName
            null, // treePath
            FlowNodeType.SERVICE_TASK, // type
            FlowNodeState.ACTIVE, // state
            false, // hasIncident
            null, // incidentKey
            "processId", // processDefinitionId
            "tenant", // tenantId
            null); // level

    // when
    final var response = SearchQueryResponseMapper.toElementInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForDecisionInstance() {
    // given
    final var entity =
        new DecisionInstanceEntity.Builder()
            .decisionInstanceKey(123L)
            .decisionInstanceId("decision-id")
            .state(DecisionInstanceState.EVALUATED)
            .evaluationDate(OffsetDateTime.now())
            .processDefinitionKey(456L)
            .processInstanceKey(789L)
            .rootProcessInstanceKey(null)
            .flowNodeInstanceKey(111L)
            .decisionDefinitionKey(222L)
            .decisionDefinitionId("decisionId")
            .decisionDefinitionName("Decision Name")
            .decisionDefinitionVersion(1)
            .decisionDefinitionType(DecisionDefinitionType.DECISION_TABLE)
            .rootDecisionDefinitionKey(333L)
            .result("result")
            .tenantId("tenant")
            .build();

    // when
    final var response = SearchQueryResponseMapper.toDecisionInstance(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
    assertThat(response.getBusinessId()).isNull();
    assertThat(response.getStorageOrdinal()).isNull();
  }

  @Test
  void shouldMapRootProcessInstanceKeyForAgentInstance() {
    // given
    final var entity =
        new AgentInstanceEntity(
            123L, // agentInstanceKey
            654L, // agentDefinitionKey
            List.of(456L), // elementInstanceKeys
            AgentInstanceEntity.AgentInstanceStatus.IDLE,
            new AgentInstanceEntity.AgentInstanceDefinition(
                "gpt-4o",
                "openai",
                List.of(new ContentItem(ContentType.TEXT, "You are helpful", null, null))),
            new AgentInstanceEntity.AgentInstanceMetrics(10L, 20L, 0L, 0L, 0L, 1, 2),
            new AgentInstanceEntity.AgentInstanceLimits(1000L, 5, 6),
            List.of(
                new AgentInstanceEntity.AgentInstanceTool("search", "Web search", "searchTask")),
            "agentElement", // elementId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            321L, // processDefinitionKey
            "processId", // processDefinitionId
            1, // processDefinitionVersion
            "v1", // processDefinitionVersionTag
            "tenant", // tenantId
            OffsetDateTime.now(), // creationDate
            OffsetDateTime.now(), // lastUpdatedDate
            null); // completionDate

    // when
    final var response = SearchQueryResponseMapper.toAgentInstanceResult(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isEqualTo("999");
    assertThat(response.getAgentDefinitionKey()).isEqualTo("654");
  }

  @Test
  void shouldMapAllMetricsForAgentInstance() {
    // given
    final var entity =
        new AgentInstanceEntity(
            123L, // agentInstanceKey
            654L, // agentDefinitionKey
            List.of(456L), // elementInstanceKeys
            AgentInstanceEntity.AgentInstanceStatus.IDLE,
            new AgentInstanceEntity.AgentInstanceDefinition(
                "gpt-4o",
                "openai",
                List.of(new ContentItem(ContentType.TEXT, "You are helpful", null, null))),
            new AgentInstanceEntity.AgentInstanceMetrics(10L, 20L, 30L, 40L, 50L, 1, 2),
            new AgentInstanceEntity.AgentInstanceLimits(1000L, 5, 6),
            List.of(
                new AgentInstanceEntity.AgentInstanceTool("search", "Web search", "searchTask")),
            "agentElement", // elementId
            789L, // processInstanceKey
            999L, // rootProcessInstanceKey
            321L, // processDefinitionKey
            "processId", // processDefinitionId
            1, // processDefinitionVersion
            "v1", // versionTag
            "tenant", // tenantId
            OffsetDateTime.now(), // creationDate
            OffsetDateTime.now(), // lastUpdatedDate
            null); // completionDate

    // when
    final var response = SearchQueryResponseMapper.toAgentInstanceResult(entity);

    // then
    assertThat(response.getMetrics().getInputTokens()).isEqualTo(10);
    assertThat(response.getMetrics().getOutputTokens()).isEqualTo(20);
    assertThat(response.getMetrics().getReasoningTokenCount()).isEqualTo(30);
    assertThat(response.getMetrics().getCacheCreationTokenCount()).isEqualTo(40);
    assertThat(response.getMetrics().getCacheReadTokenCount()).isEqualTo(50);
    assertThat(response.getMetrics().getModelCalls()).isEqualTo(1);
    assertThat(response.getMetrics().getToolCalls()).isEqualTo(2);
  }

  @Test
  void shouldMapNullRootProcessInstanceKeyForVariableItem() {
    // given
    final var entity =
        new VariableEntity(
            123L, // variableKey
            "varName", // name
            "value", // value
            null, // fullValue
            false, // isPreview
            456L, // scopeKey
            789L, // processInstanceKey
            null, // rootProcessInstanceKey
            "processDefinitionId", // processDefinitionId
            "tenant"); // tenantId

    // when
    final var response = SearchQueryResponseMapper.toVariableItem(entity);

    // then
    assertThat(response.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldPassThroughC8Links() {
    // given
    final var dto =
        new CamundaUserDTO(
            "displayName",
            "username",
            "email",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            null,
            Map.of(
                "admin", "https://identity.example.com",
                "operate", "https://operate.example.com",
                "tasklist", "https://tasklist.example.com"),
            true);

    // when
    final var result = SearchQueryResponseMapper.toCamundaUser(dto, List.of());

    // then
    assertThat(result.getC8Links())
        .containsEntry("admin", "https://identity.example.com")
        .containsEntry("operate", "https://operate.example.com")
        .containsEntry("tasklist", "https://tasklist.example.com");
  }

  @Test
  void shouldEnrichTenantsFromControllerProvidedList() {
    // given
    final var dto =
        new CamundaUserDTO(
            "displayName",
            "username",
            "email",
            List.of(),
            List.of("tenant-1"),
            List.of(),
            List.of(),
            null,
            Map.of(),
            true);

    final var tenant = new TenantEntity(1L, "tenant-1", "Tenant One", "desc");

    // when
    final var result = SearchQueryResponseMapper.toCamundaUser(dto, List.of(tenant));

    // then
    assertThat(result.getTenants()).hasSize(1);
    assertThat(result.getTenants().get(0).getTenantId()).isEqualTo("tenant-1");
    assertThat(result.getTenants().get(0).getName()).isEqualTo("Tenant One");
  }

  @Test
  void shouldMapJobSearchResultWithBeforeAllListenerEventType() {
    // given
    final JobEntity job =
        new JobEntity.Builder()
            .jobKey(1L)
            .type("before-all-job")
            .worker("worker1")
            .state(JobState.CREATED)
            .kind(JobKind.EXECUTION_LISTENER)
            .listenerEventType(ListenerEventType.BEFORE_ALL)
            .retries(3)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("process1")
            .processDefinitionKey(10L)
            .processInstanceKey(20L)
            .elementId("element1")
            .elementInstanceKey(30L)
            .tenantId("default")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();
    final SearchQueryResult<JobEntity> result =
        new SearchQueryResult<>(1, false, List.of(job), null, null);

    // when
    final JobSearchQueryResult response =
        SearchQueryResponseMapper.toJobSearchQueryResponse(result);

    // then
    assertThat(response.getItems()).hasSize(1);
    assertThat(response.getItems().getFirst().getListenerEventType())
        .isEqualTo(JobListenerEventTypeEnum.BEFORE_ALL);
  }

  @Test
  void shouldMapAllListenerEventTypesToJobSearchResult() {
    // given / when / then
    for (final ListenerEventType type : ListenerEventType.values()) {
      final JobEntity job =
          new JobEntity.Builder()
              .jobKey(1L)
              .type("job")
              .worker("worker")
              .state(JobState.CREATED)
              .kind(JobKind.EXECUTION_LISTENER)
              .listenerEventType(type)
              .retries(1)
              .hasFailedWithRetriesLeft(false)
              .processDefinitionId("p1")
              .processDefinitionKey(1L)
              .processInstanceKey(2L)
              .elementId("e1")
              .elementInstanceKey(3L)
              .tenantId("default")
              .creationTime(OffsetDateTime.now())
              .lastUpdateTime(OffsetDateTime.now())
              .build();
      final SearchQueryResult<JobEntity> result =
          new SearchQueryResult<>(1, false, List.of(job), null, null);

      final JobSearchQueryResult response =
          SearchQueryResponseMapper.toJobSearchQueryResponse(result);

      assertThat(response.getItems().getFirst().getListenerEventType())
          .as("ListenerEventType.%s should map without error", type)
          .isNotNull()
          .isEqualTo(JobListenerEventTypeEnum.fromValue(type.name()));
    }
  }

  @ParameterizedTest
  @EnumSource(JobKind.class)
  void shouldMapAllJobKindsToJobSearchResult(final JobKind jobKind) {
    // given
    final JobEntity job =
        new JobEntity.Builder()
            .jobKey(1L)
            .type("job")
            .worker("worker")
            .state(JobState.CREATED)
            .kind(jobKind)
            .listenerEventType(ListenerEventType.UNSPECIFIED)
            .retries(1)
            .hasFailedWithRetriesLeft(false)
            .processDefinitionId("p1")
            .processDefinitionKey(1L)
            .processInstanceKey(2L)
            .elementId("e1")
            .elementInstanceKey(3L)
            .tenantId("default")
            .creationTime(OffsetDateTime.now())
            .lastUpdateTime(OffsetDateTime.now())
            .build();
    final SearchQueryResult<JobEntity> result =
        new SearchQueryResult<>(1, false, List.of(job), null, null);

    // when
    final JobSearchQueryResult response =
        SearchQueryResponseMapper.toJobSearchQueryResponse(result);

    // then
    assertThat(response.getItems())
        .singleElement()
        .satisfies(item -> assertThat(item.getKind().getValue()).isEqualTo(jobKind.name()));
  }

  @ParameterizedTest
  @EnumSource(JobKind.class)
  void shouldMapAllJobKindsToWaitStateJobDetails(final JobKind jobKind) {
    // given
    final var jobDetails =
        new WaitStateJobDetails(111L, "job-type", jobKind, ListenerEventType.UNSPECIFIED, 3);
    final var entity =
        new WaitStateEntity.Builder()
            .waitStateKey(111L)
            .processInstanceKey(789L)
            .elementInstanceKey(111L)
            .elementId("serviceTask")
            .elementType(FlowNodeType.SERVICE_TASK)
            .rootProcessInstanceKey(999L)
            .bpmnProcessId("process1")
            .details(jobDetails)
            .tenantId("default")
            .build();

    // when
    final var result =
        SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
            new SearchQueryResult<>(1, false, List.of(entity), null, null));

    // then
    final var responseDetails = (JobWaitStateDetails) result.getItems().getFirst().getDetails();
    assertThat(responseDetails.getJobKind().getValue()).isEqualTo(jobKind.name());
  }

  @Test
  void shouldMapUnspecifiedListenerEventTypeToNullInWaitStateJobDetails() {
    // given
    final var jobDetails =
        new WaitStateJobDetails(
            111L, // jobKey
            "service-task-job", // jobType
            JobKind.BPMN_ELEMENT, // jobKind
            ListenerEventType.UNSPECIFIED, // listenerEventType — sentinel for non-listener jobs
            3); // retries
    final var entity =
        new WaitStateEntity.Builder()
            .waitStateKey(111L)
            .processInstanceKey(789L)
            .elementInstanceKey(111L)
            .elementId("serviceTask")
            .elementType(FlowNodeType.SERVICE_TASK)
            .rootProcessInstanceKey(999L)
            .bpmnProcessId("process1")
            .details(jobDetails)
            .tenantId("default")
            .build();

    // when
    final var result =
        SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
            new SearchQueryResult<>(1, false, List.of(entity), null, null));

    // then
    final var responseDetails = (JobWaitStateDetails) result.getItems().getFirst().getDetails();
    assertThat(responseDetails.getListenerEventType()).isNull();
  }

  @Test
  void shouldMapConditionWaitStateDetails() {
    // given
    final var conditionDetails =
        new WaitStateConditionDetails("= x > 5", List.of("create", "update"));
    final var entity =
        new WaitStateEntity.Builder()
            .waitStateKey(111L)
            .processInstanceKey(789L)
            .elementInstanceKey(111L)
            .elementId("cond-ice")
            .elementType(FlowNodeType.INTERMEDIATE_CATCH_EVENT)
            .rootProcessInstanceKey(999L)
            .bpmnProcessId("process1")
            .details(conditionDetails)
            .tenantId("default")
            .build();

    // when
    final var result =
        SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
            new SearchQueryResult<>(1, false, List.of(entity), null, null));

    // then
    final var responseDetails =
        (ConditionWaitStateDetails) result.getItems().getFirst().getDetails();
    assertThat(responseDetails.getExpression()).isEqualTo("= x > 5");
    assertThat(responseDetails.getEvents())
        .extracting(ConditionWaitStateDetails.EventsEnum::getValue)
        .containsExactly("create", "update");
  }

  @ParameterizedTest
  @MethodSource("waitStateDetails")
  void shouldMapWaitStateStartDate(final WaitStateDetails details) {
    // given
    final var startDate = OffsetDateTime.parse("2026-01-15T10:30:00.123Z");
    final var withStartDate = waitStateEntityWithStartDate(details, startDate);
    final var withoutStartDate = waitStateEntityWithStartDate(details, null);

    // when
    final var result =
        SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
            new SearchQueryResult<>(
                2, false, List.of(withStartDate, withoutStartDate), null, null));

    // then
    assertThat(result.getItems())
        .extracting(ElementInstanceWaitStateResult::getStartDate)
        .containsExactly("2026-01-15T10:30:00.123Z", null);
  }

  private static List<WaitStateDetails> waitStateDetails() {
    return List.of(
        new WaitStateJobDetails(111L, "job", JobKind.BPMN_ELEMENT, null, 3),
        new WaitStateMessageDetails("message", "key"),
        new WaitStateConditionDetails("= x > 5", List.of("create")),
        new WaitStateUserTaskDetails(222L, null),
        new WaitStateTimerDetails(123L, 1),
        new WaitStateSignalDetails("signal"));
  }

  private static WaitStateEntity waitStateEntityWithStartDate(
      final WaitStateDetails details, final OffsetDateTime startDate) {
    return new WaitStateEntity.Builder()
        .waitStateKey(111L)
        .processInstanceKey(789L)
        .elementInstanceKey(111L)
        .elementId("element")
        .elementType(FlowNodeType.INTERMEDIATE_CATCH_EVENT)
        .bpmnProcessId("process1")
        .details(details)
        .tenantId("default")
        .startDate(startDate)
        .build();
  }

  @Test
  void shouldMapClusterVariableGetResult() {
    // given
    final var entity =
        new ClusterVariableEntity(
            "id",
            "name",
            "value",
            null,
            false,
            ClusterVariableScope.GLOBAL,
            null,
            List.of(
                new MetadataEntry("kind", "CREDENTIAL", null),
                new MetadataEntry("schemaVersion", null, 2.0)),
            null);

    // when
    final var result = SearchQueryResponseMapper.toClusterVariableResult(entity);

    // then
    assertThat(result.getMetadata())
        .containsExactlyInAnyOrderEntriesOf(Map.of("kind", "CREDENTIAL", "schemaVersion", 2.0));
    assertThat(result.getKind()).isEqualTo(ClusterVariableKindEnum.JSON);
  }

  @Test
  void shouldMapClusterVariableGetResultWithoutMetadata() {
    // given
    final var entity =
        new ClusterVariableEntity(
            "id", "name", "value", null, false, ClusterVariableScope.GLOBAL, null, List.of(), null);

    // when
    final var result = SearchQueryResponseMapper.toClusterVariableResult(entity);

    // then
    assertThat(result.getMetadata()).isEmpty();
    assertThat(result.getKind()).isEqualTo(ClusterVariableKindEnum.JSON);
  }

  @Test
  void shouldMapClusterVariableSearchResult() {
    // given
    final var entity =
        new ClusterVariableEntity(
            "id",
            "name",
            "value",
            null,
            false,
            ClusterVariableScope.GLOBAL,
            null,
            List.of(new MetadataEntry("kind", "CREDENTIAL", null)),
            null);

    // when
    final var result = SearchQueryResponseMapper.toClusterVariableSearchResult(entity, true);

    // then
    assertThat(result.getMetadata())
        .containsExactlyInAnyOrderEntriesOf(Map.of("kind", "CREDENTIAL"));
    assertThat(result.getKind()).isEqualTo(ClusterVariableKindEnum.JSON);
  }

  @Test
  void shouldMapClusterVariableGetResultWithExplicitKind() {
    // given
    final var entity =
        new ClusterVariableEntity(
            "id",
            "name",
            "value",
            null,
            false,
            ClusterVariableScope.GLOBAL,
            null,
            List.of(),
            ClusterVariableKind.SECRET_REFERENCE);

    // when
    final var result = SearchQueryResponseMapper.toClusterVariableResult(entity);

    // then
    assertThat(result.getKind()).isEqualTo(ClusterVariableKindEnum.SECRET_REFERENCE);
  }

  @Test
  void shouldMapAgentDefinition() {
    // given
    final var entity =
        new AgentDefinitionEntity(
            123L, // agentDefinitionKey
            AgentDefinitionEntity.AgentType.AI_AGENT_TASK, // agentType
            "My Agent", // name
            "agentElement", // elementId
            "processId", // processDefinitionId
            456L, // processDefinitionKey
            2, // processDefinitionVersion
            "v1", // processDefinitionVersionTag
            "tenant"); // tenantId

    // when
    final var result = SearchQueryResponseMapper.toAgentDefinition(entity);

    // then
    assertThat(result.getAgentDefinitionKey()).isEqualTo("123");
    assertThat(result.getAgentType()).isEqualTo(AgentDefinitionTypeEnum.AI_AGENT_TASK);
    assertThat(result.getName()).isEqualTo("My Agent");
    assertThat(result.getElementId()).isEqualTo("agentElement");
    assertThat(result.getProcessDefinitionId()).isEqualTo("processId");
    assertThat(result.getProcessDefinitionKey()).isEqualTo("456");
    assertThat(result.getProcessDefinitionVersion()).isEqualTo(2);
    assertThat(result.getProcessDefinitionVersionTag()).isEqualTo("v1");
    assertThat(result.getTenantId()).isEqualTo("tenant");
  }

  @Test
  void shouldMapAgentDefinitionWithNullVersionTag() {
    // given
    final var entity =
        new AgentDefinitionEntity(
            123L,
            AgentDefinitionEntity.AgentType.EXTERNAL_AGENT,
            "My Agent",
            "agentElement",
            "processId",
            456L,
            1,
            null, // processDefinitionVersionTag is nullable
            "tenant");

    // when
    final var result = SearchQueryResponseMapper.toAgentDefinition(entity);

    // then
    assertThat(result.getProcessDefinitionVersionTag()).isNull();
  }

  @Test
  void shouldMapAgentDefinitionSearchQueryResponse() {
    // given
    final var entity =
        new AgentDefinitionEntity(
            123L,
            AgentDefinitionEntity.AgentType.AI_AGENT_SUB_PROCESS,
            "My Agent",
            "agentElement",
            "processId",
            456L,
            1,
            "v1",
            "tenant");

    // when
    final var response =
        SearchQueryResponseMapper.toAgentDefinitionSearchQueryResponse(
            new SearchQueryResult<AgentDefinitionEntity>(1, false, List.of(entity), null, null));

    // then
    assertThat(response.getItems()).hasSize(1);
    assertThat(response.getItems().getFirst().getAgentDefinitionKey()).isEqualTo("123");
  }

  /** Documents written before 8.8 (or 8.9 for jobs) lack fields; see camunda/camunda#66159. */
  @Nested
  class LegacyData {

    @Test
    void shouldMapJobWithoutProcessDefinitionAndTimestamps() {
      // given - a job imported by Operate 8.6/8.7
      final var entity =
          new JobEntity.Builder()
              .jobKey(123L)
              .type("test-type")
              .worker("test-worker")
              .state(JobState.FAILED)
              .kind(JobKind.BPMN_ELEMENT)
              .listenerEventType(ListenerEventType.UNSPECIFIED)
              .retries(0)
              .hasFailedWithRetriesLeft(false)
              .processInstanceKey(789L)
              .elementInstanceKey(111L)
              .tenantId("tenant")
              .build();

      // when
      final var job =
          SearchQueryResponseMapper.toJobSearchQueryResponse(
                  new SearchQueryResult<JobEntity>(1, false, List.of(entity), null, null))
              .getItems()
              .getFirst();

      // then
      assertThat(job.getJobKey()).isEqualTo("123");
      assertThat(job.getProcessDefinitionKey()).isNull();
      assertThat(job.getProcessDefinitionId()).isNull();
      assertThat(job.getElementId()).isNull();
      assertThat(job.getCreationTime()).isNull();
      assertThat(job.getLastUpdateTime()).isNull();
    }

    @Test
    void shouldMapElementInstanceWithoutProcessDefinition() {
      // given - an element instance imported by Operate 8.1
      final var entity =
          new FlowNodeInstanceEntity(
              123L, // flowNodeInstanceKey
              456L, // processInstanceKey
              null, // rootProcessInstanceKey
              null, // processDefinitionKey
              null, // startDate
              null, // endDate
              "flowNodeId", // flowNodeId
              null, // flowNodeName
              null, // treePath
              FlowNodeType.SERVICE_TASK, // type
              FlowNodeState.ACTIVE, // state
              true, // hasIncident
              222L, // incidentKey
              null, // processDefinitionId
              "tenant", // tenantId
              null); // level

      // when
      final var response = SearchQueryResponseMapper.toElementInstance(entity);

      // then
      assertThat(response.getElementInstanceKey()).isEqualTo("123");
      assertThat(response.getProcessDefinitionKey()).isNull();
      assertThat(response.getProcessDefinitionId()).isNull();
    }

    @Test
    void shouldMapSequenceFlowWithoutProcessDefinition() {
      // given - a sequence flow imported by Operate 8.1
      final var entity =
          new SequenceFlowEntity.Builder()
              .sequenceFlowId("flow1")
              .flowNodeId("task1")
              .processInstanceKey(789L)
              .tenantId("tenant")
              .build();

      // when
      final var sequenceFlow =
          SearchQueryResponseMapper.toSequenceFlowsResult(List.of(entity)).getItems().getFirst();

      // then
      assertThat(sequenceFlow.getSequenceFlowId()).isEqualTo("flow1");
      assertThat(sequenceFlow.getProcessDefinitionKey()).isNull();
      assertThat(sequenceFlow.getProcessDefinitionId()).isNull();
    }

    @Test
    void shouldMapCorrelatedMessageSubscriptionWithoutProcessDefinitionKey() {
      // given - a process message subscription correlation exported by 8.8
      final var entity =
          CorrelatedMessageSubscriptionEntity.builder()
              .correlationTime(OffsetDateTime.now())
              .flowNodeId("messageCatch")
              .messageKey(222L)
              .messageName("testMessage")
              .partitionId(1)
              .processDefinitionId("processId")
              .processInstanceKey(789L)
              .subscriptionKey(333L)
              .tenantId("tenant")
              .build();

      // when
      final var subscription =
          SearchQueryResponseMapper.toCorrelatedMessageSubscriptionSearchQueryResponse(
                  new SearchQueryResult<CorrelatedMessageSubscriptionEntity>(
                      1, false, List.of(entity), null, null))
              .getItems()
              .getFirst();

      // then
      assertThat(subscription.getSubscriptionKey()).isEqualTo("333");
      assertThat(subscription.getProcessDefinitionKey()).isNull();
    }
  }

  @Nested
  class AgentHistoryItemResult {

    @Test
    void shouldMapTextContentItem() {
      // given
      final var producedAt = OffsetDateTime.parse("2025-01-01T10:00:00Z");
      final var entity =
          new AgentInstanceHistoryEntity(
              100L,
              "history-item-1",
              200L,
              300L,
              400L,
              500L,
              "process-1",
              "tenant-1",
              600L,
              "lease-1",
              3,
              AgentInstanceHistoryRole.USER,
              List.of(new ContentItem(ContentType.TEXT, "Hello", null, null)),
              List.of(),
              new Metrics(10L, 20L, 30L, 40L, 50L, 60L),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              producedAt);

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getHistoryItemKey()).isEqualTo("100");
      assertThat(result.getHistoryItemId()).isEqualTo("history-item-1");
      assertThat(result.getAgentInstanceKey()).isEqualTo("200");
      assertThat(result.getElementInstanceKey()).isEqualTo("300");
      assertThat(result.getJobKey()).isEqualTo("600");
      assertThat(result.getJobLeaseToken()).isEqualTo("lease-1");
      assertThat(result.getLoopIteration()).isEqualTo(3);
      assertThat(result.getRole().getValue()).isEqualTo("USER");
      assertThat(result.getCommitStatus().getValue()).isEqualTo("COMMITTED");
      assertThat(result.getMetrics().getInputTokens()).isEqualTo(10);
      assertThat(result.getMetrics().getOutputTokens()).isEqualTo(20);
      assertThat(result.getMetrics().getReasoningTokenCount()).isEqualTo(30);
      assertThat(result.getMetrics().getCacheCreationTokenCount()).isEqualTo(40);
      assertThat(result.getMetrics().getCacheReadTokenCount()).isEqualTo(50);
      assertThat(result.getMetrics().getDurationMs()).isEqualTo(60);
      assertThat(result.getContent()).hasSize(1);
      assertThat(result.getContent().get(0).getContentType()).isEqualTo("TEXT");
    }

    @Test
    void shouldMapDocumentContentItem() {
      // given
      final var docMeta =
          new DocumentMetadata("text/pdf", "report.pdf", null, 1024L, "pd-1", 999L, Map.of());
      final var docRef = new DocumentReference("store-1", "doc-1", "hash-abc", docMeta);
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "pd-1",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.ASSISTANT,
              List.of(new ContentItem(ContentType.DOCUMENT, null, docRef, null)),
              List.of(),
              new Metrics(0L, 0L, null, null, null, 0L),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.PENDING,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getContent()).hasSize(1);
      final var content = result.getContent().get(0);
      assertThat(content.getContentType()).isEqualTo("DOCUMENT");
      assertThat(result.getRole().getValue()).isEqualTo("ASSISTANT");
    }

    @Test
    void shouldMapDocumentHandleAndDeliveryAndReadAbsentDeliveryAsContent() {
      // given
      final var docRef = documentReference("doc-1");
      final var handle =
          Map.<String, Object>of(
              "type", "camunda.agenticai.documentHandle", "id", "doc_8e43b2a46a99");
      final var entity =
          historyEntity(
              List.of(
                  new ContentItem(ContentType.DOCUMENT, null, docRef, null),
                  new ContentItem(ContentType.DOCUMENT, null, docRef, null, handle, "REFERENCE"),
                  new ContentItem(ContentType.DOCUMENT, null, docRef, null, null, "reference")),
              List.of());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then — a block without a handle has none; one without a delivery was content
      final var content =
          result.getContent().stream().map(AgentInstanceDocumentContent.class::cast).toList();
      assertThat(content)
          .extracting(
              c ->
                  c.getHandle() == null
                      ? null
                      : c.getHandle().getType() + "/" + c.getHandle().getId(),
              AgentInstanceDocumentContent::getDelivery)
          .containsExactly(
              tuple(null, AgentInstanceDocumentDeliveryEnum.CONTENT),
              tuple(
                  "camunda.agenticai.documentHandle/doc_8e43b2a46a99",
                  AgentInstanceDocumentDeliveryEnum.REFERENCE),
              tuple(null, AgentInstanceDocumentDeliveryEnum.REFERENCE));
    }

    @Test
    void shouldMapArgumentDocumentsOfToolCalls() {
      // given
      final var handle =
          Map.<String, Object>of(
              "type", "camunda.agenticai.documentHandle", "id", "doc_5a7d3c1e9b02");
      final var entity =
          historyEntity(
              List.of(),
              List.of(
                  new AgentInstanceHistoryEntity.ToolCall(
                      "call-1",
                      "read",
                      "readElement",
                      Map.of(),
                      List.of(
                          new AgentInstanceHistoryEntity.DocumentEntry(
                              handle, documentReference("doc-9")))),
                  new AgentInstanceHistoryEntity.ToolCall(
                      "call-2", "search", "searchElement", Map.of())));

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getToolCalls()).hasSize(2);
      assertThat(result.getToolCalls().get(0).getArgumentDocuments())
          .singleElement()
          .satisfies(
              entry -> {
                assertThat(entry.getHandle().getType())
                    .isEqualTo("camunda.agenticai.documentHandle");
                assertThat(entry.getHandle().getId()).isEqualTo("doc_5a7d3c1e9b02");
                assertThat(entry.getDocumentReference().getDocumentId()).isEqualTo("doc-9");
              });
      assertThat(result.getToolCalls().get(1).getArgumentDocuments()).isEmpty();
    }

    private static DocumentReference documentReference(final String documentId) {
      final var docMeta =
          new DocumentMetadata("text/pdf", "report.pdf", null, 1024L, "pd-1", 999L, Map.of());
      return new DocumentReference("store-1", documentId, "hash-abc", docMeta);
    }

    private static AgentInstanceHistoryEntity historyEntity(
        final List<ContentItem> content,
        final List<AgentInstanceHistoryEntity.ToolCall> toolCalls) {
      return new AgentInstanceHistoryEntity(
          1L,
          "history-item-1",
          2L,
          3L,
          4L,
          5L,
          "pd-1",
          "<default>",
          6L,
          "",
          1,
          AgentInstanceHistoryRole.USER,
          content,
          toolCalls,
          null,
          null,
          null,
          null,
          null,
          null,
          AgentInstanceHistoryCommitStatus.PENDING,
          OffsetDateTime.now());
    }

    @Test
    void shouldMapNullContentAndToolCallsAsEmptyLists() {
      // given
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.TOOL_RESULT,
              null,
              null,
              new Metrics(0L, 0L, null, null, null, 0L),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.DISCARDED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getContent()).isEmpty();
      assertThat(result.getToolCalls()).isEmpty();
    }

    @Test
    void shouldMapToolCalls() {
      // given
      final var toolCall = new ToolCall("tc-1", "MyTool", "elem-1", Map.of("param", "value"));
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.ASSISTANT,
              List.of(),
              List.of(toolCall),
              new Metrics(5L, 10L, null, null, null, 100L),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getToolCalls()).hasSize(1);
      assertThat(result.getToolCalls().get(0).getToolCallId()).isEqualTo("tc-1");
      assertThat(result.getToolCalls().get(0).getToolName()).isEqualTo("MyTool");
      assertThat(result.getToolCalls().get(0).getElementId()).isEqualTo("elem-1");
    }

    @Test
    void shouldWrapEntityListInSearchQueryResult() {
      // given
      final var entity =
          new AgentInstanceHistoryEntity(
              42L,
              "history-item-1",
              7L,
              8L,
              9L,
              10L,
              "",
              "<default>",
              11L,
              "",
              1,
              AgentInstanceHistoryRole.USER,
              List.of(),
              List.of(),
              new Metrics(0L, 0L, null, null, null, 0L),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());
      final var queryResult = new SearchQueryResult<>(1L, false, List.of(entity), null, null);

      // when
      final var response = SearchQueryResponseMapper.toAgentHistorySearchQueryResponse(queryResult);

      // then
      assertThat(response.getItems()).hasSize(1);
      assertThat(response.getItems().get(0).getHistoryItemKey()).isEqualTo("42");
    }

    @Test
    void shouldReturnNullMetricsWhenEntityMetricsIsNull() {
      // given — metrics null means they were never provided at creation time
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.USER,
              List.of(),
              List.of(),
              null,
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getMetrics()).isNull();
    }

    @Test
    void shouldMapPartialMetricsWithNullDurationMs() {
      // given — inputTokens and outputTokens set, durationMs absent
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.ASSISTANT,
              List.of(),
              List.of(),
              new Metrics(100L, 200L, null, null, null, null),
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getMetrics()).isNotNull();
      assertThat(result.getMetrics().getInputTokens()).isEqualTo(100L);
      assertThat(result.getMetrics().getOutputTokens()).isEqualTo(200L);
      assertThat(result.getMetrics().getReasoningTokenCount()).isNull();
      assertThat(result.getMetrics().getCacheCreationTokenCount()).isNull();
      assertThat(result.getMetrics().getCacheReadTokenCount()).isNull();
      assertThat(result.getMetrics().getDurationMs()).isNull();
    }

    @Test
    void shouldMapConfigurationFields() {
      // given — a CONFIGURATION item that touched tools/model/provider/limits/systemPrompt
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.CONFIGURATION,
              List.of(),
              List.of(),
              null,
              List.of(new Tool("search", "Searches the web", "Task_1")),
              "gpt-4o",
              "openai",
              new Limits(1000L, 10, 5),
              List.of(
                  new ContentItem(ContentType.TEXT, "You are a helpful assistant.", null, null)),
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getHistoryItemId()).isEqualTo("history-item-1");
      assertThat(result.getRole().getValue()).isEqualTo("CONFIGURATION");
      assertThat(result.getTools()).hasSize(1);
      assertThat(result.getTools().get(0).getName()).isEqualTo("search");
      assertThat(result.getTools().get(0).getDescription()).isEqualTo("Searches the web");
      assertThat(result.getTools().get(0).getElementId()).isEqualTo("Task_1");
      assertThat(result.getModel()).isEqualTo("gpt-4o");
      assertThat(result.getProvider()).isEqualTo("openai");
      assertThat(result.getLimits().getMaxTokens()).isEqualTo(1000L);
      assertThat(result.getLimits().getMaxModelCalls()).isEqualTo(10);
      assertThat(result.getLimits().getMaxToolCalls()).isEqualTo(5);
      assertThat(result.getSystemPrompt()).hasSize(1);
      assertThat(result.getSystemPrompt().get(0).getContentType()).isEqualTo("TEXT");
    }

    @Test
    void shouldMapEmptyToolsAndSystemPromptAndSentinelLimitsWhenUntouched() {
      // given — a non-CONFIGURATION item; tools/model/provider/limits/systemPrompt are untouched
      final var entity =
          new AgentInstanceHistoryEntity(
              1L,
              "history-item-1",
              2L,
              3L,
              4L,
              5L,
              "",
              "<default>",
              6L,
              "",
              1,
              AgentInstanceHistoryRole.USER,
              List.of(),
              List.of(),
              null,
              null,
              null,
              null,
              null,
              null,
              AgentInstanceHistoryCommitStatus.COMMITTED,
              OffsetDateTime.now());

      // when
      final var result = SearchQueryResponseMapper.toAgentHistoryItemResult(entity);

      // then
      assertThat(result.getTools()).isEmpty();
      assertThat(result.getModel()).isNull();
      assertThat(result.getProvider()).isNull();
      assertThat(result.getLimits().getMaxTokens()).isEqualTo(-1L);
      assertThat(result.getLimits().getMaxModelCalls()).isEqualTo(-1);
      assertThat(result.getLimits().getMaxToolCalls()).isEqualTo(-1);
      assertThat(result.getSystemPrompt()).isEmpty();
    }
  }

  @Nested
  class CaseMapping {

    @Test
    void shouldMapCaseEntityWithStages() {
      // given
      final var entity =
          new CaseEntity(
              2251799813685251L,
              2251799813685249L,
              "loan-case",
              "<default>",
              "B-1",
              "Loan for Alice",
              CaseState.SUSPENDED,
              List.of(
                  new CaseStageEntity(
                      2251799813685251L,
                      "stage-a",
                      "Stage A",
                      true,
                      false,
                      CaseStageState.ACTIVE,
                      List.of("stage-b")),
                  new CaseStageEntity(
                      2251799813685251L,
                      "stage-b",
                      "Stage B",
                      false,
                      true,
                      CaseStageState.NOT_STARTED,
                      List.of())));

      // when
      final var result = SearchQueryResponseMapper.toCaseResult(entity);

      // then
      assertThat(result.getCaseKey()).isEqualTo("2251799813685251");
      assertThat(result.getProcessInstanceKey()).isEqualTo("2251799813685249");
      assertThat(result.getProcessDefinitionId()).isEqualTo("loan-case");
      assertThat(result.getTenantId()).isEqualTo("<default>");
      assertThat(result.getBusinessId()).isEqualTo("B-1");
      assertThat(result.getTitle()).isEqualTo("Loan for Alice");
      assertThat(result.getState()).isEqualTo(CaseStateEnum.SUSPENDED);
      assertThat(result.getStages())
          .containsExactly(
              CaseStageResult.Builder.create()
                  .elementId("stage-a")
                  .name("Stage A")
                  .start(true)
                  .alternative(false)
                  .state(CaseStageStateEnum.ACTIVE)
                  .nextStageIds(List.of("stage-b"))
                  .build(),
              CaseStageResult.Builder.create()
                  .elementId("stage-b")
                  .name("Stage B")
                  .start(false)
                  .alternative(true)
                  .state(CaseStageStateEnum.NOT_STARTED)
                  .nextStageIds(List.of())
                  .build());
    }
  }
}

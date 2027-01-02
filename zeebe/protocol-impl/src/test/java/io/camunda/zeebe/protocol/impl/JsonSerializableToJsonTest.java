/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl;

import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_USERNAME;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapArray;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.protocol.impl.encoding.AgentInfo;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.InternalOperationReference;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.CopiedRecord;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.impl.record.value.AsyncRequestRecord;
import io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess.AdHocSubProcessInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentdefinition.AgentDefinitionRecord;
import io.camunda.zeebe.protocol.impl.record.value.agenthistory.AgentHistoryEmbeddedToolCall;
import io.camunda.zeebe.protocol.impl.record.value.agenthistory.AgentHistoryMessageContent;
import io.camunda.zeebe.protocol.impl.record.value.agenthistory.AgentHistoryRecord;
import io.camunda.zeebe.protocol.impl.record.value.agenthistorybatch.AgentHistoryBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentinstance.AgentInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentinstance.AgentInstanceTool;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.IdentitySetupRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.MappingRuleRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationChunkRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationExecutionItem;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationExecutionRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationItem;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationJobUpdatePlan;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationLifecycleManagementRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationProcessInstanceMigrationPlan;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationProcessInstanceModificationPlan;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.impl.record.value.clock.ClockRecord;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.impl.record.value.clustervariable.ClusterVariableRecord;
import io.camunda.zeebe.protocol.impl.record.value.compensation.CompensationSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.conditional.ConditionalEvaluationRecord;
import io.camunda.zeebe.protocol.impl.record.value.conditional.ConditionalSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.decision.DecisionEvaluationRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DecisionRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DecisionRequirementsRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessDefinitionRestoreRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ResourceRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ResourceReexportRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.error.ErrorRecord;
import io.camunda.zeebe.protocol.impl.record.value.escalation.EscalationRecord;
import io.camunda.zeebe.protocol.impl.record.value.expression.ExpressionRecord;
import io.camunda.zeebe.protocol.impl.record.value.globallistener.GlobalListenerBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.globallistener.GlobalListenerRecord;
import io.camunda.zeebe.protocol.impl.record.value.group.GroupRecord;
import io.camunda.zeebe.protocol.impl.record.value.history.HistoryDeletionRecord;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResult;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultActivateElement;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultCorrections;
import io.camunda.zeebe.protocol.impl.record.value.jobmetrics.JobMetrics;
import io.camunda.zeebe.protocol.impl.record.value.jobmetrics.JobMetricsBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.jobmetrics.StatusMetrics;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageCorrelationRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.ProcessMessageSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.metrics.UsageMetricRecord;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyAuthorizationDeleteEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyDeleteEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyMembershipEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionResolvedVersion;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.BufferedCommandRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ElementInstanceWalkRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBusinessIdRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationStartInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationMappingInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationActivateInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationMoveInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationTerminateInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationVariableInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.RuntimeInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.resource.ResourceDeletionRecord;
import io.camunda.zeebe.protocol.impl.record.value.scaling.ScaleRecord;
import io.camunda.zeebe.protocol.impl.record.value.secretreference.SecretReferenceRecord;
import io.camunda.zeebe.protocol.impl.record.value.signal.SignalRecord;
import io.camunda.zeebe.protocol.impl.record.value.signal.SignalSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.impl.record.value.timer.TimerRecord;
import io.camunda.zeebe.protocol.impl.record.value.user.UserRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskLookupRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableDocumentRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.ChannelType;
import io.camunda.zeebe.protocol.record.JsonSerializable;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.HistoryDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.AgentDefinitionType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryContentType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRole;
import io.camunda.zeebe.protocol.record.value.AgentInstanceStatus;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.BpmnEventType;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ClusterVariableKind;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.GlobalListenerSource;
import io.camunda.zeebe.protocol.record.value.HistoryDeletionType;
import io.camunda.zeebe.protocol.record.value.JobResultType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateEntityType;
import io.camunda.zeebe.protocol.record.value.ProbeEndReason;
import io.camunda.zeebe.protocol.record.value.ProbeOutcome;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.ResolutionState;
import io.camunda.zeebe.protocol.record.value.ResourceType;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.protocol.record.value.TenantFilter;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.UsageMetricRecordValue.EventType;
import io.camunda.zeebe.protocol.record.value.UsageMetricRecordValue.IntervalType;
import io.camunda.zeebe.protocol.record.value.UserTaskLifecycleState;
import io.camunda.zeebe.protocol.record.value.VariableDocumentUpdateSemantic;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.test.util.JsonUtil;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class JsonSerializableToJsonTest {

  private static final String VARIABLES_JSON = "{'foo':'bar'}";
  private static final DirectBuffer VARIABLES_MSGPACK =
      new UnsafeBuffer(MsgPackConverter.convertToMsgPack(VARIABLES_JSON));

  private static final String USAGE_METRICS_JSON = "{'tenant1': 5}";
  private static final DirectBuffer USAGE_METRICS_MSGPACK =
      new UnsafeBuffer(MsgPackConverter.convertToMsgPack(USAGE_METRICS_JSON));

  private static final RuntimeException RUNTIME_EXCEPTION = new RuntimeException("test");
  private static final String STACK_TRACE;

  static {
    final var stringWriter = new StringWriter();
    final var pw = new PrintWriter(stringWriter);
    RUNTIME_EXCEPTION.printStackTrace(pw);

    STACK_TRACE = stringWriter.toString();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("records")
  void shouldConvertJsonSerializableToJson(
      @SuppressWarnings("unused") final String testDisplayName,
      final Supplier<JsonSerializable> actualRecordSupplier,
      final String expectedJson) {
    // given

    // when
    final String json = actualRecordSupplier.get().toJson();

    // then
    JsonUtil.assertEquality(json, expectedJson);
  }

  private static Object[][] records() {
    return new Object[][] {
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// Record
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "Record",
        (Supplier<JsonSerializable>)
            () -> {
              final var recordMetadata = new RecordMetadata();

              final DeploymentIntent intent = DeploymentIntent.CREATE;
              final int protocolVersion = 1;
              final var brokerVersion = new VersionInfo(1, 2, 3);
              final ValueType valueType = ValueType.DEPLOYMENT;

              final RecordType recordType = RecordType.COMMAND;
              final String rejectionReason = "fails";
              final RejectionType rejectionType = RejectionType.INVALID_ARGUMENT;
              final int requestId = 23;
              final int requestStreamId = 1;

              final var authInfo = AuthInfo.ofClaims(Map.of(AUTHORIZED_USERNAME, "foo"));
              final AgentInfo agentInfo = new AgentInfo().setElementId("agent-element");
              recordMetadata
                  .intent(intent)
                  .protocolVersion(protocolVersion)
                  .brokerVersion(brokerVersion)
                  .recordVersion(10)
                  .valueType(valueType)
                  .recordType(recordType)
                  .rejectionReason(rejectionReason)
                  .rejectionType(rejectionType)
                  .requestId(requestId)
                  .requestStreamId(requestStreamId)
                  .authorization(authInfo)
                  .agent(agentInfo)
                  .requestChannelType(ChannelType.MCP)
                  .requestToolName("myTool")
                  .operationReference(1234)
                  .batchOperationReference(5678)
                  .internalOperation(InternalOperationReference.policyUpdate(9012));

              final String resourceName = "resource";
              final String processName = "Test Process";
              final DirectBuffer resource = wrapString("contents");
              final String bpmnProcessId = "testProcess";
              final long processDefinitionKey = 123;
              final int processVersion = 12;
              final DirectBuffer checksum = wrapString("checksum");

              final var record = new DeploymentRecord();
              record
                  .resources()
                  .add()
                  .setResourceName(wrapString(resourceName))
                  .setResource(resource);
              record
                  .processesMetadata()
                  .add()
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setKey(processDefinitionKey)
                  .setResourceName(wrapString(resourceName))
                  .setProcessName(wrapString(processName))
                  .setVersion(processVersion)
                  .setChecksum(checksum);

              final int key = 1234;
              final int position = 4321;
              final int sourcePosition = 231;
              final long timestamp = 2191L;

              return new CopiedRecord<>(
                  record, recordMetadata, key, 0, position, sourcePosition, timestamp);
            },
        """
                {
                  "valueType": "DEPLOYMENT",
                  "key": 1234,
                  "position": 4321,
                  "timestamp": 2191,
                  "recordType": "COMMAND",
                  "intent": "CREATE",
                  "partitionId": 0,
                  "rejectionType": "INVALID_ARGUMENT",
                  "rejectionReason": "fails",
                  "brokerVersion": "1.2.3",
                  "authorizations": {
                    "authorized_username" : "foo"
                  },
                  "agent": {
                    "elementId": "agent-element"
                  },
                  "requestChannelType": "MCP",
                  "requestToolName": "myTool",
                  "recordVersion": 10,
                  "operationReference": 1234,
                  "batchOperationReference": 5678,
                  "internalOperationReference": 9012,
                  "internalOperationType": 1,
                  "sourceRecordPosition": 231,
                  "value": {
                    "processesMetadata": [
                      {
                        "version": 12,
                        "bpmnProcessId": "testProcess",
                        "resourceName": "resource",
                        "processName": "Test Process",
                        "checksum": "Y2hlY2tzdW0=",
                        "processDefinitionKey": 123,
                        "duplicate": false,
                        "tenantId": "<default>",
                        "deploymentKey": -1,
                        "versionTag": ""
                      }
                    ],
                    "resources": [
                      {
                        "resourceName": "resource",
                        "resource": "Y29udGVudHM="
                      }
                    ],
                    "decisionsMetadata": [],
                    "resourceMetadata":[],
                    "decisionRequirementsMetadata": [],
                    "formMetadata": [],
                    "tenantId": "<default>",
                    "deploymentKey": -1
                  }
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      /////////////////////////////////////// Empty Record
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "Empty Record",
        (Supplier<JsonSerializable>)
            () -> {
              final var record = new DeploymentRecord();
              final var metadata = new RecordMetadata().brokerVersion(new VersionInfo(0, 0, 0));
              final int key = -1;
              final int partitionId = -1;
              final int position = -1;
              final int sourcePosition = -1;
              final int timestamp = -1;
              return new CopiedRecord<>(
                  record, metadata, key, partitionId, position, sourcePosition, timestamp);
            },
        """
                {
                  "key": -1,
                  "position": -1,
                  "sourceRecordPosition": -1,
                  "partitionId": -1,
                  "timestamp": -1,
                  "recordType": "NULL_VAL",
                  "valueType": "NULL_VAL",
                  "intent": null,
                  "rejectionType": "NULL_VAL",
                  "rejectionReason": "",
                  "brokerVersion": "0.0.0",
                  "authorizations": {},
                  "agent": null,
                  "requestChannelType": null,
                  "requestToolName": "",
                  "recordVersion": 1,
                  "operationReference": -1,
                  "batchOperationReference": -1,
                  "internalOperationReference": -1,
                  "internalOperationType": 0,
                  "value": {
                      "resources": [],
                      "decisionRequirementsMetadata": [],
                      "processesMetadata": [],
                      "resourceMetadata":[],
                      "decisionsMetadata": [],
                      "formMetadata": [],
                      "tenantId": "<default>",
                      "deploymentKey":-1
                  }
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// DeploymentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "DeploymentRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String resourceName = "resource";
              final DirectBuffer resource = wrapString("contents");
              final String bpmnProcessId = "testProcess";
              final long processDefinitionKey = 123;
              final int processVersion = 12;
              final DirectBuffer checksum = wrapString("checksum");
              final long deploymentKey = 1234;
              final String versionTag = "v1.0";
              final String processName = "Test Process";
              final var record = new DeploymentRecord();
              record
                  .setDeploymentKey(deploymentKey)
                  .resources()
                  .add()
                  .setResourceName(wrapString(resourceName))
                  .setResource(resource);
              record
                  .processesMetadata()
                  .add()
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setKey(processDefinitionKey)
                  .setResourceName(wrapString(resourceName))
                  .setProcessName(wrapString(processName))
                  .setVersion(processVersion)
                  .setChecksum(checksum)
                  .setDuplicate(true)
                  .setDeploymentKey(deploymentKey)
                  .setVersionTag(versionTag);
              record
                  .decisionRequirementsMetadata()
                  .add()
                  .setDecisionRequirementsId("drg-id")
                  .setDecisionRequirementsName("drg-name")
                  .setDecisionRequirementsVersion(1)
                  .setDecisionRequirementsKey(1L)
                  .setNamespace("namespace")
                  .setResourceName("resource-name")
                  .setChecksum(checksum)
                  .setDuplicate(true)
                  .setDeploymentKey(deploymentKey);
              record
                  .decisionsMetadata()
                  .add()
                  .setDecisionId("decision-id")
                  .setDecisionName("decision-name")
                  .setVersion(1)
                  .setDecisionKey(2L)
                  .setDecisionRequirementsKey(1L)
                  .setDecisionRequirementsId("drg-id")
                  .setDeploymentKey(deploymentKey)
                  .setVersionTag(versionTag)
                  .setDuplicate(true);
              record
                  .formMetadata()
                  .add()
                  .setFormId("form-id")
                  .setVersion(1)
                  .setFormKey(1L)
                  .setResourceName("form1.form")
                  .setChecksum(checksum)
                  .setDeploymentKey(deploymentKey)
                  .setDuplicate(true)
                  .setVersionTag(versionTag);
              record.setTenantId("tenant-23");
              return record;
            },
        """
                {
                  "resources": [
                    {
                      "resourceName": "resource",
                      "resource": "Y29udGVudHM="
                    }
                  ],
                  "processesMetadata": [
                    {
                      "checksum": "Y2hlY2tzdW0=",
                      "bpmnProcessId": "testProcess",
                      "version": 12,
                      "processDefinitionKey": 123,
                      "resourceName": "resource",
                      "processName": "Test Process",
                      "duplicate": true,
                      "tenantId": "<default>",
                      "deploymentKey": 1234,
                      "versionTag": "v1.0"
                    }
                  ],
                  "decisionsMetadata": [
                    {
                      "version": 1,
                      "decisionRequirementsId": "drg-id",
                      "decisionRequirementsKey": 1,
                      "decisionId": "decision-id",
                      "decisionName": "decision-name",
                      "decisionKey": 2,
                      "duplicate": true,
                      "tenantId": "<default>",
                      "deploymentKey": 1234,
                      "versionTag": "v1.0"
                    }
                  ],
                  "decisionRequirementsMetadata": [
                    {
                      "decisionRequirementsId": "drg-id",
                      "decisionRequirementsName": "drg-name",
                      "decisionRequirementsVersion": 1,
                      "decisionRequirementsKey": 1,
                      "namespace": "namespace",
                      "resourceName": "resource-name",
                      "checksum": "Y2hlY2tzdW0=",
                      "duplicate": true,
                      "tenantId": "<default>",
                      "deploymentKey": 1234
                    }
                  ],
                  "formMetadata": [
                  {
                      "checksum": "Y2hlY2tzdW0=",
                      "formId": "form-id",
                      "version": 1,
                      "formKey": 1,
                      "resourceName": "form1.form",
                      "duplicate": true,
                      "tenantId": "<default>",
                      "deploymentKey": 1234,
                      "versionTag": "v1.0"
                    }
                  ],
                  "resourceMetadata":[],
                  "tenantId": "tenant-23",
                  "deploymentKey": 1234
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// DeploymentDistributionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "DeploymentDistributionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new DeploymentDistributionRecord();
              record.setPartition(2);
              return record;
            },
        """
                {
                  "partitionId": 2
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// Empty DeploymentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "Empty DeploymentRecord",
        (Supplier<UnifiedRecordValue>) DeploymentRecord::new,
        """
                {
                  "resources": [],
                  "processesMetadata": [],
                  "decisionsMetadata": [],
                  "decisionRequirementsMetadata": [],
                  "formMetadata": [],
                  "resourceMetadata":[],
                  "tenantId": "<default>",
                  "deploymentKey": -1
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// ProcessRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "ProcessRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String resourceName = "resource";
              final DirectBuffer resource = wrapString("contents");
              final String bpmnProcessId = "testProcess";
              final long processDefinitionKey = 123;
              final int processVersion = 12;
              final DirectBuffer checksum = wrapString("checksum");
              final long deploymentKey = 1234;
              final String versionTag = "v1.0";

              final var record = new ProcessRecord();
              record
                  .setResourceName(wrapString(resourceName))
                  .setResource(resource)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setKey(processDefinitionKey)
                  .setResourceName(wrapString(resourceName))
                  .setVersion(processVersion)
                  .setChecksum(checksum)
                  .setDeploymentKey(deploymentKey)
                  .setVersionTag(versionTag);

              return record;
            },
        """
                {
                  "resourceName": "resource",
                  "resource": "Y29udGVudHM=",
                  "checksum": "Y2hlY2tzdW0=",
                  "bpmnProcessId": "testProcess",
                  "processName": "",
                  "version": 12,
                  "processDefinitionKey": 123,
                  "resourceName": "resource",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": 1234,
                  "versionTag": "v1.0"
                }
                """
      },
      new Object[] {
        "ProcessRecord (with empty deployment key and version tag)",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String resourceName = "resource";
              final DirectBuffer resource = wrapString("contents");
              final String bpmnProcessId = "testProcess";
              final long processDefinitionKey = 123;
              final int processVersion = 12;
              final DirectBuffer checksum = wrapString("checksum");

              final var record = new ProcessRecord();
              record
                  .setResourceName(wrapString(resourceName))
                  .setResource(resource)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setKey(processDefinitionKey)
                  .setResourceName(wrapString(resourceName))
                  .setVersion(processVersion)
                  .setChecksum(checksum);

              return record;
            },
        """
                {
                  "resourceName": "resource",
                  "resource": "Y29udGVudHM=",
                  "checksum": "Y2hlY2tzdW0=",
                  "bpmnProcessId": "testProcess",
                  "processName": "",
                  "version": 12,
                  "processDefinitionKey": 123,
                  "resourceName": "resource",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": -1,
                  "versionTag": ""
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// ErrorRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "ErrorRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new ErrorRecord();
              record.initErrorRecord(RUNTIME_EXCEPTION, 123);
              record.setProcessInstanceKey(4321);
              record.setStorageOrdinal(1234);
              return record;
            },
        errorRecordAsJson(4321, 1234)
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// Empty ErrorRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "Empty ErrorRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new ErrorRecord();
              record.initErrorRecord(RUNTIME_EXCEPTION, 123);
              return record;
            },
        errorRecordAsJson(-1, 0)
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// ExpressionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "ExpressionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new ExpressionRecord();
              record
                  .setExpression("=10 + 5")
                  .setResultValue(wrapString("15"))
                  .setScopeKey(1)
                  .setStorageOrdinal(1234)
                  .setTenantId("test-tenant")
                  .setWarnings(List.of("warning1", "warning2"))
                  .setVariables(VARIABLES_MSGPACK)
                  .addReferencedSecret("default", "token");
              return record;
            },
        """
                {
                  "tenantId":"test-tenant",
                  "expression":"=10 + 5",
                  "resultValue":49,
                  "scopeKey":1,
                  "storageOrdinal":1234,
                  "warnings":["warning1","warning2"],
                  "variables":{
                    "foo":"bar"
                  },
                  "referencedSecrets":[
                    {
                      "storeId":"default",
                      "secretReference":"token"
                    }
                  ]
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// IncidentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "IncidentRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long elementInstanceKey = 34;
              final long processDefinitionKey = 134;
              final long processInstanceKey = 10;
              final String elementId = "activity";
              final String bpmnProcessId = "process";
              final String errorMessage = "error";
              final ErrorType errorType = ErrorType.IO_MAPPING_ERROR;
              final long jobKey = 123;
              final var elementInstancePath = List.of(List.of(101L, 102L), List.of(103L, 104L));
              final var processDefinitionPath = List.of(101L, 102L);
              final var callingElementPath = List.of(12345, 67890);
              final int storageOrdinal = 5;
              return new IncidentRecord()
                  .setElementInstanceKey(elementInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setElementId(wrapString(elementId))
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setErrorMessage(errorMessage)
                  .setErrorType(errorType)
                  .setJobKey(jobKey)
                  .setVariableScopeKey(elementInstanceKey)
                  .setElementInstancePath(elementInstancePath)
                  .setProcessDefinitionPath(processDefinitionPath)
                  .setCallingElementPath(callingElementPath)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "errorType": "IO_MAPPING_ERROR",
                  "errorMessage": "error",
                  "bpmnProcessId": "process",
                  "processDefinitionKey": 134,
                  "processInstanceKey": 10,
                  "elementId": "activity",
                  "elementInstanceKey": 34,
                  "jobKey": 123,
                  "variableScopeKey": 34,
                  "tenantId": "<default>",
                  "elementInstancePath":[[101, 102], [103, 104]],
                  "processDefinitionPath": [101, 102],
                  "callingElementPath": [12345, 67890],
                  "rootProcessInstanceKey": 101,
                  "storageOrdinal": 5
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// Empty IncidentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      new Object[] {
        "Empty IncidentRecord",
        (Supplier<UnifiedRecordValue>) IncidentRecord::new,
        """
                {
                  "errorType": "UNKNOWN",
                  "errorMessage": "",
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "processInstanceKey": -1,
                  "elementId": "",
                  "elementInstanceKey": -1,
                  "jobKey": -1,
                  "variableScopeKey": -1,
                  "tenantId": "<default>",
                  "elementInstancePath":[],
                  "processDefinitionPath":[],
                  "callingElementPath":[],
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// JobBatchRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "JobBatchRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int amount = 1;
              final long timeout = 2L;
              final String type = "type";
              final String worker = "worker";

              final JobBatchRecord record =
                  new JobBatchRecord()
                      .setMaxJobsToActivate(amount)
                      .setTimeout(timeout)
                      .setType(type)
                      .setWorker(worker)
                      .setTruncated(true)
                      .setWithLease(true);

              record.jobKeys().add().setValue(3L);
              final JobRecord jobRecord = record.jobs().add();

              final String bpmnProcessId = "test-process";
              final int processDefinitionKey = 13;
              final int processDefinitionVersion = 12;
              final int processInstanceKey = 1234;
              final int rootProcessInstanceKey = 4321;
              final int storageOrdinal = 7;
              final String activityId = "activity";
              final int activityInstanceKey = 123;
              final var changedAttributes = Set.of("bar", "foo");
              final JobResult result =
                  new JobResult()
                      .setType(JobResultType.USER_TASK)
                      .setDenied(true)
                      .setDeniedReason("Reason to deny lifecycle transition")
                      .setCorrections(
                          new JobResultCorrections()
                              .setAssignee("frodo")
                              .setDueDate("today")
                              .setFollowUpDate("tomorrow")
                              .setCandidateGroupsList(List.of("fellowship", "eagles"))
                              .setCandidateUsersList(List.of("frodo", "sam", "gollum"))
                              .setPriority(1))
                      .setCorrectedAttributes(
                          List.of(
                              "assignee",
                              "dueDate",
                              "followUpDate",
                              "candidateGroupsList",
                              "candidateUsersList",
                              "priority"))
                      .setActivateElements(
                          List.of(
                              new JobResultActivateElement()
                                  .setElementId("gandalf")
                                  .setVariables(VARIABLES_MSGPACK),
                              new JobResultActivateElement()
                                  .setElementId("sauron")
                                  .setVariables(VARIABLES_MSGPACK)))
                      .setCompletionConditionFulfilled(true)
                      .setCancelRemainingInstances(true);

              jobRecord
                  .setWorker(wrapString(worker))
                  .setType(wrapString(type))
                  .setVariables(VARIABLES_MSGPACK)
                  .setRetries(3)
                  .setRecurringTime(1001L)
                  .setRetryBackoff(1002L)
                  .setErrorMessage("failed message")
                  .setErrorCode(wrapString("error"))
                  .setDeadline(1000L)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setProcessDefinitionVersion(processDefinitionVersion)
                  .setProcessInstanceKey(processInstanceKey)
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal)
                  .setElementId(wrapString(activityId))
                  .setElementType(BpmnElementType.SERVICE_TASK)
                  .setElementInstanceKey(activityInstanceKey)
                  .setChangedAttributes(changedAttributes)
                  .setResult(result)
                  .setTags(Set.of("tag1", "tag2"))
                  .setIsJobToUserTaskMigration(true);

              return record;
            },
        """
                {
                  "maxJobsToActivate": 1,
                  "type": "type",
                  "worker": "worker",
                  "truncated": true,
                  "withLease": true,
                  "jobKeys": [
                    3
                  ],
                  "jobs": [
                    {
                      "bpmnProcessId": "test-process",
                      "processDefinitionKey": 13,
                      "processDefinitionVersion": 12,
                      "processInstanceKey": 1234,
                      "elementId": "activity",
                      "elementType": "SERVICE_TASK",
                      "elementInstanceKey": 123,
                      "type": "type",
                      "worker": "worker",
                      "variables": {
                        "foo": "bar"
                      },
                      "retries": 3,
                      "priority": 0,
                      "businessId": "",
                      "jobLeaseToken": "",
                      "jobKind": "BPMN_ELEMENT",
                      "jobListenerEventType": "UNSPECIFIED",
                      "retryBackoff": 1002,
                      "recurringTime": 1001,
                      "errorMessage": "failed message",
                      "errorCode": "error",
                      "customHeaders": {},
                      "deadline": 1000,
                      "timeout": -1,
                      "tenantId": "<default>",
                      "rootProcessInstanceKey": 4321,
                      "storageOrdinal": 7,
                      "changedAttributes": ["bar", "foo"],
                      "tags": ["tag1", "tag2"],
                      "jobToUserTaskMigration": true,
                      "result": {
                        "type": "USER_TASK",
                        "denied": true,
                        "deniedReason": "Reason to deny lifecycle transition",
                        "correctedAttributes": [
                          "assignee",
                          "dueDate",
                          "followUpDate",
                          "candidateGroupsList",
                          "candidateUsersList",
                          "priority"
                        ],
                        "corrections": {
                          "assignee": "frodo",
                          "dueDate": "today",
                          "followUpDate": "tomorrow",
                          "candidateGroupsList": ["fellowship", "eagles"],
                          "candidateUsersList": ["frodo", "sam", "gollum"],
                          "priority": 1
                        },
                       "activateElements": [
                          {
                            "elementId": "gandalf",
                            "variables": {
                              "foo": "bar"
                            }
                          },
                          {
                            "elementId": "sauron",
                            "variables": {
                              "foo": "bar"
                            }
                          }
                        ],
                        "completionConditionFulfilled": true,
                        "cancelRemainingInstances": true
                      },
                      "secretReferences": []
                    }
                  ],
                  "timeout": 2,
                  "tenantIds": [],
                  "tenantFilter": "PROVIDED"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty JobBatchRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty JobBatchRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String type = "type";
              return new JobBatchRecord().setType(type);
            },
        """
                {
                  "worker": "",
                  "type": "type",
                  "maxJobsToActivate": -1,
                  "truncated": false,
                  "withLease": false,
                  "jobKeys": [],
                  "jobs": [],
                  "timeout": -1,
                  "tenantIds": [],
                  "tenantFilter": "PROVIDED"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// JobRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "JobRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String worker = "myWorker";
              final String type = "myType";
              final int retries = 12;
              final int deadline = 13;
              final int timeout = 14;

              final String bpmnProcessId = "test-process";
              final int processDefinitionKey = 13;
              final int processDefinitionVersion = 12;
              final int processInstanceKey = 1234;
              final int rootProcessInstanceKey = 4321;
              final int storageOrdinal = 7;
              final String elementId = "activity";
              final BpmnElementType elementType = BpmnElementType.SERVICE_TASK;
              final int activityInstanceKey = 123;
              final var changedAttributes = Set.of("bar", "foo");
              final JobResult result =
                  new JobResult()
                      .setType(JobResultType.AD_HOC_SUB_PROCESS)
                      .setDenied(true)
                      .setDeniedReason("Reason to deny lifecycle transition")
                      .setCorrections(
                          new JobResultCorrections()
                              .setAssignee("frodo")
                              .setDueDate("today")
                              .setFollowUpDate("tomorrow")
                              .setCandidateGroupsList(List.of("fellowship", "eagles"))
                              .setCandidateUsersList(List.of("frodo", "sam", "gollum"))
                              .setPriority(1))
                      .setCorrectedAttributes(
                          List.of(
                              "assignee",
                              "dueDate",
                              "followUpDate",
                              "candidateGroupsList",
                              "candidateUsersList",
                              "priority"))
                      .setActivateElements(
                          List.of(
                              new JobResultActivateElement()
                                  .setElementId("gandalf")
                                  .setVariables(VARIABLES_MSGPACK),
                              new JobResultActivateElement()
                                  .setElementId("sauron")
                                  .setVariables(VARIABLES_MSGPACK)))
                      .setCompletionConditionFulfilled(true)
                      .setCancelRemainingInstances(true);

              final Map<String, String> customHeaders =
                  Collections.singletonMap("workerVersion", "42");

              final JobRecord record =
                  new JobRecord()
                      .setWorker(wrapString(worker))
                      .setType(wrapString(type))
                      .setVariables(VARIABLES_MSGPACK)
                      .setRetries(retries)
                      .setRetryBackoff(1003)
                      .setRecurringTime(1004)
                      .setDeadline(deadline)
                      .setTimeout(timeout)
                      .setErrorMessage("failed message")
                      .setErrorCode(wrapString("error"))
                      .setBpmnProcessId(wrapString(bpmnProcessId))
                      .setProcessDefinitionKey(processDefinitionKey)
                      .setProcessDefinitionVersion(processDefinitionVersion)
                      .setProcessInstanceKey(processInstanceKey)
                      .setElementId(wrapString(elementId))
                      .setElementType(elementType)
                      .setElementInstanceKey(activityInstanceKey)
                      .setChangedAttributes(changedAttributes)
                      .setResult(result)
                      .setTags(Set.of("tag1", "tag2"))
                      .setRootProcessInstanceKey(rootProcessInstanceKey)
                      .setStorageOrdinal(storageOrdinal)
                      .setIsJobToUserTaskMigration(true)
                      .setPriority(42)
                      .setBusinessId("biz-42")
                      .setJobLeaseToken("lease-abc-123")
                      .addSecretReference("store-1", "token", "/tokens/token");

              record.setCustomHeaders(wrapArray(MsgPackConverter.convertToMsgPack(customHeaders)));
              return record;
            },
        """
                {
                  "bpmnProcessId": "test-process",
                  "processDefinitionKey": 13,
                  "processDefinitionVersion": 12,
                  "processInstanceKey": 1234,
                  "elementId": "activity",
                  "elementInstanceKey": 123,
                  "elementType": "SERVICE_TASK",
                  "worker": "myWorker",
                  "type": "myType",
                  "variables": {
                    "foo": "bar"
                  },
                  "retries": 12,
                  "priority": 42,
                  "businessId": "biz-42",
                  "jobLeaseToken": "lease-abc-123",
                  "jobKind": "BPMN_ELEMENT",
                  "jobListenerEventType": "UNSPECIFIED",
                  "retryBackoff": 1003,
                  "recurringTime": 1004,
                  "errorMessage": "failed message",
                  "errorCode": "error",
                  "customHeaders": {
                    "workerVersion": "42"
                  },
                  "deadline": 13,
                  "timeout": 14,
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 4321,
                  "storageOrdinal": 7,
                  "tags": ["tag1", "tag2"],
                  "jobToUserTaskMigration": true,
                  "changedAttributes": ["bar", "foo"],
                  "result": {
                    "type": "AD_HOC_SUB_PROCESS",
                    "denied": true,
                    "deniedReason": "Reason to deny lifecycle transition",
                    "correctedAttributes": [
                      "assignee",
                      "dueDate",
                      "followUpDate",
                      "candidateGroupsList",
                      "candidateUsersList",
                      "priority"
                    ],
                    "corrections": {
                      "assignee": "frodo",
                      "dueDate": "today",
                      "followUpDate": "tomorrow",
                      "candidateGroupsList": ["fellowship", "eagles"],
                      "candidateUsersList": ["frodo", "sam", "gollum"],
                      "priority": 1
                    },
                    "activateElements": [
                      {
                        "elementId": "gandalf",
                        "variables": {
                          "foo": "bar"
                        }
                      },
                      {
                        "elementId": "sauron",
                        "variables": {
                          "foo": "bar"
                        }
                      }
                    ],
                    "completionConditionFulfilled": true,
                    "cancelRemainingInstances": true
                  },
                  "secretReferences": [
                    {
                      "storeId": "store-1",
                      "secretReference": "token",
                      "path": "/tokens/token"
                    }
                  ]
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// Empty JobRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty JobRecord",
        (Supplier<UnifiedRecordValue>) JobRecord::new,
        """
                {
                  "type": "",
                  "processDefinitionVersion": -1,
                  "elementId": "",
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "processInstanceKey": -1,
                  "elementInstanceKey": -1,
                  "elementType": "UNSPECIFIED",
                  "variables": {},
                  "worker": "",
                  "retries": -1,
                  "priority": 0,
                  "businessId": "",
                  "jobLeaseToken": "",
                  "jobKind": "BPMN_ELEMENT",
                  "jobListenerEventType": "UNSPECIFIED",
                  "retryBackoff": 0,
                  "recurringTime": -1,
                  "errorMessage": "",
                  "errorCode": "",
                  "customHeaders": {},
                  "deadline": -1,
                  "timeout": -1,
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "tags": [],
                  "jobToUserTaskMigration": false,
                  "changedAttributes": [],
                  "result": {
                    "type": "USER_TASK",
                    "denied": false,
                    "deniedReason": "",
                    "correctedAttributes": [],
                    "corrections": {
                      "assignee": "",
                      "dueDate": "",
                      "followUpDate": "",
                      "candidateGroupsList": [],
                      "candidateUsersList": [],
                      "priority": -1
                    },
                    "activateElements": [],
                    "completionConditionFulfilled": false,
                    "cancelRemainingInstances": false
                  },
                  "secretReferences": []
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// JobRecord with nullable variable
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "JobRecordWithNullableVariable",
        (Supplier<UnifiedRecordValue>)
            () ->
                new JobRecord()
                    .setVariables(
                        new UnsafeBuffer(MsgPackConverter.convertToMsgPack("{'foo':null}"))),
        """
                {
                  "type": "",
                  "errorMessage": "",
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "processInstanceKey": -1,
                  "elementId": "",
                  "elementType": "UNSPECIFIED",
                  "elementInstanceKey": -1,
                  "variables": {
                    "foo": null
                  },
                  "deadline": -1,
                  "timeout": -1,
                  "worker": "",
                  "retries": -1,
                  "priority": 0,
                  "businessId": "",
                  "jobLeaseToken": "",
                  "jobKind": "BPMN_ELEMENT",
                  "jobListenerEventType": "UNSPECIFIED",
                  "retryBackoff": 0,
                  "recurringTime": -1,
                  "errorCode": "",
                  "processDefinitionVersion": -1,
                  "customHeaders": {},
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "tags": [],
                  "jobToUserTaskMigration": false,
                  "changedAttributes": [],
                  "result": {
                    "type": "USER_TASK",
                    "denied": false,
                    "deniedReason": "",
                    "correctedAttributes": [],
                    "corrections": {
                      "assignee": "",
                      "dueDate": "",
                      "followUpDate": "",
                      "candidateGroupsList": [],
                      "candidateUsersList": [],
                      "priority": -1
                    },
                    "activateElements": [],
                    "completionConditionFulfilled": false,
                    "cancelRemainingInstances": false
                  },
                  "secretReferences": []
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// MessageRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MessageRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String correlationKey = "test-key";
              final String messageName = "test-message";
              final long timeToLive = 12;
              final String messageId = "test-id";

              return new MessageRecord()
                  .setCorrelationKey(wrapString(correlationKey))
                  .setName(wrapString(messageName))
                  .setVariables(VARIABLES_MSGPACK)
                  .setTimeToLive(timeToLive)
                  .setDeadline(22L)
                  .setMessageId(wrapString(messageId))
                  .setTenantId("foo")
                  .setBusinessId("biz-42");
            },
        """
                {
                  "timeToLive": 12,
                  "correlationKey": "test-key",
                  "variables": {
                    "foo": "bar"
                  },
                  "messageId": "test-id",
                  "name": "test-message",
                  "deadline": 22,
                  "tenantId": "foo",
                  "businessId": "biz-42"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty MessageRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MessageRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String correlationKey = "test-key";
              final String messageName = "test-message";
              final long timeToLive = 12;

              return new MessageRecord()
                  .setTimeToLive(timeToLive)
                  .setCorrelationKey(correlationKey)
                  .setName(messageName);
            },
        """
                {
                  "timeToLive": 12,
                  "correlationKey": "test-key",
                  "variables": {},
                  "messageId": "",
                  "name": "test-message",
                  "deadline": -1,
                  "tenantId": "<default>",
                  "businessId": ""
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// MessageBatchRecord
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MessageBatchRecord",
        (Supplier<UnifiedRecordValue>) MessageBatchRecord::new,
        """
                {
                  "messageKeys": []
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// MessageStartEventSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MessageStartEventSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String messageName = "name";
              final String startEventId = "startEvent";
              final int processDefinitionKey = 22334;
              final String bpmnProcessId = "process";

              return new MessageStartEventSubscriptionRecord()
                  .setMessageName(wrapString(messageName))
                  .setStartEventId(wrapString(startEventId))
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setProcessInstanceKey(2L)
                  .setMessageKey(3L)
                  .setCorrelationKey(wrapString("test-key"))
                  .setBusinessId(wrapString("test-business-id"))
                  .setVariables(VARIABLES_MSGPACK)
                  .setStorageOrdinal(6);
            },
        """
                {
                  "processDefinitionKey": 22334,
                  "messageName": "name",
                  "startEventId": "startEvent",
                  "bpmnProcessId": "process",
                  "processInstanceKey": 2,
                  "messageKey": 3,
                  "correlationKey": "test-key",
                  "businessId": "test-business-id",
                  "variables": {
                    "foo": "bar"
                  },
                  "tenantId": "<default>",
                  "storageOrdinal": 6
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty MessageStartEventSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MessageStartEventSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int processDefinitionKey = 22334;

              return new MessageStartEventSubscriptionRecord()
                  .setProcessDefinitionKey(processDefinitionKey);
            },
        """
                {
                  "processDefinitionKey": 22334,
                  "messageName": "",
                  "startEventId": "",
                  "bpmnProcessId": "",
                  "processInstanceKey": -1,
                  "messageKey": -1,
                  "correlationKey": "",
                  "businessId": "",
                  "variables": {},
                  "tenantId": "<default>",
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// MessageSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MessageSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long elementInstanceKey = 1L;
              final String bpmnProcessId = "process";
              final String messageName = "name";
              final long processInstanceKey = 2L;
              final long processDefinitionKey = 6L;
              final String correlationKey = "key";
              final long messageKey = 3L;
              final int storageOrdinal = 8;
              final long subscriptionKey = 42L;

              return new MessageSubscriptionRecord()
                  .setElementInstanceKey(elementInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setMessageKey(messageKey)
                  .setMessageName(wrapString(messageName))
                  .setProcessInstanceKey(processInstanceKey)
                  .setCorrelationKey(wrapString(correlationKey))
                  .setVariables(VARIABLES_MSGPACK)
                  .setBusinessId("biz-42")
                  .setElementId("catch-1")
                  .setRootProcessInstanceKey(99L)
                  .setStorageOrdinal(storageOrdinal)
                  .setElementType(BpmnElementType.RECEIVE_TASK)
                  .setSubscriptionKey(subscriptionKey);
            },
        """
                {
                  "processInstanceKey": 2,
                  "elementInstanceKey": 1,
                  "processDefinitionKey": 6,
                  "messageName": "name",
                  "correlationKey": "key",
                  "bpmnProcessId": "process",
                  "messageKey": 3,
                  "variables": {
                    "foo": "bar"
                  },
                  "interrupting": true,
                  "tenantId": "<default>",
                  "businessId": "biz-42",
                  "elementId": "catch-1",
                  "rootProcessInstanceKey": 99,
                  "storageOrdinal": 8,
                  "elementType": "RECEIVE_TASK",
                  "subscriptionKey": 42
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty MessageSubscriptionRecord
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MessageSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long elementInstanceKey = 13L;
              final long processInstanceKey = 1L;

              return new MessageSubscriptionRecord()
                  .setProcessInstanceKey(processInstanceKey)
                  .setElementInstanceKey(elementInstanceKey);
            },
        """
                {
                  "processInstanceKey": 1,
                  "elementInstanceKey": 13,
                  "processDefinitionKey": -1,
                  "messageName": "",
                  "correlationKey": "",
                  "bpmnProcessId": "",
                  "messageKey": -1,
                  "variables": {},
                  "interrupting": true,
                  "tenantId": "<default>",
                  "businessId": "",
                  "elementId": "",
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "elementType": "UNSPECIFIED",
                  "subscriptionKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////// ProcessMessageSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessMessageSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long elementInstanceKey = 123;
              final String bpmnProcessId = "process";
              final String messageName = "test-message";
              final int subscriptionPartitionId = 2;
              final int messageKey = 3;
              final long processInstanceKey = 1345;
              final long processDefinitionKey = 444;
              final String correlationKey = "key";
              final long rootProcessInstanceKey = 5678L;
              final int storageOrdinal = 8;
              final long subscriptionKey = 42L;

              return new ProcessMessageSubscriptionRecord()
                  .setElementInstanceKey(elementInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setMessageName(wrapString(messageName))
                  .setMessageKey(messageKey)
                  .setSubscriptionPartitionId(subscriptionPartitionId)
                  .setProcessInstanceKey(processInstanceKey)
                  .setVariables(VARIABLES_MSGPACK)
                  .setCorrelationKey(wrapString(correlationKey))
                  .setElementId(wrapString("A"))
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setBusinessId("biz-42")
                  .setStorageOrdinal(storageOrdinal)
                  .setElementType(BpmnElementType.RECEIVE_TASK)
                  .setSubscriptionKey(subscriptionKey)
                  .setClosedForSuspend(true);
            },
        """
                {
                  "elementInstanceKey": 123,
                  "messageName": "test-message",
                  "processInstanceKey": 1345,
                  "processDefinitionKey": 444,
                  "variables": {
                    "foo": "bar"
                  },
                  "bpmnProcessId": "process",
                  "messageKey": 3,
                  "correlationKey": "key",
                  "elementId": "A",
                  "interrupting": true,
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 5678,
                  "businessId": "biz-42",
                  "storageOrdinal": 8,
                  "elementType": "RECEIVE_TASK",
                  "subscriptionKey": 42,
                  "closedForSuspend": true
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////// Empty ProcessMessageSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessMessageSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long elementInstanceKey = 123;
              final long processInstanceKey = 1345;

              return new ProcessMessageSubscriptionRecord()
                  .setProcessInstanceKey(processInstanceKey)
                  .setElementInstanceKey(elementInstanceKey);
            },
        """
                {
                  "elementInstanceKey": 123,
                  "messageName": "",
                  "processInstanceKey": 1345,
                  "processDefinitionKey": -1,
                  "variables": {},
                  "bpmnProcessId": "",
                  "messageKey": -1,
                  "correlationKey": "",
                  "elementId": "",
                  "interrupting": true,
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "businessId": "",
                  "storageOrdinal": 0,
                  "elementType": "UNSPECIFIED",
                  "subscriptionKey": -1,
                  "closedForSuspend": false
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      /////////////////////////////////// TimerRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "TimerRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int processDefinitionKey = 13;
              final int processInstanceKey = 1234;
              final int dueDate = 1234;
              final int elementInstanceKey = 567;
              final String handlerNodeId = "node1";
              final int repetitions = 3;
              final int storageOrdinal = 4;

              return new TimerRecord()
                  .setDueDate(dueDate)
                  .setElementInstanceKey(elementInstanceKey)
                  .setTargetElementId(wrapString(handlerNodeId))
                  .setRepetitions(repetitions)
                  .setProcessInstanceKey(processInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "elementInstanceKey": 567,
                  "processInstanceKey": 1234,
                  "dueDate": 1234,
                  "targetElementId": "node1",
                  "repetitions": 3,
                  "processDefinitionKey": 13,
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "bpmnProcessId": "",
                  "elementId": "node1",
                  "storageOrdinal": 4,
                  "elementType": "UNSPECIFIED"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// VariableRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "VariableRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String name = "x";
              final String value = "1";
              final long scopeKey = 3;
              final long processInstanceKey = 2;
              final long processDefinitionKey = 4;
              final String bpmnProcessId = "process";
              final long rootProcessInstanceKey = 5;
              final int storageOrdinal = 6;
              final VariableSourceRecord source = VariableSourceRecord.api();

              return new VariableRecord()
                  .setName(wrapString(name))
                  .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(value)))
                  .setScopeKey(scopeKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setSource(source)
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "scopeKey": 3,
                  "processInstanceKey": 2,
                  "processDefinitionKey": 4,
                  "bpmnProcessId": "process",
                  "name": "x",
                  "value": "1",
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 5,
                  "storageOrdinal": 6,
                  "elementInstanceKey": 3,
                  "source": {
                    "type":"API",
                    "elementInstanceKey": -1,
                    "elementId": "",
                    "itemIndex": -1
                  }
                }
                """
      },

      // custom tenant
      {
        "VariableRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String name = "x";
              final String value = "1";
              final long scopeKey = 3;
              final long processInstanceKey = 2;
              final long processDefinitionKey = 4;
              final String bpmnProcessId = "process";
              final long rootProcessInstanceKey = 5;
              final int storageOrdinal = 6;
              final VariableSourceRecord source = VariableSourceRecord.api();

              return new VariableRecord()
                  .setName(wrapString(name))
                  .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(value)))
                  .setScopeKey(scopeKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setSource(source)
                  .setTenantId("tenant-test")
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "scopeKey": 3,
                  "processInstanceKey": 2,
                  "processDefinitionKey": 4,
                  "bpmnProcessId": "process",
                  "name": "x",
                  "value": "1",
                  "tenantId": "tenant-test",
                  "rootProcessInstanceKey": 5,
                  "storageOrdinal": 6,
                  "elementInstanceKey": 3,
                  "source": {
                    "type":"API",
                    "elementInstanceKey": -1,
                    "elementId": "",
                    "itemIndex": -1
                  }
                }
                """
      },

      // with the element that caused the variable operation
      {
        "VariableRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String name = "x";
              final String value = "1";
              final long scopeKey = 3;
              final long processInstanceKey = 2;
              final long processDefinitionKey = 4;
              final String bpmnProcessId = "process";
              final long rootProcessInstanceKey = 5;
              final int storageOrdinal = 6;
              final VariableSourceRecord source =
                  new VariableSourceRecord()
                      .setType(VariableOperationType.JOB_COMPLETION)
                      .setElementInstanceKey(7)
                      .setElementId("ChargeCard");

              return new VariableRecord()
                  .setName(wrapString(name))
                  .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(value)))
                  .setScopeKey(scopeKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setSource(source)
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "scopeKey": 3,
                  "processInstanceKey": 2,
                  "processDefinitionKey": 4,
                  "bpmnProcessId": "process",
                  "name": "x",
                  "value": "1",
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 5,
                  "storageOrdinal": 6,
                  "elementInstanceKey": 3,
                  "source": {
                    "type":"JOB_COMPLETION",
                    "elementInstanceKey": 7,
                    "elementId": "ChargeCard",
                    "itemIndex": -1
                  }
                }
                """
      },

      // with the item of a multi-instance output collection that the variable operation filled
      {
        "VariableRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String name = "x";
              final String value = "[1,null]";
              final long scopeKey = 3;
              final long processInstanceKey = 2;
              final long processDefinitionKey = 4;
              final String bpmnProcessId = "process";
              final long rootProcessInstanceKey = 5;
              final int storageOrdinal = 6;
              final VariableSourceRecord source =
                  new VariableSourceRecord()
                      .setType(VariableOperationType.MULTI_INSTANCE_OUTPUT_COLLECTION)
                      .setElementInstanceKey(7)
                      .setElementId("ChargeCard")
                      .setItemIndex(0);

              return new VariableRecord()
                  .setName(wrapString(name))
                  .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(value)))
                  .setScopeKey(scopeKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setSource(source)
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "scopeKey": 3,
                  "processInstanceKey": 2,
                  "processDefinitionKey": 4,
                  "bpmnProcessId": "process",
                  "name": "x",
                  "value": "[1,null]",
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 5,
                  "storageOrdinal": 6,
                  "elementInstanceKey": 3,
                  "source": {
                    "type":"MULTI_INSTANCE_OUTPUT_COLLECTION",
                    "elementInstanceKey": 7,
                    "elementId": "ChargeCard",
                    "itemIndex": 0
                  }
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// VariableDocumentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "VariableDocumentRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String value = "{'foo':1}";
              final long scopeKey = 3;

              return new VariableDocumentRecord()
                  .setUpdateSemantics(VariableDocumentUpdateSemantic.LOCAL)
                  .setVariables(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(value)))
                  .setScopeKey(scopeKey)
                  .setStorageOrdinal(1234);
            },
        """
                {
                  "updateSemantics": "LOCAL",
                  "variables": {
                    "foo": 1
                  },
                  "scopeKey": 3,
                  "storageOrdinal": 1234,
                  "tenantId": "<default>"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty VariableDocumentRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty VariableDocumentRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long scopeKey = 3;

              return new VariableDocumentRecord().setScopeKey(scopeKey);
            },
        """
                {
                  "updateSemantics": "PROPAGATE",
                  "variables": {},
                  "scopeKey": 3,
                  "storageOrdinal": 0,
                  "tenantId": "<default>"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// ProcessInstanceCreationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceCreationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String processId = "process";
              final long key = 1L;
              final int version = 1;
              final long instanceKey = 2L;
              final long rootProcessInstanceKey = 3L;
              final int storageOrdinal = 6;
              final String businessId = "business-id-456";

              return new ProcessInstanceCreationRecord()
                  .setBpmnProcessId(processId)
                  .setProcessDefinitionKey(key)
                  .setVersion(version)
                  .setTenantId("test-tenant")
                  .setVariables(
                      new UnsafeBuffer(
                          MsgPackConverter.convertToMsgPack("{'foo':'bar','baz':'boz'}")))
                  .addStartInstruction(
                      new ProcessInstanceCreationStartInstruction().setElementId("element"))
                  .setProcessInstanceKey(instanceKey)
                  .setTags(Set.of("tag1", "tag2"))
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal)
                  .setBusinessId(businessId)
                  .setVersionTag("v1.0")
                  .setProcessName("Test Process");
            },
        """
                {
                  "variables": {
                    "foo": "bar",
                    "baz": "boz"
                  },
                  "bpmnProcessId": "process",
                  "processDefinitionKey": 1,
                  "version": 1,
                  "processInstanceKey": 2,
                  "startInstructions": [
                    {
                      "elementId": "element"
                    }
                  ],
                  "tenantId": "test-tenant",
                  "runtimeInstructions": [],
                  "tags": ["tag1", "tag2"],
                  "rootProcessInstanceKey": 3,
                  "storageOrdinal": 6,
                  "businessId": "business-id-456",
                  "versionTag": "v1.0",
                  "processName": "Test Process",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty ProcessInstanceCreationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceCreationRecord",
        (Supplier<UnifiedRecordValue>) ProcessInstanceCreationRecord::new,
        """
                {
                  "variables": {},
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "version": -1,
                  "processInstanceKey": -1,
                  "startInstructions": [],
                  "tenantId": "<default>",
                  "runtimeInstructions": [],
                  "tags": [],
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "businessId": "",
                  "versionTag": "",
                  "processName": "",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// ProcessInstanceModificationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceModificationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final long key = 1L;
              final var elementInstanceKeyToTerminate = 2L;
              final var elementIdToActivate = "activity";
              final var ancestorScopeKey = 3L;
              final var variableInstructionElementId = "sub-process";
              final var rootProcessInstanceKey = 4L;
              final var storageOrdinal = 6;
              final var processDefinitionKey = 5L;
              final var bpmnProcessId = "bpmnProcessId";

              return new ProcessInstanceModificationRecord()
                  .setProcessInstanceKey(key)
                  .addTerminateInstruction(
                      new ProcessInstanceModificationTerminateInstruction()
                          .setElementInstanceKey(elementInstanceKeyToTerminate)
                          .setElementId(elementIdToActivate))
                  .addMoveInstruction(
                      new ProcessInstanceModificationMoveInstruction()
                          .setSourceElementId(variableInstructionElementId)
                          .setSourceElementInstanceKey(elementInstanceKeyToTerminate)
                          .setTargetElementId(elementIdToActivate)
                          .addVariableInstruction(
                              new ProcessInstanceModificationVariableInstruction()
                                  .setVariables(VARIABLES_MSGPACK)
                                  .setElementId(variableInstructionElementId))
                          .setAncestorScopeKey(ancestorScopeKey)
                          .setInferAncestorScopeFromSourceHierarchy(true))
                  .addActivateInstruction(
                      new ProcessInstanceModificationActivateInstruction()
                          .setElementId(elementIdToActivate)
                          .setAncestorScopeKey(ancestorScopeKey)
                          .addVariableInstruction(
                              new ProcessInstanceModificationVariableInstruction()
                                  .setVariables(VARIABLES_MSGPACK)
                                  .setElementId(variableInstructionElementId))
                          .addAncestorScopeKeys(Set.of(key, ancestorScopeKey)))
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(bpmnProcessId);
            },
        """
                {
                  "processInstanceKey": 1,
                  "terminateInstructions": [{
                    "elementInstanceKey": 2,
                    "elementId": "activity"
                  }],
                  "moveInstructions": [{
                    "sourceElementId": "sub-process",
                    "sourceElementInstanceKey": 2,
                    "targetElementId": "activity",
                    "variableInstructions": [{
                      "elementId": "sub-process",
                      "variables": {
                        "foo": "bar"
                      }
                    }],
                    "ancestorScopeKey": 3,
                    "inferAncestorScopeFromSourceHierarchy": true,
                    "useSourceParentKeyAsAncestorScopeKey": false
                  }],
                  "activateInstructions": [{
                    "ancestorScopeKey": 3,
                    "variableInstructions": [{
                      "elementId": "sub-process",
                      "variables": {
                        "foo": "bar"
                      }
                    }],
                    "elementId": "activity",
                    "ancestorScopeKeys": [1,3]
                  }],
                  "ancestorScopeKeys": [1,3],
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 4,
                  "storageOrdinal": 6,
                  "processDefinitionKey": 5,
                  "bpmnProcessId": "bpmnProcessId",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty ProcessInstanceModificationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceModificationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> new ProcessInstanceModificationRecord().setProcessInstanceKey(1L),
        """
                {
                  "processInstanceKey": 1,
                  "terminateInstructions": [],
                  "moveInstructions": [],
                  "activateInstructions": [],
                  "ancestorScopeKeys": [],
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "processDefinitionKey": -1,
                  "bpmnProcessId": "",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// ProcessInstanceRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String bpmnProcessId = "test-process";
              final int processDefinitionKey = 13;
              final int version = 12;
              final int processInstanceKey = 1234;
              final String elementId = "activity";
              final int flowScopeKey = 123;
              final BpmnElementType bpmnElementType = BpmnElementType.SERVICE_TASK;
              final var elementInstancePath = List.of(List.of(101L, 102L), List.of(103L, 104L));
              final var processDefinitionPath = List.of(101L, 102L);
              final var callingElementPath = List.of(12345, 67890);
              final var rootProcessInstanceKey = 9999L;
              final var storageOrdinal = 6;
              final var businessId = "business-id-123";

              return new ProcessInstanceRecord()
                  .setElementId(elementId)
                  .setBpmnElementType(bpmnElementType)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setVersion(version)
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setProcessInstanceKey(processInstanceKey)
                  .setFlowScopeKey(flowScopeKey)
                  .setParentProcessInstanceKey(11)
                  .setParentElementInstanceKey(22)
                  .setBpmnEventType(BpmnEventType.UNSPECIFIED)
                  .setElementInstancePath(elementInstancePath)
                  .setProcessDefinitionPath(processDefinitionPath)
                  .setCallingElementPath(callingElementPath)
                  .setTags(Set.of("tag1", "tag2"))
                  .setRootProcessInstanceKey(rootProcessInstanceKey)
                  .setStorageOrdinal(storageOrdinal)
                  .setBusinessId(businessId);
            },
        """
                {
                  "bpmnProcessId": "test-process",
                  "version": 12,
                  "processDefinitionKey": 13,
                  "processInstanceKey": 1234,
                  "elementId": "activity",
                  "flowScopeKey": 123,
                  "bpmnElementType": "SERVICE_TASK",
                  "parentProcessInstanceKey": 11,
                  "parentElementInstanceKey": 22,
                  "bpmnEventType": "UNSPECIFIED",
                  "tenantId": "<default>",
                  "elementInstancePath":[[101, 102], [103, 104]],
                  "processDefinitionPath": [101, 102],
                  "callingElementPath": [12345, 67890],
                  "tags": ["tag1", "tag2"],
                  "rootProcessInstanceKey": 9999,
                  "storageOrdinal": 6,
                  "businessId": "business-id-123",
                  "resumeFromJobKey": -1,
                  "resumeFromUserTaskKey": -1,
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty ProcessInstanceRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceRecord",
        (Supplier<UnifiedRecordValue>) ProcessInstanceRecord::new,
        """
                {
                  "bpmnProcessId": "",
                  "version": -1,
                  "processDefinitionKey": -1,
                  "processInstanceKey": -1,
                  "elementId": "",
                  "flowScopeKey": -1,
                  "bpmnElementType": "UNSPECIFIED",
                  "parentProcessInstanceKey": -1,
                  "parentElementInstanceKey": -1,
                  "bpmnEventType": "UNSPECIFIED",
                  "tenantId": "<default>",
                  "elementInstancePath":[],
                  "processDefinitionPath": [],
                  "callingElementPath": [],
                  "tags": [],
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "businessId": "",
                  "resumeFromJobKey": -1,
                  "resumeFromUserTaskKey": -1,
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// DecisionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "DecisionRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new DecisionRecord()
                    .setDecisionId("decision-id")
                    .setDecisionName("decision-name")
                    .setVersion(1)
                    .setDecisionKey(2L)
                    .setDecisionRequirementsKey(3L)
                    .setDecisionRequirementsId("decision-requirements-id")
                    .setDeploymentKey(4L)
                    .setVersionTag("v1.0"),
        """
                {
                  "decisionId": "decision-id",
                  "decisionName": "decision-name",
                  "version": 1,
                  "decisionKey": 2,
                  "decisionRequirementsKey": 3,
                  "decisionRequirementsId": "decision-requirements-id",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": 4,
                  "versionTag": "v1.0"
                }
                """
      },
      {
        "DecisionRecord (with empty deployment key and version tag)",
        (Supplier<UnifiedRecordValue>)
            () ->
                new DecisionRecord()
                    .setDecisionId("decision-id")
                    .setDecisionName("decision-name")
                    .setVersion(1)
                    .setDecisionKey(2L)
                    .setDecisionRequirementsKey(3L)
                    .setDecisionRequirementsId("decision-requirements-id"),
        """
                {
                  "decisionId": "decision-id",
                  "decisionName": "decision-name",
                  "version": 1,
                  "decisionKey": 2,
                  "decisionRequirementsKey": 3,
                  "decisionRequirementsId": "decision-requirements-id",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": -1,
                  "versionTag": ""
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// DecisionRequirementsRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "DecisionRequirementsRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new DecisionRequirementsRecord()
                    .setDecisionRequirementsId("decision-requirements-id")
                    .setDecisionRequirementsName("decision-requirements-name")
                    .setDecisionRequirementsVersion(1)
                    .setDecisionRequirementsKey(2L)
                    .setNamespace("namespace")
                    .setResourceName("resource-name")
                    .setResource(wrapString("resource"))
                    .setChecksum(wrapString("checksum"))
                    .setDeploymentKey(1234L),
        """
                {
                  "decisionRequirementsId": "decision-requirements-id",
                  "decisionRequirementsName": "decision-requirements-name",
                  "decisionRequirementsVersion": 1,
                  "decisionRequirementsKey": 2,
                  "namespace": "namespace",
                  "resourceName": "resource-name",
                  "resource": "cmVzb3VyY2U=",
                  "checksum": "Y2hlY2tzdW0=",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": 1234
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// DecisionEvaluationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "DecisionEvaluationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int storageOrdinal = 9;
              final var record =
                  new DecisionEvaluationRecord()
                      .setDecisionKey(1L)
                      .setDecisionId("decision-id")
                      .setDecisionName("decision-name")
                      .setDecisionVersion(1)
                      .setDecisionRequirementsKey(2L)
                      .setDecisionRequirementsId("decision-requirements-id")
                      .setDecisionOutput(toMessagePack("'decision-output'"))
                      .setVariables(VARIABLES_MSGPACK)
                      .setProcessDefinitionKey(3L)
                      .setBpmnProcessId("bpmn-process-id")
                      .setDecisionVersion(1)
                      .setProcessInstanceKey(4L)
                      .setElementInstanceKey(5L)
                      .setElementId("element-id")
                      .setEvaluationFailureMessage("evaluation-failure-message")
                      .setFailedDecisionId("failed-decision-id")
                      .setRootProcessInstanceKey(6L)
                      .setBusinessId("business-id")
                      .setStorageOrdinal(storageOrdinal);

              final var evaluatedDecisionRecord = record.evaluatedDecisions().add();
              evaluatedDecisionRecord
                  .setDecisionId("decision-id")
                  .setDecisionEvaluationInstanceKey("decision-evaluation-instance-key")
                  .setDecisionName("decision-name")
                  .setDecisionKey(6L)
                  .setDecisionVersion(7)
                  .setDecisionType("DECISION_TABLE")
                  .setDecisionOutput(toMessagePack("'decision-output'"));

              evaluatedDecisionRecord
                  .evaluatedInputs()
                  .add()
                  .setInputId("input-id")
                  .setInputName("input-name")
                  .setInputValue(toMessagePack("'input-value'"));

              final var matchedRuleRecord = evaluatedDecisionRecord.matchedRules().add();
              matchedRuleRecord.setRuleId("rule-id").setRuleIndex(1);

              matchedRuleRecord
                  .evaluatedOutputs()
                  .add()
                  .setOutputId("output-id")
                  .setOutputName("output-name")
                  .setOutputValue(toMessagePack("'output-value'"));

              return record;
            },
        """
                {
                  "decisionKey":1,
                  "decisionId":"decision-id",
                  "decisionName":"decision-name",
                  "decisionVersion":1,
                  "decisionRequirementsKey":2,
                  "decisionRequirementsId":"decision-requirements-id",
                  "decisionOutput":'"decision-output"',
                  "variables": {
                    "foo": "bar"
                  },
                  "processDefinitionKey":3,
                  "bpmnProcessId":"bpmn-process-id",
                  "processInstanceKey":4,
                  "elementInstanceKey":5,
                  "elementId":"element-id",
                  "evaluatedDecisions":[
                    {
                      "decisionId":"decision-id",
                      "decisionName":"decision-name",
                      "decisionKey":6,
                      "decisionVersion":7,
                      "decisionOutput":'"decision-output"',
                      "decisionType":"DECISION_TABLE",
                      "tenantId": "<default>",
                      "evaluatedInputs":[
                        {
                          "inputId":"input-id",
                          "inputName":"input-name",
                          "inputValue":'"input-value"'
                        }
                      ],
                      "matchedRules":[
                        {
                          "ruleId":"rule-id",
                          "ruleIndex":1,
                          "evaluatedOutputs":[
                            {
                              "outputId":"output-id",
                              "outputName":"output-name",
                              "outputValue":'"output-value"'
                            }
                          ]
                        }
                      ]
                    }
                  ],
                  "evaluationFailureMessage":"evaluation-failure-message",
                  "failedDecisionId":"failed-decision-id",
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": 6,
                  "businessId": "business-id",
                  "storageOrdinal": 9
                }
                """
      },

      // custom tenant
      {
        "DecisionEvaluationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int storageOrdinal = 10;
              final var record =
                  new DecisionEvaluationRecord()
                      .setDecisionKey(1L)
                      .setDecisionId("decision-id")
                      .setDecisionName("decision-name")
                      .setDecisionVersion(1)
                      .setDecisionRequirementsKey(2L)
                      .setDecisionRequirementsId("decision-requirements-id")
                      .setDecisionOutput(toMessagePack("'decision-output'"))
                      .setVariables(VARIABLES_MSGPACK)
                      .setProcessDefinitionKey(3L)
                      .setBpmnProcessId("bpmn-process-id")
                      .setDecisionVersion(1)
                      .setProcessInstanceKey(4L)
                      .setElementInstanceKey(5L)
                      .setElementId("element-id")
                      .setEvaluationFailureMessage("evaluation-failure-message")
                      .setFailedDecisionId("failed-decision-id")
                      .setTenantId("tenant-test")
                      .setRootProcessInstanceKey(6L)
                      .setBusinessId("business-id")
                      .setStorageOrdinal(storageOrdinal);

              final var evaluatedDecisionRecord = record.evaluatedDecisions().add();
              evaluatedDecisionRecord
                  .setDecisionId("decision-id")
                  .setDecisionEvaluationInstanceKey("decision-evaluation-instance-key")
                  .setDecisionName("decision-name")
                  .setDecisionKey(6L)
                  .setDecisionVersion(7)
                  .setDecisionType("DECISION_TABLE")
                  .setDecisionOutput(toMessagePack("'decision-output'"))
                  .setTenantId("tenant-test");

              evaluatedDecisionRecord
                  .evaluatedInputs()
                  .add()
                  .setInputId("input-id")
                  .setInputName("input-name")
                  .setInputValue(toMessagePack("'input-value'"));

              final var matchedRuleRecord = evaluatedDecisionRecord.matchedRules().add();
              matchedRuleRecord.setRuleId("rule-id").setRuleIndex(1);

              matchedRuleRecord
                  .evaluatedOutputs()
                  .add()
                  .setOutputId("output-id")
                  .setOutputName("output-name")
                  .setOutputValue(toMessagePack("'output-value'"));

              return record;
            },
        """
                {
                  "decisionKey":1,
                  "decisionId":"decision-id",
                  "decisionName":"decision-name",
                  "decisionVersion":1,
                  "decisionRequirementsKey":2,
                  "decisionRequirementsId":"decision-requirements-id",
                  "decisionOutput":'"decision-output"',
                  "variables": {
                    "foo": "bar"
                  },
                  "processDefinitionKey":3,
                  "bpmnProcessId":"bpmn-process-id",
                  "processInstanceKey":4,
                  "elementInstanceKey":5,
                  "elementId":"element-id",
                  "evaluatedDecisions":[
                    {
                      "decisionId":"decision-id",
                      "decisionName":"decision-name",
                      "decisionKey":6,
                      "decisionVersion":7,
                      "decisionOutput":'"decision-output"',
                      "decisionType":"DECISION_TABLE",
                      "tenantId": "tenant-test",
                      "evaluatedInputs":[
                        {
                          "inputId":"input-id",
                          "inputName":"input-name",
                          "inputValue":'"input-value"'
                        }
                      ],
                      "matchedRules":[
                        {
                          "ruleId":"rule-id",
                          "ruleIndex":1,
                          "evaluatedOutputs":[
                            {
                              "outputId":"output-id",
                              "outputName":"output-name",
                              "outputValue":'"output-value"'
                            }
                          ]
                        }
                      ]
                    }
                  ],
                  "evaluationFailureMessage":"evaluation-failure-message",
                  "failedDecisionId":"failed-decision-id",
                  "tenantId": "tenant-test",
                  "rootProcessInstanceKey": 6,
                  "businessId": "business-id",
                  "storageOrdinal": 10
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty DecisionEvaluationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty DecisionEvaluationRecord",
        (Supplier<UnifiedRecordValue>) () -> new DecisionEvaluationRecord(),
        """
                {
                  "decisionKey":-1,
                  "decisionId":"",
                  "decisionName":"",
                  "decisionVersion":-1,
                  "decisionRequirementsKey":-1,
                  "decisionRequirementsId":"",
                  "decisionOutput":"null",
                  "variables":{},
                  "processDefinitionKey":-1,
                  "bpmnProcessId":"",
                  "processInstanceKey":-1,
                  "elementInstanceKey":-1,
                  "elementId":"",
                  "evaluatedDecisions":[],
                  "evaluationFailureMessage":"",
                  "failedDecisionId":"",
                  "tenantId": "<default>",
                  "rootProcessInstanceKey": -1,
                  "businessId": "",
                  "storageOrdinal": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Checkpoint record ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Checkpoint record",
        (Supplier<UnifiedRecordValue>)
            () ->
                new CheckpointRecord()
                    .setCheckpointId(1L)
                    .setCheckpointPosition(10L)
                    .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
                    .setFirstLogPosition(100L)
                    .setSnapshotId("1-1-1-0-0-123")
                    .setContiguousWithBackupPosition(7L)
                    .setNumberOfPartitions(3)
                    .setCheckpointTimestamp(1_700_000_000_000L),
        """
                {
                  "checkpointId":1,
                  "checkpointPosition":10,
                  "checkpointType":"SCHEDULED_BACKUP",
                  "firstLogPosition":100,
                  "snapshotId":"1-1-1-0-0-123",
                  "contiguousWithBackupPosition":7,
                  "numberOfPartitions":3,
                  "checkpointTimestamp":1700000000000
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////// Checkpoint record without type ///////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Checkpoint record without timestamp",
        (Supplier<UnifiedRecordValue>)
            () -> new CheckpointRecord().setCheckpointId(1L).setCheckpointPosition(10L),
        """
                {
                  "checkpointId":1,
                  "checkpointPosition":10,
                  "checkpointType":"MANUAL_BACKUP",
                  "firstLogPosition":-1,
                  "snapshotId":"",
                  "contiguousWithBackupPosition":-1,
                  "numberOfPartitions":0,
                  "checkpointTimestamp":-1
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Escalation record
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Escalation record",
        (Supplier<UnifiedRecordValue>)
            () ->
                new EscalationRecord()
                    .setProcessInstanceKey(4L)
                    .setEscalationCode("escalation")
                    .setThrowElementId(wrapString("throw"))
                    .setCatchElementId(wrapString("catch"))
                    .setStorageOrdinal(1234),
        """
                {
                  "processInstanceKey":4,
                  "escalationCode": "escalation",
                  "throwElementId": "throw",
                  "catchElementId": "catch",
                  "storageOrdinal":1234,
                  "tenantId": "<default>"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty EscalationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty EscalationRecord",
        (Supplier<UnifiedRecordValue>) EscalationRecord::new,
        """
                {
                  "processInstanceKey":-1,
                  "escalationCode": "",
                  "throwElementId": "",
                  "catchElementId": "",
                  "storageOrdinal":0,
                  "tenantId": "<default>"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// SignalRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "SignalRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String signalName = "test-signal";

              return new SignalRecord()
                  .setSignalName(wrapString(signalName))
                  .setVariables(VARIABLES_MSGPACK)
                  .setTenantId("acme");
            },
        """
                {
                  "signalName":"test-signal",
                  "variables": {
                    "foo": "bar"
                  },
                  "tenantId": "acme"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty SignalRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty SignalRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String signalName = "test-signal";

              return new SignalRecord().setSignalName(signalName);
            },
        """
                {
                  "signalName":"test-signal",
                  "variables": {},
                  "tenantId": "<default>"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// SignalSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "SignalSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String signalName = "name";
              final String catchEventId = "startEvent";
              final int processDefinitionKey = 22334;
              final String bpmnProcessId = "process";

              return new SignalSubscriptionRecord()
                  .setSignalName(wrapString(signalName))
                  .setCatchEventId(wrapString(catchEventId))
                  .setProcessDefinitionKey(processDefinitionKey)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setCatchEventInstanceKey(3L)
                  .setBpmnElementType(BpmnElementType.INTERMEDIATE_CATCH_EVENT)
                  .setTenantId("acme");
            },
        """
                {
                  "catchEventId": "startEvent",
                  "signalName": "name",
                  "catchEventInstanceKey":3,
                  "bpmnElementType":"INTERMEDIATE_CATCH_EVENT",
                  "processInstanceKey":-1,
                  "processDefinitionKey":22334,
                  "rootProcessInstanceKey":-1,
                  "storageOrdinal":0,
                  "bpmnProcessId": "process",
                  "tenantId": "acme"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty SignalSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty SignalStartEventSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final int processDefinitionKey = 22334;

              return new SignalSubscriptionRecord().setProcessDefinitionKey(processDefinitionKey);
            },
        """
                {
                  "catchEventId":"",
                  "signalName":"",
                  "catchEventInstanceKey":-1,
                  "bpmnElementType":"UNSPECIFIED",
                  "processInstanceKey":-1,
                  "processDefinitionKey":22334,
                  "rootProcessInstanceKey":-1,
                  "storageOrdinal":0,
                  "bpmnProcessId":"",
                  "tenantId": "<default>"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// ResourceDeletionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ResourceDeletionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var resourceKey = 1L;
              final var batchOperationKey = 2L;
              final int storageOrdinal = 3;

              return new ResourceDeletionRecord()
                  .setResourceKey(resourceKey)
                  .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
                  .setDeleteHistory(true)
                  .setBatchOperationKey(batchOperationKey)
                  .setBatchOperationType(BatchOperationType.DELETE_PROCESS_INSTANCE)
                  .setResourceType(ResourceType.PROCESS_DEFINITION)
                  .setResourceId("foo")
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "resourceKey":1,
                  "tenantId": "<default>",
                  "deleteHistory": true,
                  "batchOperationKey": 2,
                  "batchOperationType": "DELETE_PROCESS_INSTANCE",
                  "resourceType": "PROCESS_DEFINITION",
                  "resourceId": "foo",
                  "storageOrdinal": 3
                }
                """
      },
      {
        "Empty ResourceDeletionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var resourceKey = 1L;

              return new ResourceDeletionRecord()
                  .setResourceKey(resourceKey)
                  .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
            },
        """
                {
                  "resourceKey":1,
                  "tenantId": "<default>",
                  "deleteHistory": false,
                  "batchOperationKey": -1,
                  "batchOperationType": "DELETE_PROCESS_INSTANCE",
                  "resourceType": "UNKNOWN",
                  "resourceId": "",
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////// AdHocSubProcessInstructionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AdHocSubProcessInstructionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var adHocSubProcessInstructionRecord =
                  new AdHocSubProcessInstructionRecord()
                      .setAdHocSubProcessInstanceKey(1234L)
                      .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
                      .setCompletionConditionFulfilled(true)
                      .setStorageOrdinal(1001);

              adHocSubProcessInstructionRecord.activateElements().add().setElementId("123");
              adHocSubProcessInstructionRecord
                  .activateElements()
                  .add()
                  .setElementId("234")
                  .setVariables(VARIABLES_MSGPACK);

              adHocSubProcessInstructionRecord.setCancelRemainingInstances(true);

              return adHocSubProcessInstructionRecord;
            },
        """
                {
                  "adHocSubProcessInstanceKey": 1234,
                  "tenantId": "<default>",
                  "activateElements": [
                    {
                      "elementId": "123",
                      "variables": {}
                    },
                    {
                      "elementId": "234",
                      "variables": {
                        "foo": "bar"
                      }
                    }
                  ],
                  "cancelRemainingInstances": true,
                  "completionConditionFulfilled": true,
                  "storageOrdinal": 1001
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      /////////////////////// Empty AdHocSubProcessInstructionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty AdHocSubProcessInstructionRecord",
        (Supplier<UnifiedRecordValue>) AdHocSubProcessInstructionRecord::new,
        """
                {
                  "adHocSubProcessInstanceKey": -1,
                  "tenantId": "<default>",
                  "activateElements": [],
                  "cancelRemainingInstances": false,
                  "completionConditionFulfilled": false,
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// CommandDistributionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "CommandDistributionRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var deploymentRecord = new DeploymentRecord();
              deploymentRecord
                  .resources()
                  .add()
                  .setResourceName("my_first_bpmn.bpmn")
                  .setResource(wrapString("This is the contents of the BPMN"));
              deploymentRecord
                  .processesMetadata()
                  .add()
                  .setKey(123)
                  .setVersion(1)
                  .setBpmnProcessId("my_first_process")
                  .setResourceName("my_first_bpmn.bpmn")
                  .setChecksum(wrapString("sha1"));

              return new CommandDistributionRecord()
                  .setPartitionId(1)
                  .setQueueId("totally-random-queue-id")
                  .setValueType(ValueType.DEPLOYMENT)
                  .setIntent(DeploymentIntent.CREATE)
                  .setCommandValue(deploymentRecord)
                  .setAuthInfo(AuthInfo.ofClaims(Map.of(AUTHORIZED_USERNAME, "foo")))
                  .setStartTime(123L)
                  .setDistributionKey(456L)
                  .setCompletionDeferred(true)
                  .setReferenceKey("789");
            },
        """
                {
                  "startTime": 123,
                  "distributionKey": 456,
                  "completionDeferred": true,
                  "referenceKey": "789",
                  "partitionId": 1,
                  "queueId": "totally-random-queue-id",
                  "valueType": "DEPLOYMENT",
                  "intent": "CREATE",
                  "commandValue": {
                    "resources": [{
                      "resource": "VGhpcyBpcyB0aGUgY29udGVudHMgb2YgdGhlIEJQTU4=",
                      "resourceName": "my_first_bpmn.bpmn"
                    }],
                    "processesMetadata": [{
                      "processDefinitionKey": 123,
                      "version": 1,
                      "bpmnProcessId": "my_first_process",
                      "resourceName": "my_first_bpmn.bpmn",
                      "checksum": "c2hhMQ==",
                      "processName": "",
                      "duplicate": false,
                      "tenantId": "<default>",
                      "deploymentKey": -1,
                      "versionTag": ""
                    }],
                    "decisionsMetadata": [],
                    "decisionRequirementsMetadata": [],
                    "formMetadata": [],
                    "resourceMetadata":[],
                    "tenantId": "<default>",
                    "deploymentKey": -1
                  },
                  "authInfo":{"format":"UNKNOWN","claims":{"authorized_username": "foo"}}
                }
                """
      },
      {
        "CommandDistributionRecord with Process Name",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var deploymentRecord = new DeploymentRecord();
              deploymentRecord
                  .resources()
                  .add()
                  .setResourceName("my_first_bpmn.bpmn")
                  .setResource(wrapString("This is the contents of the BPMN"));
              deploymentRecord
                  .processesMetadata()
                  .add()
                  .setKey(123)
                  .setVersion(1)
                  .setBpmnProcessId("my_first_process")
                  .setResourceName("my_first_bpmn.bpmn")
                  .setProcessName("Test Process")
                  .setChecksum(wrapString("sha1"));

              return new CommandDistributionRecord()
                  .setPartitionId(1)
                  .setQueueId("totally-random-queue-id")
                  .setValueType(ValueType.DEPLOYMENT)
                  .setIntent(DeploymentIntent.CREATE)
                  .setCommandValue(deploymentRecord)
                  .setAuthInfo(AuthInfo.ofClaims(Map.of(AUTHORIZED_USERNAME, "foo")));
            },
        """
                {
                  "startTime": -1,
                  "distributionKey": -1,
                  "completionDeferred": false,
                  "referenceKey": "",
                  "partitionId": 1,
                  "queueId": "totally-random-queue-id",
                  "valueType": "DEPLOYMENT",
                  "intent": "CREATE",
                  "commandValue": {
                    "resources": [{
                      "resource": "VGhpcyBpcyB0aGUgY29udGVudHMgb2YgdGhlIEJQTU4=",
                      "resourceName": "my_first_bpmn.bpmn"
                    }],
                    "processesMetadata": [{
                      "processDefinitionKey": 123,
                      "version": 1,
                      "bpmnProcessId": "my_first_process",
                      "resourceName": "my_first_bpmn.bpmn",
                      "checksum": "c2hhMQ==",
                      "processName": "Test Process",
                      "duplicate": false,
                      "tenantId": "<default>",
                      "deploymentKey": -1,
                      "versionTag": ""
                    }],
                    "decisionsMetadata": [],
                    "decisionRequirementsMetadata": [],
                    "formMetadata": [],
                    "resourceMetadata":[],
                    "tenantId": "<default>",
                    "deploymentKey": -1
                  },
                  "authInfo":{"format":"UNKNOWN","claims":{"authorized_username": "foo"}}
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty CommandDistributionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty CommandDistributionRecord",
        (Supplier<UnifiedRecordValue>) () -> new CommandDistributionRecord().setPartitionId(1),
        """
                {
                  "startTime": -1,
                  "distributionKey": -1,
                  "completionDeferred": false,
                  "referenceKey": "",
                  "partitionId": 1,
                  "queueId": null,
                  "valueType": "NULL_VAL",
                  "intent": "UNKNOWN",
                  "commandValue": null,
                  "authInfo":{"format":"UNKNOWN","claims":{}}
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// BufferedCommandRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BufferedCommandRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var commandValue =
                  new ProcessInstanceRecord()
                      .setProcessInstanceKey(1234)
                      .setElementId("activity")
                      .setBpmnElementType(BpmnElementType.SERVICE_TASK);

              return new BufferedCommandRecord()
                  .setProcessInstanceKey(1234)
                  .setProcessDefinitionKey(13)
                  .setTenantId("tenant-1")
                  .setCommandKey(5678)
                  .setValueType(ValueType.PROCESS_INSTANCE)
                  .setIntent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
                  .setCommandValue(commandValue);
            },
        """
                {
                  "processInstanceKey": 1234,
                  "processDefinitionKey": 13,
                  "tenantId": "tenant-1",
                  "commandKey": 5678,
                  "valueType": "PROCESS_INSTANCE",
                  "intent": "ACTIVATE_ELEMENT",
                  "storageOrdinal": 0,
                  "commandValue": {
                    "bpmnProcessId": "",
                    "version": -1,
                    "processDefinitionKey": -1,
                    "processInstanceKey": 1234,
                    "elementId": "activity",
                    "flowScopeKey": -1,
                    "bpmnElementType": "SERVICE_TASK",
                    "parentProcessInstanceKey": -1,
                    "parentElementInstanceKey": -1,
                    "bpmnEventType": "UNSPECIFIED",
                    "tenantId": "<default>",
                    "elementInstancePath":[],
                    "processDefinitionPath": [],
                    "callingElementPath": [],
                    "tags": [],
                    "rootProcessInstanceKey": -1,
                    "storageOrdinal": 0,
                    "businessId": "",
                    "resumeFromJobKey": -1,
                    "resumeFromUserTaskKey": -1,
                    "elementInstanceKey": -1
                  }
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// Empty BufferedCommandRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty BufferedCommandRecord",
        (Supplier<UnifiedRecordValue>)
            () -> new BufferedCommandRecord().setProcessInstanceKey(1234),
        """
                {
                  "processInstanceKey": 1234,
                  "processDefinitionKey": -1,
                  "tenantId": "<default>",
                  "commandKey": -1,
                  "valueType": "NULL_VAL",
                  "intent": "UNKNOWN",
                  "storageOrdinal": 0,
                  "commandValue": null
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// ProcessInstanceBatchRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceBatchRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ProcessInstanceBatchRecord()
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(234L)
                    .setBatchElementInstanceKey(456L)
                    .setIndex(10L)
                    .setStorageOrdinal(9),
        """
                {
                  "processInstanceKey": 123,
                  "processDefinitionKey": 234,
                  "batchElementInstanceKey": 456,
                  "index": 10,
                  "tenantId": "<default>",
                  "storageOrdinal": 9
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// ElementInstanceWalkRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ElementInstanceWalkRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ElementInstanceWalkRecord()
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(234L)
                    .setElementInstanceKey(456L)
                    .setParentKey(345L)
                    .setIndex(567L)
                    .setStorageOrdinal(1001),
        """
                {
                  "processInstanceKey": 123,
                  "processDefinitionKey": 234,
                  "elementInstanceKey": 456,
                  "parentKey": 345,
                  "index": 567,
                  "storageOrdinal": 1001
                }
                """
      },
      {
        "Empty ElementInstanceWalkRecord",
        (Supplier<UnifiedRecordValue>) ElementInstanceWalkRecord::new,
        """
                {
                  "processInstanceKey": -1,
                  "processDefinitionKey": -1,
                  "elementInstanceKey": -1,
                  "parentKey": -1,
                  "index": -1,
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// UserTaskLookupRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UserTaskLookupRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new UserTaskLookupRecord()
                    .setFetchVariables(List.of("foo", "bar"))
                    .setTenantId("tenant-1")
                    .setUserTask(
                        new UserTaskRecord()
                            .setUserTaskKey(123)
                            .setElementId("task")
                            .setAssignee("demo")
                            .setVariables(
                                new UnsafeBuffer(MsgPackConverter.convertToMsgPack("{'foo':1}"))))
                    .setLifecycleState(UserTaskLifecycleState.CREATED),
        """
                {
                  "fetchVariables": ["foo", "bar"],
                  "tenantId": "tenant-1",
                  "userTask": {
                    "bpmnProcessId": "",
                    "processDefinitionKey": -1,
                    "processDefinitionVersion": -1,
                    "processInstanceKey": -1,
                    "elementId": "task",
                    "elementInstanceKey": -1,
                    "assignee": "demo",
                    "candidateGroupsList": [],
                    "candidateUsersList": [],
                    "creationTimestamp": -1,
                    "dueDate": "",
                    "followUpDate": "",
                    "changedAttributes": [],
                    "externalFormReference": "",
                    "variables": {"foo": 1},
                    "customHeaders": {},
                    "action": "",
                    "formKey": -1,
                    "userTaskKey": 123,
                    "tenantId": "<default>",
                    "priority": 50,
                    "tags": [],
                    "deniedReason": "",
                    "listenersConfigKey": -1,
                    "rootProcessInstanceKey": -1,
                    "storageOrdinal": 0,
                    "businessId": "",
                    "displayName": ""
                  },
                  "lifecycleState": "CREATED"
                }
                """
      },
      {
        "Empty UserTaskLookupRecord",
        (Supplier<UnifiedRecordValue>) UserTaskLookupRecord::new,
        """
                {
                  "fetchVariables": [],
                  "tenantId": "<default>",
                  "userTask": {
                    "bpmnProcessId": "",
                    "processDefinitionKey": -1,
                    "processDefinitionVersion": -1,
                    "processInstanceKey": -1,
                    "elementId": "",
                    "elementInstanceKey": -1,
                    "assignee": "",
                    "candidateGroupsList": [],
                    "candidateUsersList": [],
                    "creationTimestamp": -1,
                    "dueDate": "",
                    "followUpDate": "",
                    "changedAttributes": [],
                    "externalFormReference": "",
                    "variables": {},
                    "customHeaders": {},
                    "action": "",
                    "formKey": -1,
                    "userTaskKey": -1,
                    "tenantId": "<default>",
                    "priority": 50,
                    "tags": [],
                    "deniedReason": "",
                    "listenersConfigKey": -1,
                    "rootProcessInstanceKey": -1,
                    "storageOrdinal": 0,
                    "businessId": "",
                    "displayName": ""
                  },
                  "lifecycleState": "UNSPECIFIED"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// Empty ProcessInstanceBatchRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceBatchRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ProcessInstanceBatchRecord()
                    .setProcessInstanceKey(123L)
                    .setBatchElementInstanceKey(456L),
        """
                {
                  "processInstanceKey": 123,
                  "processDefinitionKey": -1,
                  "batchElementInstanceKey": 456,
                  "index": -1,
                  "tenantId": "<default>",
                  "storageOrdinal": 0
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// UserTaskRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UserTaskRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new UserTaskRecord()
                    .setUserTaskKey(123)
                    .setAssignee("myAssignee")
                    .setCandidateGroupsList(List.of("myCandidateGroups"))
                    .setCandidateUsersList(List.of("myCandidateUsers"))
                    .setCreationTimestamp(1699633748000L)
                    .setDueDate("2023-11-11T11:11:00+01:00")
                    .setFollowUpDate("2023-11-12T11:11:00+01:00")
                    .setFormKey(456)
                    .setExternalFormReference("myReference")
                    .setVariables(VARIABLES_MSGPACK)
                    .setCustomHeaders(
                        wrapArray(MsgPackConverter.convertToMsgPack(Map.of("foo", "bar"))))
                    .setChangedAttributes(List.of("foo", "bar"))
                    .setAction("complete")
                    .setBpmnProcessId("test-process")
                    .setProcessDefinitionKey(13)
                    .setProcessDefinitionVersion(12)
                    .setProcessInstanceKey(1234)
                    .setElementId("activity")
                    .setElementInstanceKey(5678)
                    .setPriority(80)
                    .setDeniedReason("Reason to deny lifecycle transition")
                    .setListenersConfigKey(42L)
                    .setRootProcessInstanceKey(4321L)
                    .setStorageOrdinal(7)
                    .setBusinessId("order-4711")
                    .setDisplayName("Review order 4711"),
        """
                {
                  "bpmnProcessId": "test-process",
                  "processDefinitionKey": 13,
                  "processDefinitionVersion": 12,
                  "processInstanceKey": 1234,
                  "elementId": "activity",
                  "elementInstanceKey": 5678,
                  "assignee": "myAssignee",
                  "candidateGroupsList": ["myCandidateGroups"],
                  "candidateUsersList": ["myCandidateUsers"],
                  "creationTimestamp": 1699633748000,
                  "dueDate": "2023-11-11T11:11:00+01:00",
                  "followUpDate": "2023-11-12T11:11:00+01:00",
                  "changedAttributes": ["foo", "bar"],
                  "externalFormReference": "myReference",
                  "variables": {
                    "foo": "bar"
                  },
                  "customHeaders": {
                    "foo": "bar"
                  },
                  "action": "complete",
                  "formKey": 456,
                  "userTaskKey": 123,
                  "tenantId": "<default>",
                  "priority": 80,
                  "tags": [],
                  "deniedReason": "Reason to deny lifecycle transition",
                  "listenersConfigKey": 42,
                  "rootProcessInstanceKey": 4321,
                  "storageOrdinal": 7,
                  "businessId": "order-4711",
                  "displayName": "Review order 4711"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// Empty
      /////////////////////////////////////////////////////////////////////////////////////////////
      // UserTaskRecord//////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty UserTaskRecord",
        (Supplier<UnifiedRecordValue>) UserTaskRecord::new,
        """
                {
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "processDefinitionVersion": -1,
                  "processInstanceKey": -1,
                  "elementId": "",
                  "elementInstanceKey": -1,
                  "assignee": "",
                  "candidateGroupsList": [],
                  "candidateUsersList": [],
                  "creationTimestamp": -1,
                  "dueDate": "",
                  "followUpDate": "",
                  "changedAttributes": [],
                  "externalFormReference": "",
                  "variables": {},
                  "customHeaders": {},
                  "action": "",
                  "formKey": -1,
                  "userTaskKey": -1,
                  "tenantId": "<default>",
                  "priority": 50,
                  "tags": [],
                  "deniedReason": "",
                  "listenersConfigKey": -1,
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "businessId": "",
                  "displayName": ""
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////// UserTaskRecord with nullable variable
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UserTaskRecord WithNullableVariable",
        (Supplier<UnifiedRecordValue>)
            () ->
                new UserTaskRecord()
                    .setVariables(
                        new UnsafeBuffer(MsgPackConverter.convertToMsgPack("{'foo':null}"))),
        """
                {
                  "bpmnProcessId": "",
                  "processDefinitionKey": -1,
                  "processDefinitionVersion": -1,
                  "processInstanceKey": -1,
                  "elementId": "",
                  "elementInstanceKey": -1,
                  "assignee": "",
                  "candidateGroupsList": [],
                  "candidateUsersList": [],
                  "creationTimestamp": -1,
                  "dueDate": "",
                  "followUpDate": "",
                  "changedAttributes": [],
                  "externalFormReference": "",
                  "variables": {
                    "foo": null
                  },
                  "customHeaders": {},
                  "action": "",
                  "formKey": -1,
                  "userTaskKey": -1,
                  "tenantId": "<default>",
                  "priority": 50,
                  "tags": [],
                  "deniedReason": "",
                  "listenersConfigKey": -1,
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "businessId": "",
                  "displayName": ""
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// ProcessInstanceMigrationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceMigrationRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ProcessInstanceMigrationRecord()
                    .setTenantId("tenantId")
                    .setProcessInstanceKey(123L)
                    .setTargetProcessDefinitionKey(456L)
                    .addMappingInstruction(
                        new ProcessInstanceMigrationMappingInstruction()
                            .setSourceElementId("sourceId")
                            .setTargetElementId("targetId"))
                    .addMappingInstruction(
                        new ProcessInstanceMigrationMappingInstruction()
                            .setSourceElementId("sourceId2"))
                    .addMappingInstruction(
                        new ProcessInstanceMigrationMappingInstruction()
                            .setTargetElementId("targetId3"))
                    .setRootProcessInstanceKey(321L)
                    .setStorageOrdinal(6)
                    .setProcessDefinitionKey(234L)
                    .setBpmnProcessId("bpmnProcessId"),
        """
                {
                  "tenantId": "tenantId",
                  "processInstanceKey": 123,
                  "targetProcessDefinitionKey": 456,
                  "mappingInstructions": [{
                    "sourceElementId": "sourceId",
                    "targetElementId": "targetId"
                  }, {
                    "sourceElementId": "sourceId2",
                    "targetElementId": ""
                  }, {
                    "sourceElementId": "",
                    "targetElementId": "targetId3"
                  }],
                  "rootProcessInstanceKey": 321,
                  "storageOrdinal": 6,
                  "processDefinitionKey": 234,
                  "bpmnProcessId": "bpmnProcessId",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty ProcessInstanceMigrationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceMigrationRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ProcessInstanceMigrationRecord()
                    .setProcessInstanceKey(123L)
                    .setTargetProcessDefinitionKey(456L),
        """
                {
                  "tenantId": "<default>",
                  "processInstanceKey": 123,
                  "targetProcessDefinitionKey": 456,
                  "mappingInstructions": [],
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "processDefinitionKey": -1,
                  "bpmnProcessId": "",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// ProcessInstanceBusinessIdRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessInstanceBusinessIdRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ProcessInstanceBusinessIdRecord()
                    .setTenantId("tenantId")
                    .setProcessInstanceKey(123L)
                    .setBusinessId("order-42")
                    .setRootProcessInstanceKey(321L)
                    .setProcessDefinitionKey(234L)
                    .setBpmnProcessId("bpmnProcessId"),
        """
                {
                  "tenantId": "tenantId",
                  "processInstanceKey": 123,
                  "businessId": "order-42",
                  "rootProcessInstanceKey": 321,
                  "storageOrdinal": 0,
                  "processDefinitionKey": 234,
                  "bpmnProcessId": "bpmnProcessId",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty ProcessInstanceBusinessIdRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ProcessInstanceBusinessIdRecord",
        (Supplier<UnifiedRecordValue>)
            () -> new ProcessInstanceBusinessIdRecord().setProcessInstanceKey(123L),
        """
                {
                  "tenantId": "<default>",
                  "processInstanceKey": 123,
                  "businessId": "",
                  "rootProcessInstanceKey": -1,
                  "storageOrdinal": 0,
                  "processDefinitionKey": -1,
                  "bpmnProcessId": "",
                  "elementInstanceKey": -1
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// CompensationSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "CompensationSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new CompensationSubscriptionRecord()
                    .setTenantId("tenantId")
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(456L)
                    .setCompensableActivityId("elementActivityId")
                    .setThrowEventId("elementThrowEventId")
                    .setThrowEventInstanceKey(123L)
                    .setCompensationHandlerId("compensationActivityElementId")
                    .setCompensationHandlerInstanceKey(100L)
                    .setCompensableActivityScopeKey(789L)
                    .setCompensableActivityInstanceKey(123L)
                    .setStorageOrdinal(1234)
                    .setVariables(VARIABLES_MSGPACK),
        """
                {
                  "tenantId": "tenantId",
                  "processInstanceKey": 123,
                  "processDefinitionKey": 456,
                  "compensableActivityId": "elementActivityId",
                  "throwEventId": "elementThrowEventId",
                  "throwEventInstanceKey": 123,
                  "compensationHandlerId": "compensationActivityElementId",
                  "compensationHandlerInstanceKey": 100,
                  "compensableActivityScopeKey": 789,
                  "compensableActivityInstanceKey": 123,
                  "storageOrdinal": 1234,
                  "variables": {
                    "foo": "bar"
                  }
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty CompensationSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "CompensationSubscriptionRecord",
        (Supplier<UnifiedRecordValue>) CompensationSubscriptionRecord::new,
        """
                {
                  "tenantId": "<default>",
                  "processInstanceKey": -1,
                  "processDefinitionKey": -1,
                  "compensableActivityId": "",
                  "throwEventId": "",
                  "throwEventInstanceKey": -1,
                  "compensationHandlerId": "",
                  "compensationHandlerInstanceKey": -1,
                  "compensableActivityScopeKey": -1,
                  "compensableActivityInstanceKey": -1,
                  "storageOrdinal": 0,
                  "variables": {}
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////// MessageCorrelationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MessageCorrelationRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String correlationKey = "test-key";
              final String messageName = "test-message";
              final long processInstanceKey = 1L;
              final long messageKey = 2L;
              final long requestId = 3L;
              final int requestStreamId = 4;
              final int storageOrdinal = 6;

              return new MessageCorrelationRecord()
                  .setCorrelationKey(correlationKey)
                  .setName(messageName)
                  .setVariables(VARIABLES_MSGPACK)
                  .setTenantId("foo")
                  .setProcessInstanceKey(processInstanceKey)
                  .setMessageKey(messageKey)
                  .setRequestId(requestId)
                  .setRequestStreamId(requestStreamId)
                  .setProcessDefinitionKey(5L)
                  .setBusinessId("biz-42")
                  .setStorageOrdinal(storageOrdinal);
            },
        """
                {
                  "correlationKey": "test-key",
                  "variables": {
                    "foo": "bar"
                  },
                  "name": "test-message",
                  "tenantId": "foo",
                  "processInstanceKey": 1,
                  "messageKey": 2,
                  "requestId": 3,
                  "requestStreamId": 4,
                  "processDefinitionKey": 5,
                  "businessId": "biz-42",
                  "storageOrdinal": 6
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// UserRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UserRecord",
        (Supplier<UserRecord>)
            () ->
                new UserRecord()
                    .setUserKey(1L)
                    .setUsername("foobar")
                    .setName("Foo Bar")
                    .setEmail("foo@bar")
                    .setPassword("f00b4r"),
        """
                {
                  "userKey": 1,
                  "username": "foobar",
                  "name": "Foo Bar",
                  "email": "foo@bar",
                  "password": "f00b4r"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// Empty UserRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UserRecord",
        (Supplier<UserRecord>) () -> new UserRecord().setUsername("foobar"),
        """
                {
                  "userKey": -1,
                  "username": "foobar",
                  "name": "",
                  "email": "",
                  "password": ""
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// ClockRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ClockRecord (pin)",
        (Supplier<ClockRecord>) () -> new ClockRecord().pinAt(5),
        """
                {
                  "time": 5
                }
                """
      },
      {
        "ClockRecord (offset)",
        (Supplier<ClockRecord>) () -> new ClockRecord().offsetBy(30),
        """
                {
                  "time": 30
                }
                """
      },
      {
        "ClockRecord (none)",
        (Supplier<ClockRecord>)
            () -> {
              final var record = new ClockRecord().offsetBy(30);
              record.reset();
              return record;
            },
        """
                {
                  "time": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// ClusterVariableRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ClusterVariableRecord (minimal)",
        (Supplier<ClusterVariableRecord>)
            () ->
                new ClusterVariableRecord()
                    .setName("tenantVar")
                    .setTenantScope()
                    .setTenantId("tenant-1")
                    .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("42"))),
        """
                {
                  "name": "tenantVar",
                  "value": "42",
                  "scope": "TENANT",
                  "tenantId": "tenant-1",
                  "metadata": {},
                  "kind": "JSON",
                  "secretReferences": []
                }
                """
      },
      {
        "ClusterVariableRecord (fully populated)",
        (Supplier<ClusterVariableRecord>)
            () ->
                new ClusterVariableRecord()
                    .setName("secretVar")
                    .setGlobalScope()
                    .setTenantId("<default>")
                    .setValue(
                        new UnsafeBuffer(
                            MsgPackConverter.convertToMsgPack(
                                Map.of("auth", "camunda.secrets.token"))))
                    .setMetadata(
                        new UnsafeBuffer(
                            MsgPackConverter.convertToMsgPack(Map.of("credentialType", "OAUTH2"))))
                    .setKind(ClusterVariableKind.SECRET_REFERENCE)
                    .addSecretReference("default", "token", "/auth"),
        """
                {
                  "name": "secretVar",
                  "value": "{\\"auth\\":\\"camunda.secrets.token\\"}",
                  "scope": "GLOBAL",
                  "tenantId": "<default>",
                  "metadata": { "credentialType": "OAUTH2" },
                  "kind": "SECRET_REFERENCE",
                  "secretReferences": [
                    {
                      "storeId": "default",
                      "secretReference": "token",
                      "path": "/auth"
                    }
                  ]
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// AuthorizationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Authorization record (ID-based)",
        (Supplier<AuthorizationRecord>)
            () ->
                new AuthorizationRecord()
                    .setAuthorizationKey(1L)
                    .setOwnerId("ownerId")
                    .setOwnerType(AuthorizationOwnerType.USER)
                    .setResourceMatcher(AuthorizationResourceMatcher.ID)
                    .setResourceId("resourceId")
                    .setResourceType(AuthorizationResourceType.RESOURCE)
                    .setPermissionTypes(Set.of(PermissionType.CREATE)),
        """
                {
                  "authorizationKey": 1,
                  "ownerId": "ownerId",
                  "ownerType": "USER",
                  "resourceMatcher": "ID",
                  "resourceId": "resourceId",
                  "resourcePropertyName": "",
                  "resourceType": "RESOURCE",
                  "permissionTypes": [
                    "CREATE"
                  ]
                }
                """
      },
      {
        "Authorization record (property-based)",
        (Supplier<AuthorizationRecord>)
            () ->
                new AuthorizationRecord()
                    .setAuthorizationKey(2L)
                    .setOwnerId("ownerId")
                    .setOwnerType(AuthorizationOwnerType.USER)
                    .setResourceMatcher(AuthorizationResourceMatcher.PROPERTY)
                    .setResourcePropertyName("candidateUsers")
                    .setResourceType(AuthorizationResourceType.USER_TASK)
                    .setPermissionTypes(Set.of(PermissionType.COMPLETE)),
        """
                {
                  "authorizationKey": 2,
                  "ownerId": "ownerId",
                  "ownerType": "USER",
                  "resourceMatcher": "PROPERTY",
                  "resourceId": "",
                  "resourcePropertyName": "candidateUsers",
                  "resourceType": "USER_TASK",
                  "permissionTypes": [
                     "COMPLETE"
                  ]
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty AuthorizationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty AuthorizationRecord",
        (Supplier<AuthorizationRecord>)
            () ->
                new AuthorizationRecord()
                    .setResourceMatcher(AuthorizationResourceMatcher.UNSPECIFIED),
        """
                {
                  "authorizationKey": -1,
                  "ownerId": "",
                  "ownerType": "UNSPECIFIED",
                  "resourceMatcher": "UNSPECIFIED",
                  "resourceId": "",
                  "resourcePropertyName": "",
                  "resourceType": "UNSPECIFIED",
                  "permissionTypes": []
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////// Empty MessageCorrelationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MessageCorrelationRecord",
        (Supplier<MessageCorrelationRecord>)
            () -> {
              final String correlationKey = "test-key";
              final String messageName = "test-message";

              return new MessageCorrelationRecord()
                  .setCorrelationKey(correlationKey)
                  .setName(messageName);
            },
        """
                {
                  "correlationKey": "test-key",
                  "variables": {},
                  "name": "test-message",
                  "tenantId": "<default>",
                  "processInstanceKey": -1,
                  "messageKey": -1,
                  "requestId": -1,
                  "requestStreamId": -1,
                  "processDefinitionKey": -1,
                  "businessId": "",
                  "storageOrdinal": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// RoleRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Role record",
        (Supplier<RoleRecord>)
            () ->
                new RoleRecord()
                    .setRoleKey(1L)
                    .setRoleId("id")
                    .setName("role")
                    .setDescription("description")
                    .setEntityId("entityId")
                    .setEntityType(EntityType.USER),
        """
                {
                  "roleKey": 1,
                  "roleId": "id",
                  "name": "role",
                  "description": "description",
                  "entityId": "entityId",
                  "entityType": "USER"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty RoleRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty RoleRecord",
        (Supplier<RoleRecord>) () -> new RoleRecord().setRoleId("roleId"),
        """
                {
                  "roleKey": -1,
                  "roleId": "roleId",
                  "name": "",
                  "description": "",
                  "entityId": "",
                  "entityType": "UNSPECIFIED"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// TenantRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "TenantRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new TenantRecord()
                    .setTenantKey(123L)
                    .setTenantId("tenant-abc")
                    .setName("Test Tenant")
                    .setDescription("Test Description")
                    .setEntityId("entity-xyz")
                    .setEntityType(EntityType.USER),
        """
                {
                  "tenantKey": 123,
                  "tenantId": "tenant-abc",
                  "name": "Test Tenant",
                  "description": "Test Description",
                  "entityId": "entity-xyz",
                  "entityType": "USER"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      /////////////////////////////////////// Empty TenantRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty TenantRecord",
        (Supplier<UnifiedRecordValue>) () -> new TenantRecord().setTenantId("tenantId"),
        """
                {
                  "tenantKey": -1,
                  "tenantId": "tenantId",
                  "name": "",
                  "description": "",
                  "entityId": "",
                  "entityType": "UNSPECIFIED"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// ScaleRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ScaleRecord (empty)",
        (Supplier<ScaleRecord>) ScaleRecord::new,
        """
                {
                  "desiredPartitionCount": -1,
                  "redistributedPartitions": [],
                  "relocatedPartitions": [],
                  "messageCorrelationPartitions": -1,
                  "scalingPosition": -1
                }
                """
      },
      {
        "ScaleRecord",
        (Supplier<ScaleRecord>) () -> new ScaleRecord().setDesiredPartitionCount(5),
        """
                {
                 "desiredPartitionCount": 5,
                  "redistributedPartitions": [],
                  "relocatedPartitions": [],
                  "messageCorrelationPartitions": -1,
                  "scalingPosition": -1
                }
                """
      },
      {
        "ScaleRecord w/ redistributedPartitions & relocatedPartitions & scalingPosition",
        (Supplier<ScaleRecord>)
            () ->
                new ScaleRecord()
                    .setDesiredPartitionCount(5)
                    .setRelocatedPartitions(List.of(4, 5))
                    .setRedistributedPartitions(List.of(4, 5))
                    .setMessageCorrelationPartitions(5)
                    .setScalingPosition(199L),
        """
                {
                 "desiredPartitionCount": 5,
                  "redistributedPartitions": [4,5],
                  "relocatedPartitions": [4,5],
                  "messageCorrelationPartitions": 5,
                  "scalingPosition": 199
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// GroupRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Group record",
        (Supplier<GroupRecord>)
            () ->
                new GroupRecord()
                    .setGroupKey(1L)
                    .setGroupId("groupId")
                    .setName("group")
                    .setDescription("description")
                    .setEntityId("entityId")
                    .setEntityType(EntityType.USER),
        """
                {
                  "groupKey": 1,
                  "groupId": "groupId",
                  "name": "group",
                  "description": "description",
                  "entityId": "entityId",
                  "entityType": "USER"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty GroupRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty GroupRecord",
        (Supplier<GroupRecord>) () -> new GroupRecord().setGroupId("groupId"),
        """
                {
                  "groupKey": -1,
                  "groupId": "groupId",
                  "name": "",
                  "description": "",
                  "entityId": "",
                  "entityType": "UNSPECIFIED"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// MappingRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Mapping rule record",
        (Supplier<MappingRuleRecord>)
            () ->
                new MappingRuleRecord()
                    .setMappingRuleKey(1L)
                    .setClaimName("claimName")
                    .setClaimValue("claimValue")
                    .setMappingRuleId("id1")
                    .setName("name"),
        """
                {
                  "mappingRuleKey": 1,
                  "claimName": "claimName",
                  "claimValue": "claimValue",
                  "mappingRuleId": "id1",
                  "name": "name"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty MappingRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MappingRuleRecord",
        (Supplier<MappingRuleRecord>)
            () -> new MappingRuleRecord().setMappingRuleId("mappingRuleId"),
        """
                {
                  "mappingRuleKey": -1,
                  "mappingRuleId": "mappingRuleId",
                  "claimName": "",
                  "claimValue": "",
                  "name": ""
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// IdentitySetupRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "IdentitySetup record",
        (Supplier<IdentitySetupRecord>)
            () ->
                new IdentitySetupRecord()
                    .addRole(
                        new RoleRecord()
                            .setRoleKey(1)
                            .setRoleId("id")
                            .setName("roleName")
                            .setDescription("description")
                            .setEntityId("entityId")
                            .setEntityType(EntityType.USER))
                    .addRoleMember(
                        new RoleRecord()
                            .setRoleId("id")
                            .setEntityType(EntityType.USER)
                            .setEntityId("username"))
                    .addUser(
                        new UserRecord()
                            .setUserKey(3L)
                            .setUsername("username")
                            .setName("name")
                            .setEmail("email")
                            .setPassword("password"))
                    .addUser(
                        new UserRecord()
                            .setUserKey(4L)
                            .setUsername("foo")
                            .setName("bar")
                            .setEmail("baz")
                            .setPassword("qux"))
                    .setDefaultTenant(
                        new TenantRecord().setTenantKey(5).setTenantId("id").setName("name"))
                    .addTenant(
                        new TenantRecord().setTenantKey(42).setTenantId("foo").setName("Foo"))
                    .addTenantMember(
                        new TenantRecord()
                            .setTenantId("id")
                            .setEntityType(EntityType.ROLE)
                            .setEntityId("id"))
                    .addMappingRule(
                        new MappingRuleRecord()
                            .setMappingRuleKey(6)
                            .setMappingRuleId("id1")
                            .setClaimName("claim1")
                            .setClaimValue("value1")
                            .setName("Claim 1"))
                    .addMappingRule(
                        new MappingRuleRecord()
                            .setMappingRuleKey(7)
                            .setMappingRuleId("id2")
                            .setClaimName("claim2")
                            .setClaimValue("value2")
                            .setName("Claim 2"))
                    .addAuthorization(
                        new AuthorizationRecord()
                            .setOwnerId("id2")
                            .setOwnerType(AuthorizationOwnerType.MAPPING_RULE)
                            .setResourceType(AuthorizationResourceType.RESOURCE)
                            .setResourceMatcher(AuthorizationResourceMatcher.ID)
                            .setResourceId("resource-id")
                            .setPermissionTypes(Set.of(PermissionType.CREATE)))
                    .addGroup(new GroupRecord().setGroupId("group1").setName("Group 1"))
                    .addGroupMember(
                        new GroupRecord()
                            .setGroupId("group1")
                            .setEntityType(EntityType.USER)
                            .setEntityId("username")),
        """
                {
                  "roles": [
                    {
                      "roleKey": 1,
                      "roleId": "id",
                      "name": "roleName",
                      "description": "description",
                      "entityId": "entityId",
                      "entityType": "USER"
                    }
                  ],
                  "roleMembers": [
                    {
                      "roleKey": -1,
                      "roleId": "id",
                      "name": "",
                      "description": "",
                      "entityId": "username",
                      "entityType": "USER"
                    }
                  ],
                  "users": [
                    {
                      "userKey": 3,
                      "username": "username",
                      "name": "name",
                      "email": "email",
                      "password": "password"
                    },
                    {
                      "userKey": 4,
                      "username": "foo",
                      "name": "bar",
                      "email": "baz",
                      "password": "qux"
                    }
                  ],
                  "defaultTenant": {
                    "tenantKey": 5,
                    "tenantId": "id",
                    "name": "name",
                    "description": "",
                    "entityId": "",
                    "entityType": "UNSPECIFIED"
                  },
                  "tenants": [
                    {
                      "tenantKey": 42,
                      "tenantId": "foo",
                      "name": "Foo",
                      "description": "",
                      "entityId": "",
                      "entityType": "UNSPECIFIED"
                    }
                  ],
                  "tenantMembers": [
                    {
                      "tenantKey": -1,
                      "tenantId": "id",
                      "name": "",
                      "description": "",
                      "entityId": "id",
                      "entityType": "ROLE"
                    }
                  ],
                  "mappingRules": [
                    {
                      "mappingRuleKey": 6,
                      "mappingRuleId": "id1",
                      "claimName": "claim1",
                      "claimValue": "value1",
                      "name": "Claim 1"
                    },
                    {
                      "mappingRuleKey": 7,
                      "mappingRuleId": "id2",
                      "claimName": "claim2",
                      "claimValue": "value2",
                      "name": "Claim 2"
                    }
                  ],
                  "authorizations": [
                    {
                      "authorizationKey": -1,
                      "ownerId": "id2",
                      "ownerType": "MAPPING_RULE",
                      "resourceMatcher": "ID",
                      "resourceId": "resource-id",
                      "resourcePropertyName": "",
                      "resourceType": "RESOURCE",
                      "permissionTypes": ["CREATE"]
                    }
                  ],
                  "groups": [
                    {
                      "groupKey": -1,
                      "groupId": "group1",
                      "name": "Group 1",
                      "description": "",
                      "entityId": "",
                      "entityType": "UNSPECIFIED"
                    }
                  ],
                  "groupMembers": [
                    {
                      "groupKey": -1,
                      "groupId": "group1",
                      "name": "",
                      "description": "",
                      "entityId": "username",
                      "entityType": "USER"
                    }
                  ]
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty IdentitySetupRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty IdentitySetupRecord",
        (Supplier<IdentitySetupRecord>)
            () ->
                new IdentitySetupRecord()
                    .setDefaultTenant(new TenantRecord().setTenantId("tenantId")),
        """
                {
                    "roles": [],
                    "users": [],
                    "defaultTenant": {
                        "tenantKey": -1,
                        "tenantId": "tenantId",
                        "name": "",
                        "description": "",
                        "entityId": "",
                        "entityType": "UNSPECIFIED"
                    },
                    "tenants": [],
                    "mappingRules": [],
                    "roleMembers": [],
                    "tenantMembers": [],
                    "authorizations": [],
                    "groups": [],
                    "groupMembers": []
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty BatchOperationCreationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty BatchOperationCreationRecord",
        (Supplier<BatchOperationCreationRecord>)
            () ->
                new BatchOperationCreationRecord()
                    .setBatchOperationKey(12345L)
                    .setPartitionIds(List.of(1, 2, 3))
                    .setBatchOperationType(BatchOperationType.CANCEL_PROCESS_INSTANCE),
        """
                {
                  "batchOperationKey": 12345,
                  "batchOperationType": "CANCEL_PROCESS_INSTANCE",
                  "entityFilterBuffer": {"expandable":false},
                  "entityFilter": null,
                  "partitionIds": [1, 2, 3],
                  "migrationPlan":{"targetProcessDefinitionKey":-1,"mappingInstructions":[],"empty":false,"encodedLength":50},
                  "modificationPlan":{"moveInstructions":[],"empty":false,"encodedLength":19},
                  "jobUpdatePlan":{"timeout":null,"retries":null,"priority":null,"changedAttributes":[],"empty":false,"encodedLength":48},
                  "authenticationBuffer": {"expandable":false},
                  "authorizationCheckBuffer": {"expandable":false},
                  "followUpCommand": {
                    "valueType": "NULL_VAL",
                    "intent": "UNKNOWN",
                    "recordValue": null
                  },
                  "storageOrdinal": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Full BatchOperationCreationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BatchOperationCreationRecord",
        (Supplier<BatchOperationCreationRecord>)
            () ->
                new BatchOperationCreationRecord()
                    .setBatchOperationKey(12345L)
                    .setPartitionIds(List.of(1, 2, 3))
                    .setBatchOperationType(BatchOperationType.MIGRATE_PROCESS_INSTANCE)
                    .setEntityFilter(
                        toMessagePack("{'processDefinitionKey': 67890, 'state': 'ACTIVE'}"))
                    .setMigrationPlan(
                        new BatchOperationProcessInstanceMigrationPlan()
                            .setTargetProcessDefinitionKey(98765L)
                            .addMappingInstruction(
                                new ProcessInstanceMigrationMappingInstruction()
                                    .setSourceElementId("sourceTask")
                                    .setTargetElementId("targetTask")))
                    .setModificationPlan(
                        new BatchOperationProcessInstanceModificationPlan()
                            .addMoveInstruction(
                                new ProcessInstanceModificationMoveInstruction()
                                    .setSourceElementId("sourceTask")
                                    .setTargetElementId("targetTask")
                                    .addVariableInstruction(
                                        new ProcessInstanceModificationVariableInstruction()
                                            .setVariables(VARIABLES_MSGPACK)
                                            .setElementId("sub-process"))
                                    .setAncestorScopeKey(55555L)
                                    .setInferAncestorScopeFromSourceHierarchy(true)))
                    .setAuthentication(
                        toMessagePack(
                            """
                            {
                              'authenticated_username': 'bud spencer',
                              'authenticated_client_id': 'client-123',
                              'authenticated_group_ids': ['groupA', 'groupB'],
                              'authenticated_role_ids': ['roleX', 'roleY'],
                              'authenticated_tenant_ids': ['tenant1', 'tenant2'],
                              'authenticated_mapping_ids': ['mapping1', 'mapping2'],
                              'claims': {
                                'email': 'budspencer@example.com',
                                'department': 'engineering'
                              }
                            }
                            """))
                    .setAuthorizationCheck(
                        toMessagePack(
                            """
                            {
                              'resource_type': 'PROCESS_DEFINITION',
                              'permission_type': 'UPDATE_PROCESS_INSTANCE',
                              'resource_ids': 'foobar_process'
                            }
                            """))
                    .setFollowUpCommand(
                        ValueType.HISTORY_DELETION,
                        HistoryDeletionIntent.DELETE,
                        new HistoryDeletionRecord()
                            .setResourceKey(1)
                            .setResourceType(HistoryDeletionType.PROCESS_DEFINITION))
                    .setStorageOrdinal(11),
        """
                {
                   "batchOperationKey": 12345,
                   "batchOperationType": "MIGRATE_PROCESS_INSTANCE",
                   "entityFilterBuffer": {
                     "expandable": false
                   },
                  "partitionIds": [1, 2, 3],
                   "entityFilter": "{\\"processDefinitionKey\\":67890,\\"state\\":\\"ACTIVE\\"}",
                   "migrationPlan": {
                     "mappingInstructions": [
                       {
                         "targetElementId": "targetTask",
                         "sourceElementId": "sourceTask"
                       }
                     ],
                     "targetProcessDefinitionKey": 98765,
                     "empty": false,
                     "encodedLength": 109
                   },
                   "modificationPlan": {
                     "moveInstructions": [
                       {
                         "sourceElementInstanceKey": -1,
                         "targetElementId": "targetTask",
                         "sourceElementId": "sourceTask",
                         "variableInstructions": [{
                           "elementId": "sub-process",
                           "variables": {
                             "foo": "bar"
                           }
                         }],
                         "ancestorScopeKey": 55555,
                         "inferAncestorScopeFromSourceHierarchy": true,
                         "useSourceParentKeyAsAncestorScopeKey": false
                       }
                     ],
                     "empty": false,
                     "encodedLength": 265
                   },
                   "jobUpdatePlan": {
                     "retries": null,
                     "timeout": null,
                     "priority": null,
                     "changedAttributes": [],
                     "empty": false,
                     "encodedLength": 48
                   },
                   "authenticationBuffer": {
                     "expandable": false
                   },
                   "authorizationCheckBuffer": {
                     "expandable": false
                   },
                    "followUpCommand": {
                      "valueType": "HISTORY_DELETION",
                      "intent": "DELETE",
                      "recordValue": {
                        "resourceKey": 1,
                        "resourceType": "PROCESS_DEFINITION",
                        "resourceStorageOrdinal": 0,
                        "processId": "",
                        "tenantId": "<default>",
                        "decisionDefinitionId": ""
                      }
                    },
                    "storageOrdinal": 11
                 }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// UpdateJob BatchOperationCreationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UpdateJob BatchOperationCreationRecord",
        (Supplier<BatchOperationCreationRecord>)
            () ->
                new BatchOperationCreationRecord()
                    .setBatchOperationKey(12345L)
                    .setPartitionIds(List.of(1, 2, 3))
                    .setBatchOperationType(BatchOperationType.UPDATE_JOB)
                    .setEntityFilter(toMessagePack("{'type': 'myJobType'}"))
                    .setJobUpdatePlan(
                        new BatchOperationJobUpdatePlan().setPriority(80).setRetries(5))
                    .setStorageOrdinal(12),
        """
                {
                  "batchOperationKey": 12345,
                  "batchOperationType": "UPDATE_JOB",
                  "entityFilterBuffer": {"expandable":false},
                  "entityFilter": "{\\"type\\":\\"myJobType\\"}",
                  "partitionIds": [1, 2, 3],
                  "migrationPlan":{"targetProcessDefinitionKey":-1,"mappingInstructions":[],"empty":false,"encodedLength":50},
                  "modificationPlan":{"moveInstructions":[],"empty":false,"encodedLength":19},
                  "jobUpdatePlan":{"retries":5,"timeout":null,"priority":80,"changedAttributes":["retries","priority"],"empty":false,"encodedLength":65},
                  "authenticationBuffer": {"expandable":false},
                  "authorizationCheckBuffer": {"expandable":false},
                  "followUpCommand": {
                    "valueType": "NULL_VAL",
                    "intent": "UNKNOWN",
                    "recordValue": null
                  },
                  "storageOrdinal": 12
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////// Empty BatchOperationChunkRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty BatchOperationChunkRecord",
        (Supplier<BatchOperationChunkRecord>)
            () -> new BatchOperationChunkRecord().setBatchOperationKey(12345L),
        """
                {
                  "batchOperationKey": 12345,
                  "items": [],
                  "storageOrdinal": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// BatchOperationChunkRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BatchOperationChunkRecord",
        (Supplier<BatchOperationChunkRecord>)
            () ->
                new BatchOperationChunkRecord()
                    .setBatchOperationKey(12345L)
                    .setItems(
                        List.of(
                            new BatchOperationItem(1L, 2L, 3L, 1001),
                            new BatchOperationItem().setItemKey(2L).setProcessInstanceKey(2L)))
                    .setStorageOrdinal(14),
        """
                {
                  "items": [
                    {
                      "itemKey": 1,
                      "processInstanceKey": 2,
                      "rootProcessInstanceKey": 3,
                      "storageOrdinal": 1001,
                      "empty": false,
                      "encodedLength": 72
                    },
                    {
                      "itemKey": 2,
                      "processInstanceKey": 2,
                      "rootProcessInstanceKey": -1,
                      "storageOrdinal": 0,
                      "empty": false,
                      "encodedLength": 70
                    }
                  ],
                  "batchOperationKey": 12345,
                  "storageOrdinal": 14
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// BatchOperationExecutionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BatchOperationExecutionRecord",
        (Supplier<BatchOperationExecutionRecord>)
            () ->
                new BatchOperationExecutionRecord()
                    .setBatchOperationKey(12345L)
                    .setItems(
                        List.of(
                            new BatchOperationExecutionItem(1L, 1001),
                            new BatchOperationExecutionItem(2L, 1002)))
                    .setStorageOrdinal(15),
        """
                {
                  "batchOperationKey": 12345,
                  "itemKeys": [1, 2],
                  "items": [
                    { "itemKey": 1, "storageOrdinal": 1001 },
                    { "itemKey": 2, "storageOrdinal": 1002 }
                  ],
                  "storageOrdinal": 15
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////// BatchOperationExecutionRecord with keys only
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BatchOperationExecutionRecord with keys only",
        (Supplier<BatchOperationExecutionRecord>)
            () ->
                new BatchOperationExecutionRecord()
                    .setBatchOperationKey(12345L)
                    .setItemKeys(new TreeSet<>(Set.of(1L, 2L)))
                    .setStorageOrdinal(15),
        """
                {
                  "batchOperationKey": 12345,
                  "itemKeys": [1, 2],
                  "items": [
                    { "itemKey": 1, "storageOrdinal": 0 },
                    { "itemKey": 2, "storageOrdinal": 0 }
                  ],
                  "storageOrdinal": 15
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////// Empty BatchOperationExecutionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty BatchOperationExecutionRecord",
        (Supplier<BatchOperationExecutionRecord>)
            () -> new BatchOperationExecutionRecord().setBatchOperationKey(12345L),
        """
                {
                  "batchOperationKey": 12345,
                  "itemKeys": [],
                  "items": [],
                  "storageOrdinal": 0
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////// BatchOperationLifecycleManagementRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "BatchOperationLifecycleManagementRecord",
        (Supplier<BatchOperationLifecycleManagementRecord>)
            () ->
                new BatchOperationLifecycleManagementRecord()
                    .setBatchOperationKey(12345L)
                    .setStorageOrdinal(16),
        """
                {
                  "batchOperationKey": 12345,
                  "errors":[],
                  "storageOrdinal": 16
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// UsageMetricRecord rPI
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UsageMetricRecord rPI",
        (Supplier<UsageMetricRecord>)
            () ->
                new UsageMetricRecord()
                    .setIntervalType(IntervalType.ACTIVE)
                    .setEventType(EventType.RPI)
                    .setStartTime(123L)
                    .setEndTime(124L)
                    .setCounterValues(USAGE_METRICS_MSGPACK),
        """
                {
                  "intervalType": "ACTIVE",
                  "eventType": "RPI",
                  "resetTime": -1,
                  "startTime": 123,
                  "endTime": 124,
                  "counterValues": {"tenant1":5},
                  "setValues": {}
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// UsageMetricRecord eDI
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "UsageMetricRecord eDI",
        (Supplier<UsageMetricRecord>)
            () ->
                new UsageMetricRecord()
                    .setIntervalType(IntervalType.ACTIVE)
                    .setEventType(EventType.EDI)
                    .setStartTime(123L)
                    .setEndTime(124L)
                    .setCounterValues(USAGE_METRICS_MSGPACK),
        """
                {
                  "intervalType": "ACTIVE",
                  "eventType": "EDI",
                  "resetTime": -1,
                  "startTime": 123,
                  "endTime": 124,
                  "counterValues": {"tenant1":5},
                  "setValues": {}
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty UsageMetricRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty UsageMetricRecord",
        (Supplier<UsageMetricRecord>) UsageMetricRecord::new,
        """
                {
                  "intervalType": "ACTIVE",
                  "eventType": "NONE",
                  "resetTime": -1,
                  "startTime": -1,
                  "endTime": -1,
                  "counterValues": {},
                  "setValues": {}
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////////// MultiInstanceRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "MultiInstanceRecord",
        (Supplier<MultiInstanceRecord>)
            () ->
                new MultiInstanceRecord()
                    .setInputCollection(
                        List.of(
                            new UnsafeBuffer(MsgPackConverter.convertToMsgPack("1")),
                            new UnsafeBuffer(MsgPackConverter.convertToMsgPack("2")),
                            new UnsafeBuffer(MsgPackConverter.convertToMsgPack("3"))))
                    .setStorageOrdinal(1234),
        """
                {
                  "inputCollection": ["1", "2", "3"],
                  "storageOrdinal": 1234
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// Empty MultiInstanceRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty MultiInstanceRecord",
        (Supplier<MultiInstanceRecord>) MultiInstanceRecord::new,
        """
                {
                  "inputCollection": [],
                  "storageOrdinal": 0
                }
                """
      },
      ////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// RuntimeInstructionRecord ////////////////////////////////
      ////////////////////////////////////////////////////////////////////////////////////////////
      {
        "RuntimeInstructionRecord",
        (Supplier<RuntimeInstructionRecord>)
            () ->
                new RuntimeInstructionRecord()
                    .setProcessInstanceKey(12345L)
                    .setProcessDefinitionKey(6L)
                    .setTenantId("tenant_1")
                    .setElementId("element_1")
                    .setStorageOrdinal(3),
        """
      {
        "tenantId": "tenant_1",
        "elementId": "element_1",
        "processInstanceKey": 12345,
        "processDefinitionKey": 6,
        "storageOrdinal": 3
      }
      """
      },
      ////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty RuntimeInstructionRecord ///////////////////////////
      ////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty RuntimeInstructionRecord",
        (Supplier<RuntimeInstructionRecord>) RuntimeInstructionRecord::new,
        """
      {
        "tenantId": "",
        "elementId": "",
        "processInstanceKey": -1,
        "processDefinitionKey": -1,
        "storageOrdinal": 0
      }
      """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// HistoryDeletionRecord //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "HistoryDeletionRecord",
        (Supplier<HistoryDeletionRecord>)
            () ->
                new HistoryDeletionRecord()
                    .setResourceKey(1L)
                    .setResourceType(HistoryDeletionType.PROCESS_INSTANCE)
                    .setResourceStorageOrdinal(7)
                    .setProcessId("processId")
                    .setTenantId("tenantId")
                    .setDecisionDefinitionId("decisionDefinitionId"),
        """
      {
        "resourceKey": 1,
        "resourceType": "PROCESS_INSTANCE",
        "resourceStorageOrdinal": 7,
        "processId": "processId",
        "tenantId": "tenantId",
        "decisionDefinitionId": "decisionDefinitionId"
      }
      """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////////// Empty HistoryDeletionRecord ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty HistoryDeletionRecord",
        (Supplier<HistoryDeletionRecord>)
            () ->
                new HistoryDeletionRecord()
                    .setResourceKey(1L)
                    .setResourceType(HistoryDeletionType.PROCESS_INSTANCE),
        """
      {
        "resourceKey": 1,
        "resourceType": "PROCESS_INSTANCE",
        "resourceStorageOrdinal": 0,
        "processId": "",
        "tenantId": "<default>",
        "decisionDefinitionId": ""
      }
      """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// ConditionalSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ConditionalSubscriptionRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ConditionalSubscriptionRecord()
                    .setTenantId("tenant-1")
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(456L)
                    .setBpmnProcessId(BufferUtil.wrapString("process-1"))
                    .setScopeKey(789L)
                    .setElementInstanceKey(111L)
                    .setCatchEventId(BufferUtil.wrapString("catchEvent"))
                    .setCondition(BufferUtil.wrapString("=x > 5"))
                    .setVariableNames(List.of("x", "y"))
                    .setVariableEvents(List.of("CREATED", "UPDATED"))
                    .setInterrupting(true)
                    .setRootProcessInstanceKey(999L)
                    .setStorageOrdinal(7)
                    .setElementType(BpmnElementType.INTERMEDIATE_CATCH_EVENT),
        """
                {
                  "tenantId":"tenant-1",
                  "scopeKey":789,
                  "condition":"=x > 5",
                  "interrupting":true,
                  "processInstanceKey":123,
                  "elementInstanceKey":111,
                  "catchEventId":"catchEvent",
                  "variableNames":["x","y"],
                  "variableEvents":["CREATED","UPDATED"],
                  "bpmnProcessId":"process-1",
                  "processDefinitionKey":456,
                  "rootProcessInstanceKey":999,
                  "storageOrdinal":7,
                  "elementType":"INTERMEDIATE_CATCH_EVENT"
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty ConditionalSubscriptionRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ConditionalSubscriptionRecord",
        (Supplier<UnifiedRecordValue>) ConditionalSubscriptionRecord::new,
        """
                {
                  "tenantId":"<default>",
                  "scopeKey":-1,
                  "condition":"",
                  "interrupting":true,
                  "processInstanceKey":-1,
                  "elementInstanceKey":-1,
                  "catchEventId":"",
                  "variableNames":[],
                  "variableEvents":[],
                  "bpmnProcessId":"",
                  "processDefinitionKey":-1,
                  "rootProcessInstanceKey":-1,
                  "storageOrdinal":0,
                  "elementType":"UNSPECIFIED"
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// ConditionalEvaluationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ConditionalEvaluationRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new ConditionalEvaluationRecord()
                    .setTenantId("tenant-1")
                    .setProcessDefinitionKey(456L)
                    .setVariables(VARIABLES_MSGPACK)
                    .addStartedProcessInstance(123L, 789L, 1234)
                    .addStartedProcessInstance(456L, 999L, 1234),
        """
                {
                  "processDefinitionKey": 456,
                  "startedProcessInstances": [
                    {
                      "processDefinitionKey": 123,
                      "processInstanceKey": 789,
                      "storageOrdinal": 1234
                    },
                    {
                      "processDefinitionKey": 456,
                      "processInstanceKey": 999,
                      "storageOrdinal": 1234
                    }
                  ],
                  "tenantId": "tenant-1",
                  "variables": {
                    "foo": "bar"
                  }
                }
                """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// ConditionalEvaluationRecord with default storage ordinal
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ConditionalEvaluationRecord with default storage ordinal",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record =
                  new ConditionalEvaluationRecord()
                      .setTenantId("tenant-1")
                      .setProcessDefinitionKey(456L);
              record
                  .startedProcessInstances()
                  .add()
                  .setProcessDefinitionKey(123L)
                  .setProcessInstanceKey(789L);
              return record;
            },
        """
                {
                  "processDefinitionKey": 456,
                  "startedProcessInstances": [
                    {
                      "processDefinitionKey": 123,
                      "processInstanceKey": 789,
                      "storageOrdinal": 0
                    }
                  ],
                  "tenantId": "tenant-1",
                  "variables": {}
                }
                """
      },

      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// Empty ConditionalEvaluationRecord
      /////////////////////////////////////////////////////////////////////////////////////////////
      // /////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty ConditionalEvaluationRecord",
        (Supplier<UnifiedRecordValue>) ConditionalEvaluationRecord::new,
        """
                {
                  "processDefinitionKey": -1,
                  "startedProcessInstances": [],
                  "tenantId": "<default>",
                  "variables": {}
                }
                """
      },
      //////////////////////////////////// JobMetricsBatchRecord /////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "JobMetricsBatchRecord",
        (Supplier<JobMetricsBatchRecord>)
            () ->
                new JobMetricsBatchRecord()
                    .setBatchStartTime(1000L)
                    .setBatchEndTime(2000L)
                    .setRecordSizeLimitExceeded(false)
                    .setEncodedStrings(List.of("jobType1", "tenant1", "worker1"))
                    .setJobMetrics(
                        List.of(
                            new JobMetrics()
                                .setJobTypeIndex(0)
                                .setTenantIdIndex(1)
                                .setWorkerNameIndex(2)
                                .setStatusMetrics(
                                    List.of(
                                        new StatusMetrics().setCount(1).setLastUpdatedAt(1000))))),
        """
      {
        "jobMetrics": [
          {
            "jobTypeIndex": 0,
            "tenantIdIndex": 1,
            "workerNameIndex": 2,
            "statusMetrics": [
              {
                "count": 1,
                "lastUpdatedAt": 1000,
                "empty": false,
                "encodedLength": 25
              }
            ],
            "empty": false,
            "encodedLength": 87
          }
        ],
        "recordSizeLimitExceeded": false,
        "batchStartTime": 1000,
        "batchEndTime": 2000,
        "encodedStrings": [
          "jobType1",
          "tenant1",
          "worker1"
        ]
      }
      """
      },
      {
        "Empty JobMetricsBatchRecord",
        (Supplier<JobMetricsBatchRecord>) JobMetricsBatchRecord::new,
        """
      {
        "batchStartTime": -1,
        "batchEndTime": -1,
        "recordSizeLimitExceeded": false,
        "encodedStrings": [],
        "jobMetrics": []
      }
      """
      },
      //////////////////////////////////// GlobalListenerBatchRecord /////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "GlobalListenerBatchRecord command",
        (Supplier<GlobalListenerBatchRecord>)
            () ->
                new GlobalListenerBatchRecord()
                    .addListener(
                        new GlobalListenerRecord()
                            .setId("listener1")
                            .setType("global1")
                            .setEventTypes(List.of("creating", "assigning"))
                            .setRetries(5))
                    .addListener(
                        new GlobalListenerRecord()
                            .setId("listener2")
                            .setType("global2")
                            .setEventTypes(List.of("all"))
                            .setRetries(3)
                            .setAfterNonGlobal(true)
                            .setPriority(10)),
        """
      {
        "globalListenerBatchKey": -1,
        "listeners": [
          {
            "globalListenerKey": -1,
            "id": "listener1",
            "type": "global1",
            "retries": 5,
            "eventTypes": ["creating", "assigning"],
            "afterNonGlobal": false,
            "priority": 50,
            "source": "CONFIGURATION",
            "listenerType": "USER_TASK",
            "configKey": -1
          },
          {
            "globalListenerKey": -1,
            "id": "listener2",
            "type": "global2",
            "retries": 3,
            "eventTypes": ["all"],
            "afterNonGlobal": true,
            "priority": 10,
            "source": "CONFIGURATION",
            "listenerType": "USER_TASK",
            "configKey": -1
          }
         ],
        "createdListenerKeys": [
        ],
        "updatedListenerKeys": [
        ],
        "deletedListenerKeys": [
        ]
      }
      """
      },
      {
        "Distributed GlobalListenerBatchRecord command",
        (Supplier<GlobalListenerBatchRecord>)
            () -> {
              final var existingListener1 =
                  new GlobalListenerRecord()
                      .setGlobalListenerKey(123L)
                      .setId("listener1")
                      .setType("global1")
                      .setEventTypes(List.of("creating", "assigning"))
                      .setRetries(5);
              final var existingListener2 =
                  new GlobalListenerRecord()
                      .setGlobalListenerKey(124L)
                      .setId("listener2")
                      .setType("global2")
                      .setEventTypes(List.of("creating", "assigning"))
                      .setRetries(5);
              final var newListener =
                  new GlobalListenerRecord()
                      .setGlobalListenerKey(125L)
                      .setId("listener3")
                      .setType("global3")
                      .setEventTypes(List.of("all"))
                      .setRetries(3)
                      .setAfterNonGlobal(true)
                      .setPriority(10);
              return new GlobalListenerBatchRecord()
                  .setGlobalListenerBatchKey(1)
                  .addListener(existingListener1)
                  .addListener(newListener)
                  .addListener(existingListener2)
                  .addCreatedListener(newListener)
                  .addUpdatedListener(existingListener1)
                  .addDeletedListener(existingListener2);
            },
        """
      {
        "globalListenerBatchKey": 1,
        "listeners": [
          {
            "globalListenerKey": 123,
            "id": "listener1",
            "type": "global1",
            "retries": 5,
            "eventTypes": ["creating", "assigning"],
            "afterNonGlobal": false,
            "priority": 50,
            "source": "CONFIGURATION",
            "listenerType": "USER_TASK",
            "configKey": -1
          },
          {
            "globalListenerKey": 125,
            "id": "listener3",
            "type": "global3",
            "retries": 3,
            "eventTypes": ["all"],
            "afterNonGlobal": true,
            "priority": 10,
            "source": "CONFIGURATION",
            "listenerType": "USER_TASK",
            "configKey": -1
          },
          {
            "globalListenerKey": 124,
            "id": "listener2",
            "type": "global2",
            "retries": 5,
            "eventTypes": ["creating", "assigning"],
            "afterNonGlobal": false,
            "priority": 50,
            "source": "CONFIGURATION",
            "listenerType": "USER_TASK",
            "configKey": -1
          }
        ],
        "createdListenerKeys": [
          125
        ],
        "updatedListenerKeys": [
          123
        ],
        "deletedListenerKeys": [
          124
        ]
      }
      """
      },
      {
        "Empty GlobalListenerBatchRecord",
        (Supplier<GlobalListenerBatchRecord>) GlobalListenerBatchRecord::new,
        """
      {
        "globalListenerBatchKey": -1,
        "listeners": [],
        "createdListenerKeys": [],
        "updatedListenerKeys": [],
        "deletedListenerKeys": []
      }
      """
      },
      //////////////////////////////////// GlobalListenerRecord ///////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "GlobalListenerRecord",
        (Supplier<GlobalListenerRecord>)
            () ->
                new GlobalListenerRecord()
                    .setGlobalListenerKey(123L)
                    .setId("my-listener")
                    .setType("global1")
                    .setEventTypes(List.of("creating", "assigning"))
                    .setRetries(5)
                    .setAfterNonGlobal(true)
                    .setPriority(10)
                    .setSource(GlobalListenerSource.API)
                    .setConfigKey(124L),
        """
    {
      "globalListenerKey": 123,
      "id": "my-listener",
      "type": "global1",
      "retries": 5,
      "eventTypes": ["creating", "assigning"],
      "afterNonGlobal": true,
      "priority": 10,
      "source": "API",
      "listenerType": "USER_TASK",
      "configKey": 124
    }
    """
      },
      {
        "Empty GlobalListenerRecord",
        (Supplier<GlobalListenerRecord>) GlobalListenerRecord::new,
        """
    {
      "globalListenerKey": -1,
      "id": "",
      "type": "",
      "retries": 3,
      "eventTypes": [],
      "afterNonGlobal": false,
      "priority": 50,
      "source": "CONFIGURATION",
      "listenerType": "USER_TASK",
      "configKey": -1
    }
    """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// ResourceReexportRecord /////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ResourceReexportRecord",
        (Supplier<ResourceReexportRecord>)
            () -> new ResourceReexportRecord().setResourceKey(123L).setTenantId("tenant-1"),
        """
        {
          "resourceKey": 123,
          "tenantId": "tenant-1"
        }
        """
      },
      {
        "Empty ResourceReexportRecord",
        (Supplier<ResourceReexportRecord>) ResourceReexportRecord::new,
        """
        {
          "resourceKey": -1,
          "tenantId": ""
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// ProbeRecord /////////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProbeRecord",
        (Supplier<ProbeRecord>)
            () ->
                new ProbeRecord()
                    .setProbeId("validate-configuration/io.camunda:aws-credential:1")
                    .setTenantId("tenant-1")
                    .setInputExpression("={accessKey: camunda.secrets.awsKey}")
                    .setInput(VARIABLES_MSGPACK)
                    .addSecretReference("default", "awsKey", "/accessKey")
                    .setRequestTimeout(5000L)
                    .setDeadline(123L)
                    .setWorker("connectors")
                    .setOutcome(ProbeOutcome.ERROR)
                    .setData(VARIABLES_MSGPACK)
                    .setMessage("AWS is unreachable.")
                    .setEndReason(ProbeEndReason.WORKER_DID_NOT_ANSWER),
        """
        {
          "probeId": "validate-configuration/io.camunda:aws-credential:1",
          "tenantId": "tenant-1",
          "inputExpression": "={accessKey: camunda.secrets.awsKey}",
          "input": {"foo": "bar"},
          "secretReferences": [
            {"storeId": "default", "secretReference": "awsKey", "path": "/accessKey"}
          ],
          "requestTimeout": 5000,
          "deadline": 123,
          "worker": "connectors",
          "outcome": "ERROR",
          "data": {"foo": "bar"},
          "message": "AWS is unreachable.",
          "endReason": "WORKER_DID_NOT_ANSWER"
        }
        """
      },
      {
        "Empty ProbeRecord",
        (Supplier<ProbeRecord>) ProbeRecord::new,
        """
        {
          "probeId": "",
          "tenantId": "<default>",
          "inputExpression": "",
          "input": {},
          "secretReferences": [],
          "requestTimeout": 0,
          "deadline": -1,
          "worker": "",
          "outcome": "UNSPECIFIED",
          "data": {},
          "message": "",
          "endReason": "UNSPECIFIED"
        }
        """
      },
      {
        "ProbeRecord with reset data",
        (Supplier<ProbeRecord>)
            () ->
                new ProbeRecord()
                    .setProbeId("validate-configuration/io.camunda:slack:1")
                    .setWorker("connectors")
                    .setOutcome(ProbeOutcome.OK)
                    .setData(VARIABLES_MSGPACK)
                    .resetData(),
        """
        {
          "probeId": "validate-configuration/io.camunda:slack:1",
          "tenantId": "<default>",
          "inputExpression": "",
          "input": {},
          "secretReferences": [],
          "requestTimeout": 0,
          "deadline": -1,
          "worker": "connectors",
          "outcome": "OK",
          "data": {},
          "message": "",
          "endReason": "UNSPECIFIED"
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////// StorageOrdinalManagementRecord ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "StorageOrdinalManagementRecord",
        (Supplier<StorageOrdinalManagementRecord>)
            () ->
                new StorageOrdinalManagementRecord()
                    .setStorageOrdinal(11)
                    .setCreatedAt(1000L)
                    .setStatus(StorageOrdinalStatus.CLOSED)
                    .setTransitionedAt(2000L)
                    .setIssuedByStrategy("fixed")
                    .setIssuedByStrategyScope("global")
                    .setReplacedStorageOrdinal(10)
                    .setClosedByStrategy("fixed"),
        """
        {
          "storageOrdinal": 11,
          "createdAt": 1000,
          "status": "CLOSED",
          "transitionedAt": 2000,
          "issuedByStrategy": "fixed",
          "issuedByStrategyScope": "global",
          "replacedStorageOrdinal": 10,
          "closedByStrategy": "fixed"
        }
        """
      },
      {
        "Empty StorageOrdinalManagementRecord",
        (Supplier<StorageOrdinalManagementRecord>) StorageOrdinalManagementRecord::new,
        """
        {
          "storageOrdinal": 0,
          "createdAt": -1,
          "status": "PENDING",
          "transitionedAt": -1,
          "issuedByStrategy": "",
          "issuedByStrategyScope": "",
          "replacedStorageOrdinal": -1,
          "closedByStrategy": ""
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      /////////////////////////////// StorageOrdinalPartitionRecord ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "StorageOrdinalPartitionRecord",
        (Supplier<StorageOrdinalPartitionRecord>)
            () ->
                new StorageOrdinalPartitionRecord()
                    .setStorageOrdinal(11)
                    .setPartitionId(3)
                    .setStatus(StorageOrdinalStatus.CLOSED)
                    .setTransitionedAt(2000L)
                    .setIssuedByStrategyScope("global")
                    .setReplacedStorageOrdinal(5),
        """
        {
          "storageOrdinal": 11,
          "partitionId": 3,
          "status": "CLOSED",
          "transitionedAt": 2000,
          "issuedByStrategyScope": "global",
          "replacedStorageOrdinal": 5
        }
        """
      },
      {
        "Empty StorageOrdinalPartitionRecord",
        (Supplier<StorageOrdinalPartitionRecord>) StorageOrdinalPartitionRecord::new,
        """
        {
          "storageOrdinal": 0,
          "partitionId": -1,
          "status": "PENDING",
          "transitionedAt": -1,
          "issuedByStrategyScope": "",
          "replacedStorageOrdinal": -1
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////////// ProbeBatchRecord //////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProbeBatchRecord",
        (Supplier<ProbeBatchRecord>)
            () ->
                new ProbeBatchRecord()
                    .setProbeIds(
                        List.of(
                            "validate-configuration/io.camunda:aws-credential:1",
                            "validate-configuration/io.camunda:slack:1"))
                    .setWorker("connectors")
                    .setMaxProbesToActivate(4)
                    .setTenantIds(List.of("tenant-1"))
                    .setTenantFilter(TenantFilter.ASSIGNED)
                    .setTruncated(true)
                    .addProbe(
                        2251799813685464L,
                        new ProbeRecord()
                            .setProbeId("validate-configuration/io.camunda:aws-credential:1")
                            .setTenantId("tenant-1")
                            .setInput(VARIABLES_MSGPACK)
                            .addSecretReference("default", "awsKey", "/accessKey")
                            .setDeadline(1000L)
                            .setWorker("connectors")),
        """
        {
          "probeIds": [
            "validate-configuration/io.camunda:aws-credential:1",
            "validate-configuration/io.camunda:slack:1"
          ],
          "worker": "connectors",
          "maxProbesToActivate": 4,
          "probeKeys": [2251799813685464],
          "probes": [
            {
              "probeId": "validate-configuration/io.camunda:aws-credential:1",
              "tenantId": "tenant-1",
              "inputExpression": "",
              "input": {"foo": "bar"},
              "secretReferences": [
                {"storeId": "default", "secretReference": "awsKey", "path": "/accessKey"}
              ],
              "requestTimeout": 0,
              "deadline": 1000,
              "worker": "connectors",
              "outcome": "UNSPECIFIED",
              "data": {},
              "message": "",
              "endReason": "UNSPECIFIED"
            }
          ],
          "truncated": true,
          "tenantIds": ["tenant-1"],
          "tenantFilter": "ASSIGNED"
        }
        """
      },
      {
        "Empty ProbeBatchRecord",
        (Supplier<ProbeBatchRecord>) ProbeBatchRecord::new,
        """
        {
          "probeIds": [],
          "worker": "",
          "maxProbesToActivate": -1,
          "probeKeys": [],
          "probes": [],
          "truncated": false,
          "tenantIds": [],
          "tenantFilter": "PROVIDED"
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////// ProcessDefinitionRestoreRecord
      // ///////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessDefinitionRestoreRecord",
        (Supplier<ProcessDefinitionRestoreRecord>)
            () ->
                new ProcessDefinitionRestoreRecord()
                    .setProcessDefinitionKey(123L)
                    .setTenantId("tenant-1")
                    .setRestoredCount(7),
        """
        {
          "processDefinitionKey": 123,
          "tenantId": "tenant-1",
          "restoredCount": 7
        }
        """
      },
      {
        "Empty ProcessDefinitionRestoreRecord",
        (Supplier<ProcessDefinitionRestoreRecord>) ProcessDefinitionRestoreRecord::new,
        """
        {
          "processDefinitionKey": -1,
          "tenantId": "",
          "restoredCount": 0
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// PolicyUpdateRecord ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "PolicyUpdateRecord",
        (Supplier<PolicyUpdateRecord>)
            () ->
                new PolicyUpdateRecord()
                    .setPolicyId("policy-1")
                    .setPolicyVersion(3)
                    .setBasePolicyVersion(2)
                    .setSeqNo(42)
                    .setUpdateId("update-1")
                    .setChunkIndex(1)
                    .setChunkCount(2)
                    .setTenants(
                        List.of(new TenantRecord().setTenantId("tenant-1").setName("Tenant 1")))
                    .setRoles(List.of(new RoleRecord().setRoleId("role-1").setName("Role 1")))
                    .setGroups(List.of(new GroupRecord().setGroupId("group-1").setName("Group 1")))
                    .setMappingRules(
                        List.of(
                            new MappingRuleRecord()
                                .setMappingRuleId("rule-1")
                                .setName("Rule 1")
                                .setClaimName("department")
                                .setClaimValue("sales")))
                    .setMemberships(
                        List.of(
                            new PolicyMembershipEntry()
                                .setTargetType(PolicyUpdateEntityType.ROLE)
                                .setTargetId("role-1")
                                .setMemberType(EntityType.USER)
                                .setMemberId("user-1")))
                    .setAuthorizations(
                        List.of(
                            new AuthorizationRecord()
                                .setOwnerType(AuthorizationOwnerType.ROLE)
                                .setOwnerId("role-1")
                                .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
                                .setResourceMatcher(AuthorizationResourceMatcher.ID)
                                .setResourceId("process-1")
                                .setPermissionTypes(
                                    Set.of(PermissionType.READ_PROCESS_DEFINITION))))
                    .setDeletes(
                        List.of(
                            new PolicyDeleteEntry()
                                .setEntityType(PolicyUpdateEntityType.GROUP)
                                .setId("group-2")))
                    .setMembershipDeletes(
                        List.of(
                            new PolicyMembershipEntry()
                                .setTargetType(PolicyUpdateEntityType.GROUP)
                                .setTargetId("group-1")
                                .setMemberType(EntityType.USER)
                                .setMemberId("user-2")))
                    .setAuthorizationDeletes(
                        List.of(
                            new PolicyAuthorizationDeleteEntry()
                                .setOwnerType(AuthorizationOwnerType.USER)
                                .setOwnerId("user-2")
                                .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
                                .setResourceMatcher(AuthorizationResourceMatcher.ANY)
                                .setResourceId("*")))
                    .setErrorMessage("failed"),
        """
        {
          "policyId": "policy-1",
          "policyVersion": 3,
          "basePolicyVersion": 2,
          "seqNo": 42,
          "updateId": "update-1",
          "chunkIndex": 1,
          "chunkCount": 2,
          "tenants": [
            {
              "tenantKey": -1,
              "tenantId": "tenant-1",
              "name": "Tenant 1",
              "description": "",
              "entityId": "",
              "entityType": "UNSPECIFIED"
            }
          ],
          "roles": [
            {
              "roleKey": -1,
              "roleId": "role-1",
              "name": "Role 1",
              "description": "",
              "entityId": "",
              "entityType": "UNSPECIFIED"
            }
          ],
          "groups": [
            {
              "groupKey": -1,
              "groupId": "group-1",
              "name": "Group 1",
              "description": "",
              "entityId": "",
              "entityType": "UNSPECIFIED"
            }
          ],
          "mappingRules": [
            {
              "mappingRuleKey": -1,
              "mappingRuleId": "rule-1",
              "name": "Rule 1",
              "claimName": "department",
              "claimValue": "sales"
            }
          ],
          "memberships": [
            {
              "targetType": "ROLE",
              "targetId": "role-1",
              "memberType": "USER",
              "memberId": "user-1"
            }
          ],
          "authorizations": [
            {
              "authorizationKey": -1,
              "ownerId": "role-1",
              "ownerType": "ROLE",
              "resourceType": "PROCESS_DEFINITION",
              "resourceMatcher": "ID",
              "resourceId": "process-1",
              "resourcePropertyName": "",
              "permissionTypes": ["READ_PROCESS_DEFINITION"]
            }
          ],
          "deletes": [
            {
              "entityType": "GROUP",
              "id": "group-2"
            }
          ],
          "membershipDeletes": [
            {
              "targetType": "GROUP",
              "targetId": "group-1",
              "memberType": "USER",
              "memberId": "user-2"
            }
          ],
          "authorizationDeletes": [
            {
              "ownerType": "USER",
              "ownerId": "user-2",
              "resourceType": "PROCESS_DEFINITION",
              "resourceMatcher": "ANY",
              "resourceId": "*",
              "resourcePropertyName": ""
            }
          ],
          "errorMessage": "failed"
        }
        """
      },
      {
        "Empty PolicyUpdateRecord",
        (Supplier<PolicyUpdateRecord>) PolicyUpdateRecord::new,
        """
        {
          "policyId": "",
          "policyVersion": 0,
          "basePolicyVersion": 0,
          "seqNo": 0,
          "updateId": "",
          "chunkIndex": -1,
          "chunkCount": -1,
          "tenants": [],
          "roles": [],
          "groups": [],
          "mappingRules": [],
          "memberships": [],
          "authorizations": [],
          "deletes": [],
          "membershipDeletes": [],
          "authorizationDeletes": [],
          "errorMessage": ""
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ///////////////////////////// ProcessDefinitionSuspensionRecord /////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessDefinitionSuspensionRecord",
        (Supplier<ProcessDefinitionSuspensionRecord>)
            () ->
                new ProcessDefinitionSuspensionRecord()
                    .setProcessDefinitionKey(1L)
                    .setBpmnProcessId("process-1")
                    .setVersion(3)
                    .setTenantId("tenant-1")
                    .setIncludeProcessInstances(true)
                    .addResolvedVersion(
                        new ProcessDefinitionSuspensionResolvedVersion()
                            .setProcessDefinitionKey(1L)
                            .setVersion(3)
                            .setOutcome(ProcessDefinitionSuspensionOutcome.SUSPENDED))
                    .addResolvedVersion(
                        new ProcessDefinitionSuspensionResolvedVersion()
                            .setProcessDefinitionKey(2L)
                            .setVersion(2)
                            .setOutcome(ProcessDefinitionSuspensionOutcome.ALREADY_SUSPENDED))
                    .setBatchOperationKey(99L),
        """
        {
          "processDefinitionKey": 1,
          "bpmnProcessId": "process-1",
          "version": 3,
          "tenantId": "tenant-1",
          "includeProcessInstances": true,
          "resolvedVersions": [
            {
              "processDefinitionKey": 1,
              "version": 3,
              "outcome": "SUSPENDED"
            },
            {
              "processDefinitionKey": 2,
              "version": 2,
              "outcome": "ALREADY_SUSPENDED"
            }
          ],
          "batchOperationKey": 99
        }
        """
      },
      {
        "Empty ProcessDefinitionSuspensionRecord",
        (Supplier<ProcessDefinitionSuspensionRecord>) ProcessDefinitionSuspensionRecord::new,
        """
        {
          "processDefinitionKey": -1,
          "bpmnProcessId": "",
          "version": -1,
          "tenantId": "<default>",
          "includeProcessInstances": false,
          "resolvedVersions": [],
          "batchOperationKey": -1
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////////////// CaseRecord ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "CaseRecord",
        (Supplier<CaseRecord>)
            () ->
                new CaseRecord()
                    .setCaseKey(124L)
                    .setState(CaseLifecycleState.ACTIVE)
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(456L)
                    .setBpmnProcessId("order-process")
                    .setTenantId("tenant-1")
                    .setBusinessId("order-42")
                    .setTitle("Order #42 for ACME")
                    .setStorageOrdinal(1001),
        """
        {
          "caseKey": 124,
          "state": "ACTIVE",
          "processInstanceKey": 123,
          "processDefinitionKey": 456,
          "bpmnProcessId": "order-process",
          "tenantId": "tenant-1",
          "businessId": "order-42",
          "title": "Order #42 for ACME",
          "storageOrdinal": 1001
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// CaseStageRecord ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "CaseStageRecord",
        (Supplier<CaseStageRecord>)
            () ->
                new CaseStageRecord()
                    .setCaseKey(124L)
                    .setElementId("review")
                    .setName("Review")
                    .setState(CaseStageState.ACTIVE)
                    .setStart(true)
                    .setAlternative(false)
                    .setNextStageIds(List.of("ship", "archive"))
                    .setProcessInstanceKey(123L)
                    .setProcessDefinitionKey(456L)
                    .setBpmnProcessId("order-process")
                    .setTenantId("tenant-1")
                    .setStorageOrdinal(1001),
        """
        {
          "caseKey": 124,
          "elementId": "review",
          "name": "Review",
          "state": "ACTIVE",
          "start": true,
          "alternative": false,
          "nextStageIds": ["ship", "archive"],
          "processInstanceKey": 123,
          "processDefinitionKey": 456,
          "bpmnProcessId": "order-process",
          "tenantId": "tenant-1",
          "storageOrdinal": 1001
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////////// ResourceRecord //////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ResourceRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new ResourceRecord();
              record
                  .setResourceId("my-resource")
                  .setResourceName("my-resource.jpg")
                  .setResourceKey(123L)
                  .setVersion(1)
                  .setVersionTag("v1.0")
                  .setDeploymentKey(456L)
                  .setTenantId("<default>")
                  .setChecksum(wrapString("checksum"))
                  .setResource(wrapArray("content".getBytes(StandardCharsets.UTF_8)));
              return record;
            },
        """
        {
          "resourceProp": "content",
          "resourceId": "my-resource",
          "resourceKey": 123,
          "tenantId": "<default>",
          "deploymentKey": 456,
          "versionTag": "v1.0",
          "checksum": "Y2hlY2tzdW0=",
          "resourceName": "my-resource.jpg",
          "duplicate": false,
          "version": 1
        }
        """
      },
      {
        "Empty ResourceRecord",
        (Supplier<UnifiedRecordValue>) ResourceRecord::new,
        """
        {
          "resourceProp": "",
          "resourceId": "",
          "resourceKey": -1,
          "tenantId": "<default>",
          "deploymentKey": -1,
          "versionTag": "",
          "checksum": "",
          "resourceName": "",
          "duplicate": false,
          "version": -1
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// AgentDefinitionRecord ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AgentDefinitionRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new AgentDefinitionRecord()
                    .setAgentDefinitionKey(2251799813685251L)
                    .setAgentType(AgentDefinitionType.AI_AGENT_TASK)
                    .setName("Invoice Data Extraction")
                    .setElementId("invoice-data-extraction-agent")
                    .setBpmnProcessId("invoice-handling-process")
                    .setProcessDefinitionKey(2251799813685100L)
                    .setProcessDefinitionVersion(3)
                    .setProcessDefinitionVersionTag("v1.0")
                    .setTenantId("<default>"),
        """
        {
          "agentDefinitionKey": 2251799813685251,
          "agentType": "AI_AGENT_TASK",
          "name": "Invoice Data Extraction",
          "elementId": "invoice-data-extraction-agent",
          "bpmnProcessId": "invoice-handling-process",
          "processDefinitionKey": 2251799813685100,
          "processDefinitionVersion": 3,
          "processDefinitionVersionTag": "v1.0",
          "tenantId": "<default>"
        }
        """
      },
      {
        "Empty AgentDefinitionRecord",
        (Supplier<UnifiedRecordValue>) AgentDefinitionRecord::new,
        """
        {
          "agentDefinitionKey": -1,
          "agentType": "UNSPECIFIED",
          "name": "",
          "elementId": "",
          "bpmnProcessId": "",
          "processDefinitionKey": -1,
          "processDefinitionVersion": -1,
          "processDefinitionVersionTag": "",
          "tenantId": "<default>"
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// AgentInstanceRecord //////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AgentInstanceRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final AgentInstanceRecord record =
                  new AgentInstanceRecord()
                      .setAgentInstanceKey(2251799813685251L)
                      .setElementInstanceKey(2251799813685249L)
                      .setElementInstanceKeys(List.of(2251799813685248L, 2251799813685249L))
                      .setElementId("invoice-data-extraction-agent")
                      .setProcessInstanceKey(2251799813685248L)
                      .setRootProcessInstanceKey(2251799813685248L)
                      .setBpmnProcessId("invoice-handling-process")
                      .setProcessDefinitionKey(2251799813685100L)
                      .setProcessDefinitionVersion(3)
                      .setAgentDefinitionKey(2251799813685077L)
                      .setProcessDefinitionVersionTag("v1.2")
                      .setTenantId("<default>")
                      .setStatus(AgentInstanceStatus.TOOL_CALLING)
                      .setTools(
                          List.of(
                              new AgentInstanceTool()
                                  .setName("extract_line_items")
                                  .setElementId("extract-line-items-task"),
                              new AgentInstanceTool()
                                  .setName("MCP_ocr___scan_document")
                                  .setElementId("MCP_ocr")))
                      .setChangedAttributes(List.of("status", "metrics"))
                      .setStorageOrdinal(11);
              record
                  .getDefinition()
                  .setModel("gpt-4o")
                  .setProvider("openai")
                  .setSystemPrompt(
                      List.of(
                          new AgentHistoryMessageContent()
                              .setContentType(AgentHistoryContentType.TEXT)
                              .setText(
                                  "Extract vendor, amount, date, and line items from the invoice.")));
              record.getLimits().setMaxTokens(8000L).setMaxModelCalls(10).setMaxToolCalls(20);
              record
                  .getMetrics()
                  .setInputTokens(512L)
                  .setOutputTokens(148L)
                  .setModelCalls(1)
                  .setToolCalls(1);
              return record;
            },
        """
        {
          "agentInstanceKey": 2251799813685251,
          "elementInstanceKey": 2251799813685249,
          "elementInstanceKeys": [2251799813685248, 2251799813685249],
          "elementId": "invoice-data-extraction-agent",
          "processInstanceKey": 2251799813685248,
          "rootProcessInstanceKey": 2251799813685248,
          "bpmnProcessId": "invoice-handling-process",
          "processDefinitionKey": 2251799813685100,
          "processDefinitionVersion": 3,
          "agentDefinitionKey": 2251799813685077,
          "processDefinitionVersionTag": "v1.2",
          "tenantId": "<default>",
          "status": "TOOL_CALLING",
          "definition": {
            "model": "gpt-4o",
            "provider": "openai",
            "systemPrompt": [
              {
                "contentType": "TEXT",
                "text": "Extract vendor, amount, date, and line items from the invoice.",
                "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
                "object": null
              }
            ]
          },
          "limits": { "maxTokens": 8000, "maxModelCalls": 10, "maxToolCalls": 20 },
          "metrics": { "inputTokens": 512, "outputTokens": 148, "reasoningTokenCount": 0, "cacheCreationTokenCount": 0, "cacheReadTokenCount": 0, "modelCalls": 1, "toolCalls": 1 },
          "tools": [
            { "name": "extract_line_items", "description": "", "elementId": "extract-line-items-task" },
            { "name": "MCP_ocr___scan_document", "description": "", "elementId": "MCP_ocr" }
          ],
          "changedAttributes": ["status", "metrics"],
          "jobKey": -1,
          "jobLeaseToken": "",
          "history": [],
          "storageOrdinal": 11
        }
        """
      },
      {
        "Empty AgentInstanceRecord",
        (Supplier<UnifiedRecordValue>) AgentInstanceRecord::new,
        """
        {
          "agentInstanceKey": -1,
          "elementInstanceKey": -1,
          "elementInstanceKeys": [],
          "elementId": "",
          "processInstanceKey": -1,
          "rootProcessInstanceKey": -1,
          "bpmnProcessId": "",
          "processDefinitionKey": -1,
          "processDefinitionVersion": -1,
          "agentDefinitionKey": -1,
          "processDefinitionVersionTag": "",
          "tenantId": "<default>",
          "status": "UNSPECIFIED",
          "definition": { "model": "", "provider": "", "systemPrompt": [] },
          "limits": { "maxTokens": -1, "maxModelCalls": -1, "maxToolCalls": -1 },
          "metrics": { "inputTokens": 0, "outputTokens": 0, "reasoningTokenCount": 0, "cacheCreationTokenCount": 0, "cacheReadTokenCount": 0, "modelCalls": 0, "toolCalls": 0 },
          "tools": [],
          "changedAttributes": [],
          "jobKey": -1,
          "jobLeaseToken": "",
          "history": [],
          "storageOrdinal": 0
        }
        """
      },
      {
        "AgentInstanceRecord with embedded history batch",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var item =
                  new AgentHistoryRecord()
                      .setHistoryItemId("item-config-1")
                      .setRole(AgentHistoryRole.ASSISTANT)
                      .setModel("gpt-4o")
                      .setProvider("openai")
                      .setProducedAt(1717199999000L)
                      .setDuplicate(true);
              item.addSystemPrompt(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.TEXT)
                      .setText("You are an invoice extraction assistant."));
              item.setTools(List.of(new AgentInstanceTool().setName("extract_line_items")));
              item.getLimits().setMaxTokens(8000L).setMaxModelCalls(10).setMaxToolCalls(20);
              item.getMetrics()
                  .setInputTokens(512L)
                  .setOutputTokens(148L)
                  .setReasoningTokenCount(64L)
                  .setCacheCreationTokenCount(32L)
                  .setCacheReadTokenCount(16L)
                  .setDurationMs(1200L);

              final AgentInstanceRecord record =
                  new AgentInstanceRecord()
                      .setJobKey(2251799813685252L)
                      .setJobLeaseToken("job-lease-abc123")
                      .setHistory(List.of(item));
              return record;
            },
        """
        {
          "agentInstanceKey": -1,
          "elementInstanceKey": -1,
          "elementInstanceKeys": [],
          "elementId": "",
          "processInstanceKey": -1,
          "rootProcessInstanceKey": -1,
          "bpmnProcessId": "",
          "processDefinitionKey": -1,
          "processDefinitionVersion": -1,
          "agentDefinitionKey": -1,
          "processDefinitionVersionTag": "",
          "tenantId": "<default>",
          "status": "UNSPECIFIED",
          "definition": { "model": "", "provider": "", "systemPrompt": [] },
          "limits": { "maxTokens": -1, "maxModelCalls": -1, "maxToolCalls": -1 },
          "metrics": { "inputTokens": 0, "outputTokens": 0, "reasoningTokenCount": 0, "cacheCreationTokenCount": 0, "cacheReadTokenCount": 0, "modelCalls": 0, "toolCalls": 0 },
          "tools": [],
          "changedAttributes": [],
          "jobKey": 2251799813685252,
          "jobLeaseToken": "job-lease-abc123",
          "history": [
            {
              "agentHistoryKey": -1,
              "agentInstanceKey": -1,
              "elementInstanceKey": -1,
              "jobKey": -1,
              "jobLeaseToken": "",
              "loopIteration": 0,
              "role": "ASSISTANT",
              "producedAt": 1717199999000,
              "content": [],
              "systemPrompt": [
                {
                  "contentType": "TEXT",
                  "text": "You are an invoice extraction assistant.",
                  "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
                  "object": null
                }
              ],
              "toolCalls": [],
              "metrics": { "inputTokens": 512, "outputTokens": 148, "reasoningTokenCount": 64, "cacheCreationTokenCount": 32, "cacheReadTokenCount": 16, "durationMs": 1200 },
              "tenantId": "<default>",
              "processInstanceKey": -1,
              "rootProcessInstanceKey": -1,
              "bpmnProcessId": "",
              "processDefinitionKey": -1,
              "historyItemId": "item-config-1",
              "tools": [
                { "name": "extract_line_items", "description": "", "elementId": "" }
              ],
              "model": "gpt-4o",
              "provider": "openai",
              "limits": { "maxTokens": 8000, "maxModelCalls": 10, "maxToolCalls": 20 },
              "changedAttributes": [],
              "duplicate": true,
              "storageOrdinal": 0
            }
          ],
          "storageOrdinal": 0
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// AgentHistoryBatchRecord //////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AgentHistoryBatchRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new AgentHistoryBatchRecord()
                    .setAgentInstanceKey(2251799813685251L)
                    .setHistoryItemIds(List.of("item-config-1", "item-config-2"))
                    .setStorageOrdinal(1234),
        """
        {
          "agentInstanceKey": 2251799813685251,
          "historyItemIds": ["item-config-1", "item-config-2"],
          "storageOrdinal": 1234
        }
        """
      },
      {
        "Empty AgentHistoryBatchRecord",
        (Supplier<UnifiedRecordValue>) AgentHistoryBatchRecord::new,
        """
        {
          "agentInstanceKey": -1,
          "historyItemIds": [],
          "storageOrdinal": 0
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// AgentHistoryRecord ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AgentHistoryRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final AgentHistoryRecord record =
                  new AgentHistoryRecord()
                      .setAgentHistoryKey(2251799813685250L)
                      .setAgentInstanceKey(2251799813685251L)
                      .setElementInstanceKey(2251799813685249L)
                      .setJobKey(2251799813685252L)
                      .setJobLeaseToken("job-lease-abc123")
                      .setLoopIteration(3)
                      .setRole(AgentHistoryRole.ASSISTANT)
                      .setProducedAt(1748860800000L)
                      .setBpmnProcessId("process")
                      .setStorageOrdinal(10);
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.TEXT)
                      .setText("I will extract the line items from the invoice."));
              final var docContent =
                  new AgentHistoryMessageContent().setContentType(AgentHistoryContentType.DOCUMENT);
              docContent
                  .getDocumentReference()
                  .setDocumentId("doc-001")
                  .setStoreId("gcs-store")
                  .setContentHash("sha256-doc001");
              record.addContent(docContent);
              final var docContentWithMetadata =
                  new AgentHistoryMessageContent().setContentType(AgentHistoryContentType.DOCUMENT);
              docContentWithMetadata
                  .getDocumentReference()
                  .setDocumentId("doc-002")
                  .setStoreId("s3-store")
                  .setContentHash("sha256-doc002");
              docContentWithMetadata
                  .getDocumentReference()
                  .getMetadata()
                  .setContentType("application/pdf")
                  .setFileName("invoice.pdf")
                  .setExpiresAt(1748860800000L)
                  .setSize(10240L)
                  .setProcessDefinitionId("order-process")
                  .setProcessInstanceKey(2251799813685249L)
                  .setCustomProperties(Map.of("region", "eu-west", "version", 2, "active", true));
              record.addContent(docContentWithMetadata);
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject(Map.of("page", 1)));
              record.addSystemPrompt(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.TEXT)
                      .setText("You are an invoice extraction assistant."));
              record.addToolCall(
                  new AgentHistoryEmbeddedToolCall()
                      .setToolCallId("call_abc123")
                      .setToolName("extract_line_items")
                      .setElementId("extract-line-items-task")
                      .setArguments(Map.of("documentId", "inv-001")));
              record.getMetrics().setInputTokens(512L).setOutputTokens(148L).setDurationMs(1200L);
              return record;
            },
        """
        {
          "agentHistoryKey": 2251799813685250,
          "agentInstanceKey": 2251799813685251,
          "elementInstanceKey": 2251799813685249,
          "jobKey": 2251799813685252,
          "jobLeaseToken": "job-lease-abc123",
          "loopIteration": 3,
          "role": "ASSISTANT",
          "producedAt": 1748860800000,
          "content": [
            {
              "contentType": "TEXT",
              "text": "I will extract the line items from the invoice.",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": null
            },
            {
              "contentType": "DOCUMENT",
              "text": "",
              "documentReference": { "documentId": "doc-001", "storeId": "gcs-store", "contentHash": "sha256-doc001", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": null
            },
            {
              "contentType": "DOCUMENT",
              "text": "",
              "documentReference": { "documentId": "doc-002", "storeId": "s3-store", "contentHash": "sha256-doc002", "metadata": { "contentType": "application/pdf", "fileName": "invoice.pdf", "expiresAt": 1748860800000, "size": 10240, "processDefinitionId": "order-process", "processInstanceKey": 2251799813685249, "customProperties": { "region": "eu-west", "version": 2, "active": true } } },
              "object": null
            },
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": { "page": 1 }
            }
          ],
          "systemPrompt": [
            {
              "contentType": "TEXT",
              "text": "You are an invoice extraction assistant.",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": null
            }
          ],
          "toolCalls": [
            {
              "toolCallId": "call_abc123",
              "toolName": "extract_line_items",
              "elementId": "extract-line-items-task",
              "arguments": { "documentId": "inv-001" }
            }
          ],
          "metrics": { "inputTokens": 512, "outputTokens": 148, "reasoningTokenCount": -1, "cacheCreationTokenCount": -1, "cacheReadTokenCount": -1, "durationMs": 1200 },
          "tenantId": "<default>",
          "processInstanceKey": -1,
          "rootProcessInstanceKey": -1,
          "bpmnProcessId": "process",
          "processDefinitionKey": -1,
          "historyItemId": "",
          "tools": [],
          "model": "",
          "provider": "",
          "limits": { "maxTokens": -1, "maxModelCalls": -1, "maxToolCalls": -1 },
          "changedAttributes": [],
          "duplicate": false,
          "storageOrdinal": 10
        }
        """
      },
      {
        "AgentHistoryRecord OBJECT content types",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new AgentHistoryRecord();
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject(List.of(Map.of("id", 1), Map.of("id", 2))));
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject(List.of(10, 20, 30)));
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject(42));
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject(true));
              record.addContent(
                  new AgentHistoryMessageContent()
                      .setContentType(AgentHistoryContentType.OBJECT)
                      .setObject("hello"));
              return record;
            },
        """
        {
          "agentHistoryKey": -1,
          "agentInstanceKey": -1,
          "elementInstanceKey": -1,
          "jobKey": -1,
          "jobLeaseToken": "",
          "loopIteration": 0,
          "role": "UNSPECIFIED",
          "producedAt": -1,
          "content": [
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": [{"id": 1}, {"id": 2}]
            },
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": [10, 20, 30]
            },
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": 42
            },
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": true
            },
            {
              "contentType": "OBJECT",
              "text": "",
              "documentReference": { "documentId": "", "storeId": "", "contentHash": "", "metadata": { "contentType": "", "fileName": "", "expiresAt": -1, "size": -1, "processDefinitionId": "", "processInstanceKey": -1, "customProperties": {} } },
              "object": "hello"
            }
          ],
          "systemPrompt": [],
          "toolCalls": [],
          "metrics": { "inputTokens": -1, "outputTokens": -1, "reasoningTokenCount": -1, "cacheCreationTokenCount": -1, "cacheReadTokenCount": -1, "durationMs": -1 },
          "tenantId": "<default>",
          "processInstanceKey": -1,
          "rootProcessInstanceKey": -1,
          "bpmnProcessId": "",
          "processDefinitionKey": -1,
          "historyItemId": "",
          "tools": [],
          "model": "",
          "provider": "",
          "limits": { "maxTokens": -1, "maxModelCalls": -1, "maxToolCalls": -1 },
          "changedAttributes": [],
          "duplicate": false,
          "storageOrdinal": 0
        }
        """
      },
      {
        "Empty AgentHistoryRecord",
        (Supplier<UnifiedRecordValue>) AgentHistoryRecord::new,
        """
        {
          "agentHistoryKey": -1,
          "agentInstanceKey": -1,
          "elementInstanceKey": -1,
          "jobKey": -1,
          "jobLeaseToken": "",
          "loopIteration": 0,
          "role": "UNSPECIFIED",
          "producedAt": -1,
          "content": [],
          "systemPrompt": [],
          "toolCalls": [],
          "metrics": { "inputTokens": -1, "outputTokens": -1, "reasoningTokenCount": -1, "cacheCreationTokenCount": -1, "cacheReadTokenCount": -1, "durationMs": -1 },
          "tenantId": "<default>",
          "processInstanceKey": -1,
          "rootProcessInstanceKey": -1,
          "bpmnProcessId": "",
          "processDefinitionKey": -1,
          "historyItemId": "",
          "tools": [],
          "model": "",
          "provider": "",
          "limits": { "maxTokens": -1, "maxModelCalls": -1, "maxToolCalls": -1 },
          "changedAttributes": [],
          "duplicate": false,
          "storageOrdinal": 0
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// SecretReferenceRecord ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "Empty SecretReferenceRecord",
        (Supplier<UnifiedRecordValue>) SecretReferenceRecord::new,
        """
        {
          "storeId": "default",
          "secretReference": "",
          "resolutionState": "UNSPECIFIED",
          "jobKeys": [],
          "probeKeys": []
        }
        """
      },
      {
        "SecretReferenceRecord",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final var record = new SecretReferenceRecord();
              record.setStoreId("my-store");
              record.setSecretReference("my-secret");
              record.setResolutionState(ResolutionState.SUCCESS);
              record.addJobKey(100L);
              record.addJobKey(200L);
              record.addProbeKey(300L);
              return record;
            },
        """
        {
          "storeId": "my-store",
          "secretReference": "my-secret",
          "resolutionState": "SUCCESS",
          "jobKeys": [100, 200],
          "probeKeys": [300]
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// AsyncRequestRecord ///////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "AsyncRequestRecord",
        (Supplier<UnifiedRecordValue>)
            () ->
                new AsyncRequestRecord()
                    .setScopeKey(123L)
                    .setValueType(ValueType.PROCESS_INSTANCE)
                    .setIntent(ProcessInstanceIntent.CANCEL)
                    .setRequestId(456L)
                    .setRequestStreamId(7)
                    .setOperationReference(789L)
                    .setBatchOperationReference(1011L)
                    .setStorageOrdinal(1234),
        """
        {
          "scopeKey": 123,
          "valueType": "PROCESS_INSTANCE",
          "intent": "CANCEL",
          "requestId": 456,
          "requestStreamId": 7,
          "operationReference": 789,
          "batchOperationReference": 1011,
          "storageOrdinal": 1234
        }
        """
      },
      {
        "AsyncRequestRecord with default storage ordinal",
        (Supplier<UnifiedRecordValue>)
            () ->
                new AsyncRequestRecord()
                    .setScopeKey(123L)
                    .setValueType(ValueType.PROCESS_INSTANCE)
                    .setIntent(ProcessInstanceIntent.CANCEL)
                    .setRequestId(456L)
                    .setRequestStreamId(7),
        """
        {
          "scopeKey": 123,
          "valueType": "PROCESS_INSTANCE",
          "intent": "CANCEL",
          "requestId": 456,
          "requestStreamId": 7,
          "operationReference": -1,
          "batchOperationReference": -1,
          "storageOrdinal": 0
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      ////////////////////////////////// ClusterBehaviorRecord ////////////////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ClusterBehaviorRecord",
        (Supplier<ClusterBehaviorRecord>)
            () ->
                new ClusterBehaviorRecord()
                    .setClusterBehavior(
                        ClusterBehavior.ofOrdinals(
                            new SemanticVersion(8, 11, 0, null, null), 0, 1, 2, 4, 70)),
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 3,
            "capabilityBitmask": [23, 64],
            "behaviorVersion": "8.11.0"
          }
        }
        """
      },
      {
        "Empty ClusterBehaviorRecord",
        (Supplier<ClusterBehaviorRecord>) ClusterBehaviorRecord::new,
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 0,
            "capabilityBitmask": [],
            "behaviorVersion": ""
          }
        }
        """
      },
      /////////////////////////////////////////////////////////////////////////////////////////////
      //////////////////////////////////// ProcessRecord with Process Name ////////////////////////
      /////////////////////////////////////////////////////////////////////////////////////////////
      {
        "ProcessRecord with Process Name",
        (Supplier<UnifiedRecordValue>)
            () -> {
              final String resourceName = "resource";
              final String processName = "Test Process";
              final DirectBuffer resource = wrapString("contents");
              final String bpmnProcessId = "testProcess";
              final long processDefinitionKey = 123;
              final int processVersion = 12;
              final DirectBuffer checksum = wrapString("checksum");
              final long deploymentKey = 1234;
              final String versionTag = "v1.0";

              final var record = new ProcessRecord();
              record
                  .setResourceName(wrapString(resourceName))
                  .setResource(resource)
                  .setBpmnProcessId(wrapString(bpmnProcessId))
                  .setKey(processDefinitionKey)
                  .setProcessName(wrapString(processName))
                  .setVersion(processVersion)
                  .setChecksum(checksum)
                  .setDeploymentKey(deploymentKey)
                  .setVersionTag(versionTag);

              return record;
            },
        """
                {
                  "resourceName": "resource",
                  "resource": "Y29udGVudHM=",
                  "checksum": "Y2hlY2tzdW0=",
                  "bpmnProcessId": "testProcess",
                  "version": 12,
                  "processDefinitionKey": 123,
                  "processName": "Test Process",
                  "duplicate": false,
                  "tenantId": "<default>",
                  "deploymentKey": 1234,
                  "versionTag": "v1.0"
                }
                """
      }
    };
  }

  private static String errorRecordAsJson(final long processInstanceKey, final int storageOrdinal) {
    final Map<String, Object> params = new HashMap<>();
    params.put("exceptionMessage", "test");
    params.put("processInstanceKey", processInstanceKey);
    params.put("errorEventPosition", 123);
    params.put("stacktrace", STACK_TRACE);
    params.put("storageOrdinal", storageOrdinal);

    try {
      return new ObjectMapper().writeValueAsString(params);
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  private static DirectBuffer toMessagePack(final String json) {
    final byte[] messagePack = MsgPackConverter.convertToMsgPack(json);
    return BufferUtil.wrapArray(messagePack);
  }
}

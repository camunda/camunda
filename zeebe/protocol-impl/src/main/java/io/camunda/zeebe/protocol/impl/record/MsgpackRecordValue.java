/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.zeebe.msgpack.Recyclable;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.AsyncRequestRecord;
import io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess.AdHocSubProcessInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentdefinition.AgentDefinitionRecord;
import io.camunda.zeebe.protocol.impl.record.value.agenthistory.AgentHistoryRecord;
import io.camunda.zeebe.protocol.impl.record.value.agenthistorybatch.AgentHistoryBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentinstance.AgentInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.IdentitySetupRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.MappingRuleRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationChunkRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationExecutionRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationInitializationRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationLifecycleManagementRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationPartitionLifecycleRecord;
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
import io.camunda.zeebe.protocol.impl.record.value.deployment.FormRecord;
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
import io.camunda.zeebe.protocol.impl.record.value.jobmetrics.JobMetricsBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageCorrelationRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartCorrelationKeyLockReleaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartProcessInstanceRequestRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.ProcessMessageSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.metrics.UsageMetricRecord;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.BufferedCommandRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ElementInstanceWalkRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessEventRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBusinessIdRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceResultRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.RuntimeInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.resource.ResourceDeletionRecord;
import io.camunda.zeebe.protocol.impl.record.value.scaling.ScaleRecord;
import io.camunda.zeebe.protocol.impl.record.value.secretreference.SecretReferenceRecord;
import io.camunda.zeebe.protocol.impl.record.value.signal.SignalRecord;
import io.camunda.zeebe.protocol.impl.record.value.signal.SignalSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.impl.record.value.timer.TimerRecord;
import io.camunda.zeebe.protocol.impl.record.value.user.UserRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskLookupRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableDocumentRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.util.buffer.BufferReader;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/**
 * A record value of the log: serializable to and from msgpack, recyclable and convertible to JSON.
 *
 * <p>It is an interface so that a record can either extend the property based {@link
 * UnifiedRecordValue} or be a generated {@code @MsgpackObject}. Code that handles record values of
 * any kind should depend on this type.
 */
public interface MsgpackRecordValue extends RecordValue, BufferReader, BufferWriter, Recyclable {

  @Override
  @JsonIgnore
  int getLength();

  /** Reads into an already reset value, leaving the caller's reader at the decode position. */
  void read(MsgPackReader reader);

  /** Reads the whole buffer. */
  default void wrap(final DirectBuffer buffer) {
    wrap(buffer, 0, buffer.capacity());
  }

  @Override
  default String toJson() {
    return MsgPackConverter.convertJsonSerializableObjectToJson(this);
  }

  /**
   * NOTE: this is different from {@link CommandDistributionRecord#getValueType()} or {@link
   * AsyncRequestRecord#getValueType()} as that is referring to the value they are wrapping
   *
   * <p>It needs to be a different method, otherwise those methods will be ignored in the json.
   *
   * @return the valueType associated to this record
   */
  @JsonIgnore
  default ValueType valueType() {
    return ClassToValueType.MAP.get(getClass());
  }

  /**
   * A missing record has type {@link ValueType#NULL_VAL}. Only a present but untyped record, such
   * as an empty embedded map, uses the fallback type.
   */
  public static ValueType valueTypeOf(
      final @Nullable MsgpackRecordValue value, final ValueType fallbackType) {
    return value == null
        ? ValueType.NULL_VAL
        : Objects.requireNonNullElse(value.valueType(), fallbackType);
  }

  public static Stream<MsgpackRecordValue> allRecords() {
    return Arrays.stream(ValueType.values())
        .map(MsgpackRecordValue::fromValueType)
        .filter(Objects::nonNull);
  }

  public static EnumMap<ValueType, MsgpackRecordValue> allRecordsMap() {
    return new EnumMap<>(
        MsgpackRecordValue.allRecords()
            .collect(Collectors.toMap(MsgpackRecordValue::valueType, Function.identity())));
  }

  public static MsgpackRecordValue fromValueType(final ValueType valueType) {
    return switch (valueType) {
      case ValueType.DEPLOYMENT -> new DeploymentRecord();
      case ValueType.JOB -> new JobRecord();
      case ValueType.PROCESS_INSTANCE -> new ProcessInstanceRecord();
      case ValueType.MESSAGE -> new MessageRecord();
      case ValueType.MESSAGE_BATCH -> new MessageBatchRecord();
      case ValueType.PROCESS_MESSAGE_SUBSCRIPTION -> new ProcessMessageSubscriptionRecord();
      case ValueType.JOB_BATCH -> new JobBatchRecord();
      case ValueType.INCIDENT -> new IncidentRecord();
      case ValueType.TIMER -> new TimerRecord();
      case ValueType.MESSAGE_START_EVENT_SUBSCRIPTION -> new MessageStartEventSubscriptionRecord();
      case ValueType.MESSAGE_START_PROCESS_INSTANCE_REQUEST ->
          new MessageStartProcessInstanceRequestRecord();
      case ValueType.MESSAGE_START_CORRELATION_KEY_LOCK_RELEASE ->
          new MessageStartCorrelationKeyLockReleaseRecord();
      case ValueType.VARIABLE -> new VariableRecord();
      case ValueType.VARIABLE_DOCUMENT -> new VariableDocumentRecord();
      case ValueType.CLUSTER_VARIABLE -> new ClusterVariableRecord();
      case ValueType.PROCESS_INSTANCE_CREATION -> new ProcessInstanceCreationRecord();
      case ValueType.ERROR -> new ErrorRecord();
      case ValueType.PROCESS_INSTANCE_RESULT -> new ProcessInstanceResultRecord();
      case ValueType.PROCESS -> new ProcessRecord();
      case ValueType.DEPLOYMENT_DISTRIBUTION -> new DeploymentDistributionRecord();
      case ValueType.PROCESS_EVENT -> new ProcessEventRecord();
      case ValueType.DECISION -> new DecisionRecord();
      case ValueType.DECISION_REQUIREMENTS -> new DecisionRequirementsRecord();
      case ValueType.DECISION_EVALUATION -> new DecisionEvaluationRecord();
      case ValueType.PROCESS_INSTANCE_MODIFICATION -> new ProcessInstanceModificationRecord();
      case ValueType.ESCALATION -> new EscalationRecord();
      case ValueType.SIGNAL_SUBSCRIPTION -> new SignalSubscriptionRecord();
      case ValueType.SIGNAL -> new SignalRecord();
      case ValueType.COMMAND_DISTRIBUTION -> new CommandDistributionRecord();
      case ValueType.PROCESS_INSTANCE_BATCH -> new ProcessInstanceBatchRecord();
      case ValueType.ELEMENT_INSTANCE_WALK -> new ElementInstanceWalkRecord();
      case ValueType.PROCESS_DEFINITION_RESTORE -> new ProcessDefinitionRestoreRecord();
      case ValueType.BUFFERED_COMMAND -> new BufferedCommandRecord();
      case ValueType.PROCESS_INSTANCE_BUSINESS_ID -> new ProcessInstanceBusinessIdRecord();
      case ValueType.RESOURCE_DELETION -> new ResourceDeletionRecord();
      case ValueType.FORM -> new FormRecord();
      case ValueType.USER_TASK -> new UserTaskRecord();
      case ValueType.USER_TASK_LOOKUP -> new UserTaskLookupRecord();
      case ValueType.PROBE -> new ProbeRecord();
      case ValueType.PROBE_BATCH -> new ProbeBatchRecord();
      case ValueType.CASE -> new CaseRecord();
      case ValueType.CASE_STAGE -> new CaseStageRecord();
      case ValueType.PROCESS_INSTANCE_MIGRATION -> new ProcessInstanceMigrationRecord();
      case ValueType.BATCH_OPERATION_EXECUTION -> new BatchOperationExecutionRecord();
      case ValueType.BATCH_OPERATION_CHUNK -> new BatchOperationChunkRecord();
      case ValueType.AD_HOC_SUB_PROCESS_INSTRUCTION -> new AdHocSubProcessInstructionRecord();
      case ValueType.COMPENSATION_SUBSCRIPTION -> new CompensationSubscriptionRecord();
      case ValueType.MESSAGE_CORRELATION -> new MessageCorrelationRecord();
      case ValueType.USER -> new UserRecord();
      case ValueType.CLOCK -> new ClockRecord();
      case ValueType.AUTHORIZATION -> new AuthorizationRecord();
      case ValueType.ROLE -> new RoleRecord();
      case ValueType.TENANT -> new TenantRecord();
      case ValueType.RESOURCE_REEXPORT -> new ResourceReexportRecord();
      case ValueType.SCALE -> new ScaleRecord();
      case ValueType.GROUP -> new GroupRecord();
      case ValueType.MAPPING_RULE -> new MappingRuleRecord();
      case ValueType.IDENTITY_SETUP -> new IdentitySetupRecord();
      case ValueType.RESOURCE -> new ResourceRecord();
      case ValueType.BATCH_OPERATION_CREATION -> new BatchOperationCreationRecord();
      case ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT ->
          new BatchOperationLifecycleManagementRecord();
      case ValueType.BATCH_OPERATION_PARTITION_LIFECYCLE ->
          new BatchOperationPartitionLifecycleRecord();
      case ValueType.ASYNC_REQUEST -> new AsyncRequestRecord();
      case ValueType.USAGE_METRIC -> new UsageMetricRecord();
      case ValueType.HISTORY_DELETION -> new HistoryDeletionRecord();
      case ValueType.CONDITIONAL_SUBSCRIPTION -> new ConditionalSubscriptionRecord();
      case ValueType.CONDITIONAL_EVALUATION -> new ConditionalEvaluationRecord();
      case ValueType.EXPRESSION -> new ExpressionRecord();
      case ValueType.MULTI_INSTANCE -> new MultiInstanceRecord();
      case ValueType.RUNTIME_INSTRUCTION -> new RuntimeInstructionRecord();
      case ValueType.BATCH_OPERATION_INITIALIZATION -> new BatchOperationInitializationRecord();
      case ValueType.CHECKPOINT -> new CheckpointRecord();
      case ValueType.MESSAGE_SUBSCRIPTION -> new MessageSubscriptionRecord();
      case ValueType.GLOBAL_LISTENER_BATCH -> new GlobalListenerBatchRecord();
      case ValueType.JOB_METRICS_BATCH -> new JobMetricsBatchRecord();
      case ValueType.GLOBAL_LISTENER -> new GlobalListenerRecord();
      case ValueType.AGENT_HISTORY -> new AgentHistoryRecord();
      case ValueType.AGENT_INSTANCE -> new AgentInstanceRecord();
      case ValueType.AGENT_DEFINITION -> new AgentDefinitionRecord();
      case ValueType.AGENT_HISTORY_BATCH -> new AgentHistoryBatchRecord();
      case ValueType.SECRET_REFERENCE -> new SecretReferenceRecord();
      case ValueType.POLICY_UPDATE -> new PolicyUpdateRecord();
      case ValueType.PROCESS_DEFINITION_SUSPENSION -> new ProcessDefinitionSuspensionRecord();
      case ValueType.CLUSTER_BEHAVIOR -> new ClusterBehaviorRecord();
      case ValueType.SBE_UNKNOWN -> null;
      case ValueType.NULL_VAL -> null;
    };
  }
}

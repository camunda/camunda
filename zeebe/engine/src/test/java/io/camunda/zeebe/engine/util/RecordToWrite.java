/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util;

import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess.AdHocSubProcessInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.agenthistory.AgentHistoryRecord;
import io.camunda.zeebe.protocol.impl.record.value.agentinstance.AgentInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.IdentitySetupRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.MappingRuleRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.conditional.ConditionalSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessDefinitionRestoreRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.error.ErrorRecord;
import io.camunda.zeebe.protocol.impl.record.value.globallistener.GlobalListenerBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.group.GroupRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.jobmetrics.JobMetricsBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartCorrelationKeyLockReleaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartProcessInstanceRequestRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.ProcessMessageSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.BufferedCommandRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ElementInstanceWalkRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceModificationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.resource.ResourceDeletionRecord;
import io.camunda.zeebe.protocol.impl.record.value.scaling.ScaleRecord;
import io.camunda.zeebe.protocol.impl.record.value.secretreference.SecretReferenceRecord;
import io.camunda.zeebe.protocol.impl.record.value.signal.SignalSubscriptionRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.impl.record.value.timer.TimerRecord;
import io.camunda.zeebe.protocol.impl.record.value.user.UserRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableDocumentRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AdHocSubProcessInstructionIntent;
import io.camunda.zeebe.protocol.record.intent.AgentHistoryIntent;
import io.camunda.zeebe.protocol.record.intent.AgentInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ElementInstanceWalkIntent;
import io.camunda.zeebe.protocol.record.intent.ErrorIntent;
import io.camunda.zeebe.protocol.record.intent.GlobalListenerBatchIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.IdentitySetupIntent;
import io.camunda.zeebe.protocol.record.intent.JobBatchIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.JobMetricsBatchIntent;
import io.camunda.zeebe.protocol.record.intent.MappingRuleIntent;
import io.camunda.zeebe.protocol.record.intent.MessageBatchIntent;
import io.camunda.zeebe.protocol.record.intent.MessageIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartCorrelationKeyLockReleaseIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartProcessInstanceRequestIntent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionRestoreIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceModificationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.SecretReferenceIntent;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.intent.VariableDocumentIntent;
import io.camunda.zeebe.protocol.record.intent.scaling.ScaleIntent;
import io.camunda.zeebe.protocol.record.value.AdHocSubProcessInstructionRecordValue;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue;
import io.camunda.zeebe.protocol.record.value.AgentInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ConditionalSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.ErrorRecordValue;
import io.camunda.zeebe.protocol.record.value.GlobalListenerBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.JobMetricsBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageStartCorrelationKeyLockReleaseRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageStartEventSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageStartProcessInstanceRequestRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceMigrationRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceModificationRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessMessageSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.SecretReferenceRecordValue;
import io.camunda.zeebe.protocol.record.value.SignalSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.TimerRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableDocumentRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.Process;

public final class RecordToWrite implements LogAppendEntry {

  private static final long DEFAULT_KEY = 1;

  private final RecordMetadata recordMetadata;
  private UnifiedRecordValue unifiedRecordValue;

  private long key = DEFAULT_KEY;
  private int sourceIndex = -1;

  private RecordToWrite(final RecordMetadata recordMetadata) {
    this.recordMetadata = recordMetadata;
  }

  public static RecordToWrite command() {
    final RecordMetadata recordMetadata = new RecordMetadata();
    recordMetadata.recordType(RecordType.COMMAND);
    recordMetadata.authorization(
        AuthorizationUtil.getAuthInfo(TenantOwned.DEFAULT_TENANT_IDENTIFIER));
    return new RecordToWrite(recordMetadata);
  }

  /** Like a command written by the broker itself: no authorization claims, no request. */
  public static RecordToWrite commandWithoutClaims() {
    return new RecordToWrite(new RecordMetadata().recordType(RecordType.COMMAND));
  }

  /** Like a follow-up command written by the engine: copied claims, but no request metadata. */
  public static RecordToWrite commandWithClaims(final AuthInfo authInfo) {
    return new RecordToWrite(
        new RecordMetadata().recordType(RecordType.COMMAND).authorization(authInfo));
  }

  /** Like a command sent by a client through the gateway: user claims and request metadata. */
  public static RecordToWrite commandFromRequest(final String username) {
    return commandFromRequest(AuthorizationUtil.getAuthInfo(username));
  }

  /** Like a command sent by a client through the gateway: the given claims and request metadata. */
  public static RecordToWrite commandFromRequest(final AuthInfo authInfo) {
    return new RecordToWrite(
        new RecordMetadata()
            .recordType(RecordType.COMMAND)
            .requestId(1L)
            .requestStreamId(1)
            .authorization(authInfo));
  }

  public static RecordToWrite event() {
    final RecordMetadata recordMetadata = new RecordMetadata();
    return new RecordToWrite(recordMetadata.recordType(RecordType.EVENT));
  }

  public static RecordToWrite rejection() {
    final RecordMetadata recordMetadata = new RecordMetadata();
    return new RecordToWrite(recordMetadata.recordType(RecordType.COMMAND_REJECTION));
  }

  public RecordToWrite job(final JobIntent intent) {
    return job(intent, new JobRecord().setType("type").setRetries(3).setWorker("worker"));
  }

  public RecordToWrite jobMetricsBatch(
      final JobMetricsBatchIntent intent, final JobMetricsBatchRecordValue value) {
    recordMetadata.valueType(ValueType.JOB_METRICS_BATCH).intent(intent);
    unifiedRecordValue = (JobMetricsBatchRecord) value;
    return this;
  }

  public RecordToWrite jobBatch(final JobBatchIntent intent) {
    recordMetadata.valueType(ValueType.JOB_BATCH).intent(intent);

    final JobBatchRecord jobBatchRecord =
        new JobBatchRecord()
            .setWorker("worker")
            .setTimeout(10_000L)
            .setType("type")
            .setMaxJobsToActivate(1);

    unifiedRecordValue = jobBatchRecord;
    return this;
  }

  public RecordToWrite job(final JobIntent intent, final JobRecordValue value) {
    recordMetadata.valueType(ValueType.JOB).intent(intent);
    unifiedRecordValue = (JobRecord) value;
    return this;
  }

  public RecordToWrite message(final MessageIntent intent, final MessageRecordValue message) {
    recordMetadata.valueType(ValueType.MESSAGE).intent(intent);
    unifiedRecordValue = (MessageRecord) message;
    return this;
  }

  public RecordToWrite secretReference(
      final SecretReferenceIntent intent, final SecretReferenceRecordValue value) {
    recordMetadata.valueType(ValueType.SECRET_REFERENCE).intent(intent);
    unifiedRecordValue = (SecretReferenceRecord) value;
    return this;
  }

  public RecordToWrite messageStartProcessInstanceRequest(
      final MessageStartProcessInstanceRequestIntent intent,
      final MessageStartProcessInstanceRequestRecordValue request) {
    recordMetadata.valueType(ValueType.MESSAGE_START_PROCESS_INSTANCE_REQUEST).intent(intent);
    unifiedRecordValue = (MessageStartProcessInstanceRequestRecord) request;
    return this;
  }

  public RecordToWrite messageStartCorrelationKeyLockRelease(
      final MessageStartCorrelationKeyLockReleaseIntent intent,
      final MessageStartCorrelationKeyLockReleaseRecordValue query) {
    recordMetadata.valueType(ValueType.MESSAGE_START_CORRELATION_KEY_LOCK_RELEASE).intent(intent);
    unifiedRecordValue = (MessageStartCorrelationKeyLockReleaseRecord) query;
    return this;
  }

  public RecordToWrite processMessageSubscription(
      final ProcessMessageSubscriptionIntent intent,
      final ProcessMessageSubscriptionRecordValue message) {
    recordMetadata.valueType(ValueType.PROCESS_MESSAGE_SUBSCRIPTION).intent(intent);
    unifiedRecordValue = (ProcessMessageSubscriptionRecord) message;
    return this;
  }

  public RecordToWrite timer(final TimerIntent intent, final TimerRecordValue value) {
    recordMetadata.valueType(ValueType.TIMER).intent(intent);
    unifiedRecordValue = (TimerRecord) value;
    return this;
  }

  public RecordToWrite signalSubscription(
      final SignalSubscriptionIntent intent, final SignalSubscriptionRecordValue value) {
    recordMetadata.valueType(ValueType.SIGNAL_SUBSCRIPTION).intent(intent);
    unifiedRecordValue = (SignalSubscriptionRecord) value;
    return this;
  }

  public RecordToWrite messageStartEventSubscription(
      final MessageStartEventSubscriptionIntent intent,
      final MessageStartEventSubscriptionRecordValue value) {
    recordMetadata.valueType(ValueType.MESSAGE_START_EVENT_SUBSCRIPTION).intent(intent);
    unifiedRecordValue = (MessageStartEventSubscriptionRecord) value;
    return this;
  }

  public RecordToWrite processInstance(
      final ProcessInstanceIntent intent, final ProcessInstanceRecordValue value) {
    recordMetadata.valueType(ValueType.PROCESS_INSTANCE).intent(intent);
    unifiedRecordValue = (ProcessInstanceRecord) value;
    return this;
  }

  public RecordToWrite processInstanceCreation(
      final ProcessInstanceCreationIntent intent, final ProcessInstanceCreationRecordValue value) {
    recordMetadata.valueType(ValueType.PROCESS_INSTANCE_CREATION).intent(intent);
    unifiedRecordValue = (ProcessInstanceCreationRecord) value;
    return this;
  }

  public RecordToWrite resourceDeletion(
      final ResourceDeletionIntent intent, final ResourceDeletionRecord value) {
    recordMetadata.valueType(ValueType.RESOURCE_DELETION).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite process(final ProcessIntent intent, final Process value) {
    recordMetadata.valueType(ValueType.PROCESS).intent(intent);
    unifiedRecordValue = (ProcessRecord) value;
    return this;
  }

  public RecordToWrite policyUpdate(
      final PolicyUpdateIntent intent, final PolicyUpdateRecord value) {
    recordMetadata.valueType(ValueType.POLICY_UPDATE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite probe(final ProbeIntent intent, final ProbeRecord value) {
    recordMetadata.valueType(ValueType.PROBE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite processDefinitionRestore(
      final ProcessDefinitionRestoreIntent intent, final ProcessDefinitionRestoreRecord value) {
    recordMetadata.valueType(ValueType.PROCESS_DEFINITION_RESTORE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite processInstanceBatch(
      final ProcessInstanceBatchIntent intent, final ProcessInstanceBatchRecordValue value) {
    recordMetadata.valueType(ValueType.PROCESS_INSTANCE_BATCH).intent(intent);
    unifiedRecordValue = (ProcessInstanceBatchRecord) value;
    return this;
  }

  public RecordToWrite variable(
      final VariableDocumentIntent intent, final VariableDocumentRecordValue value) {
    recordMetadata.valueType(ValueType.VARIABLE_DOCUMENT).intent(intent);
    unifiedRecordValue = (VariableDocumentRecord) value;
    return this;
  }

  public RecordToWrite modification(final ProcessInstanceModificationRecordValue value) {
    recordMetadata
        .valueType(ValueType.PROCESS_INSTANCE_MODIFICATION)
        .intent(ProcessInstanceModificationIntent.MODIFY);
    unifiedRecordValue = (ProcessInstanceModificationRecord) value;
    return this;
  }

  public RecordToWrite migration(final ProcessInstanceMigrationRecordValue value) {
    recordMetadata
        .valueType(ValueType.PROCESS_INSTANCE_MIGRATION)
        .intent(ProcessInstanceMigrationIntent.MIGRATE);
    unifiedRecordValue = (ProcessInstanceMigrationRecord) value;
    return this;
  }

  public RecordToWrite messageBatch(final MessageBatchRecordValue value) {
    recordMetadata.valueType(ValueType.MESSAGE_BATCH).intent(MessageBatchIntent.EXPIRE);
    unifiedRecordValue = (MessageBatchRecord) value;
    return this;
  }

  public RecordToWrite scale(final ScaleIntent intent, final ScaleRecord value) {
    recordMetadata.valueType(ValueType.SCALE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite adHocSubProcessInstruction(
      final AdHocSubProcessInstructionIntent intent,
      final AdHocSubProcessInstructionRecordValue value) {
    recordMetadata.valueType(ValueType.AD_HOC_SUB_PROCESS_INSTRUCTION).intent(intent);
    unifiedRecordValue = (AdHocSubProcessInstructionRecord) value;
    return this;
  }

  public RecordToWrite agentHistory(
      final AgentHistoryIntent intent, final AgentHistoryRecordValue value) {
    recordMetadata.valueType(ValueType.AGENT_HISTORY).intent(intent);
    unifiedRecordValue = (AgentHistoryRecord) value;
    return this;
  }

  public RecordToWrite agentInstance(
      final AgentInstanceIntent intent, final AgentInstanceRecordValue value) {
    recordMetadata.valueType(ValueType.AGENT_INSTANCE).intent(intent);
    unifiedRecordValue = (AgentInstanceRecord) value;
    return this;
  }

  public RecordToWrite conditional(
      final ConditionalSubscriptionIntent intent, final ConditionalSubscriptionRecordValue value) {
    recordMetadata.valueType(ValueType.CONDITIONAL_SUBSCRIPTION).intent(intent);
    unifiedRecordValue = (ConditionalSubscriptionRecord) value;
    return this;
  }

  public RecordToWrite globalListenerBatch(
      final GlobalListenerBatchIntent intent, final GlobalListenerBatchRecordValue value) {
    recordMetadata.valueType(ValueType.GLOBAL_LISTENER_BATCH).intent(intent);
    unifiedRecordValue = (GlobalListenerBatchRecord) value;
    return this;
  }

  public RecordToWrite bufferedCommand(
      final BufferedCommandIntent intent, final BufferedCommandRecord value) {
    recordMetadata.valueType(ValueType.BUFFERED_COMMAND).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite userTask(final UserTaskIntent intent, final UserTaskRecord value) {
    recordMetadata.valueType(ValueType.USER_TASK).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite role(final RoleIntent intent, final RoleRecord value) {
    recordMetadata.valueType(ValueType.ROLE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite tenant(final TenantIntent intent, final TenantRecord value) {
    recordMetadata.valueType(ValueType.TENANT).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite group(final GroupIntent intent, final GroupRecord value) {
    recordMetadata.valueType(ValueType.GROUP).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite mappingRule(final MappingRuleIntent intent, final MappingRuleRecord value) {
    recordMetadata.valueType(ValueType.MAPPING_RULE).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite authorization(
      final AuthorizationIntent intent, final AuthorizationRecord value) {
    recordMetadata.valueType(ValueType.AUTHORIZATION).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite user(final UserIntent intent, final UserRecord value) {
    recordMetadata.valueType(ValueType.USER).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite identitySetup(
      final IdentitySetupIntent intent, final IdentitySetupRecord value) {
    recordMetadata.valueType(ValueType.IDENTITY_SETUP).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite elementInstanceWalk(
      final ElementInstanceWalkIntent intent, final ElementInstanceWalkRecord value) {
    recordMetadata.valueType(ValueType.ELEMENT_INSTANCE_WALK).intent(intent);
    unifiedRecordValue = value;
    return this;
  }

  public RecordToWrite error(final ErrorIntent intent, final ErrorRecordValue value) {
    recordMetadata.valueType(ValueType.ERROR).intent(intent);
    unifiedRecordValue = (ErrorRecord) value;
    return this;
  }

  /**
   * Used to refer to the record that caused this record to be written. For example, when you want
   * to write a Job Created event that was the result of the processing of a Service Task
   * Activate_Element command. When using this with {@link
   * EngineRule#writeRecords(RecordToWrite...)} or {@link
   * StreamProcessorRule#writeBatch(RecordToWrite...)} the writer will set the index as the source
   * index of this record. In addition, the source record position of this record will be set to the
   * position of the referenced record.
   *
   * <pre>
   *   ENGINE.writeRecords(
   *     RecordToWrite.command().job(COMPLETE, job),
   *     RecordToWrite.event().causedBy(0).job(COMPLETED, job),
   *     RecordToWrite.command().causedBy(0).processInstance(COMPLETE_ELEMENT, task),
   *     RecordToWrite.event().causedBy(2).processInstance(ELEMENT_COMPLETING, task),
   *     RecordToWrite.event().causedBy(2).processInstance(ELEMENT_COMPLETED, task),
   *     RecordToWrite.event().causedBy(2).processInstance(SEQUENCE_FLOW_TAKEN, flow),
   *     RecordToWrite.command().causedBy(2).processInstance(ACTIVATE_ELEMENT, end),
   *     RecordToWrite.event().causedBy(6).processInstance(ELEMENT_ACTIVATING, end),
   *     ...
   *   );
   * </pre>
   *
   * @param index The index in the batch of the source record, also known as sourceIndex of this.
   * @return this
   */
  public RecordToWrite causedBy(final int index) {
    sourceIndex = index;
    return this;
  }

  public RecordToWrite key(final long key) {
    this.key = key;
    return this;
  }

  public RecordToWrite recordVersion(final int recordVersion) {
    recordMetadata.recordVersion(recordVersion);
    return this;
  }

  @Override
  public long key() {
    return key;
  }

  @Override
  public int sourceIndex() {
    return sourceIndex;
  }

  @Override
  public RecordMetadata recordMetadata() {
    return recordMetadata;
  }

  @Override
  public UnifiedRecordValue recordValue() {
    return unifiedRecordValue;
  }
}

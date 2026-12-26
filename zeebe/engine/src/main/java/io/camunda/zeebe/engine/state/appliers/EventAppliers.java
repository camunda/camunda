/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.engine.processing.streamprocessor.EngineCapabilityGate;
import io.camunda.zeebe.engine.state.EventApplier;
import io.camunda.zeebe.engine.state.EventApplier.NoSuchEventApplier.NoApplierForIntent;
import io.camunda.zeebe.engine.state.EventApplier.NoSuchEventApplier.NoApplierForVersion;
import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableProcessMessageSubscriptionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.intent.AdHocSubProcessInstructionIntent;
import io.camunda.zeebe.protocol.record.intent.AgentDefinitionIntent;
import io.camunda.zeebe.protocol.record.intent.AgentHistoryBatchIntent;
import io.camunda.zeebe.protocol.record.intent.AgentHistoryIntent;
import io.camunda.zeebe.protocol.record.intent.AgentInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.AsyncRequestIntent;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationChunkIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationExecutionIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.ClockIntent;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.protocol.record.intent.ClusterVariableIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.CompensationSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalEvaluationIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionEvaluationIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionRequirementsIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.ElementInstanceWalkIntent;
import io.camunda.zeebe.protocol.record.intent.ErrorIntent;
import io.camunda.zeebe.protocol.record.intent.EscalationIntent;
import io.camunda.zeebe.protocol.record.intent.ExpressionIntent;
import io.camunda.zeebe.protocol.record.intent.FormIntent;
import io.camunda.zeebe.protocol.record.intent.GlobalListenerBatchIntent;
import io.camunda.zeebe.protocol.record.intent.GlobalListenerIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.HistoryDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.IdentitySetupIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobBatchIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.JobMetricsBatchIntent;
import io.camunda.zeebe.protocol.record.intent.MappingRuleIntent;
import io.camunda.zeebe.protocol.record.intent.MessageCorrelationIntent;
import io.camunda.zeebe.protocol.record.intent.MessageIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartCorrelationKeyLockReleaseIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartProcessInstanceRequestIntent;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.protocol.record.intent.ProbeBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProbeIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionRestoreIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessEventIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBusinessIdIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceModificationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceResultIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceReexportIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.RuntimeInstructionIntent;
import io.camunda.zeebe.protocol.record.intent.SecretReferenceIntent;
import io.camunda.zeebe.protocol.record.intent.SignalIntent;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.intent.UsageMetricIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskLookupIntent;
import io.camunda.zeebe.protocol.record.intent.VariableDocumentIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.intent.scaling.ScaleIntent;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Applies state changes from events to the {@link MutableProcessingState}.
 *
 * <p>Finds the correct {@link TypedEventApplier} and delegates.
 */
public final class EventAppliers implements EventApplier {

  public static final TypedEventApplier<Intent, RecordValue> NOOP_EVENT_APPLIER =
      (key, value) -> {};

  private final Map<Intent, Map<Integer, TypedEventApplier>> mapping = new HashMap<>();

  /** The capability that an applier version needs, if any. Ungated versions have no entry. */
  private final Map<Intent, Map<Integer, CapabilityCatalog>> capabilities = new HashMap<>();

  /**
   * Answers which capabilities are enabled. Every capability is enabled until a gate is given,
   * which is the case for appliers that are only used to replay or in tests.
   */
  private EngineCapabilityGate capabilityGate = EngineCapabilityGate.noop();

  /**
   * Registers the appliers and gives the gate that tells which applier versions can be written. The
   * gate is given here, not at construction, because the engine creates the appliers before the
   * context that carries the gate.
   */
  public EventAppliers registerEventAppliers(
      final MutableProcessingState state, final EngineCapabilityGate capabilityGate) {
    this.capabilityGate = capabilityGate;
    return registerEventAppliers(state);
  }

  public EventAppliers registerEventAppliers(final MutableProcessingState state) {
    registerProcessInstanceEventAppliers(state);
    registerProcessInstanceCreationAppliers(state);
    registerProcessInstanceModificationAppliers(state);
    registerProcessInstanceMigrationAppliers();
    registerProcessInstanceBusinessIdAppliers(state);
    registerBufferedCommandAppliers(state);
    register(ProcessInstanceResultIntent.COMPLETED, NOOP_EVENT_APPLIER);
    register(ProcessInstanceBatchIntent.ACTIVATED, NOOP_EVENT_APPLIER);
    register(ProcessInstanceBatchIntent.TERMINATED, NOOP_EVENT_APPLIER);
    register(ElementInstanceWalkIntent.SUSPENDED, NOOP_EVENT_APPLIER);

    registerProcessAppliers(state);
    register(ErrorIntent.CREATED, new ErrorCreatedApplier(state.getBannedInstanceState()));
    registerDeploymentAppliers(state);

    registerMessageAppliers(state);
    registerMessageCorrelationAppliers(state);
    registerMessageSubscriptionAppliers(state);
    registerMessageStartEventSubscriptionAppliers(state);
    registerMessageStartProcessInstanceRequestAppliers(state);
    registerMessageStartCorrelationKeyLockReleaseAppliers(state);

    registerJobIntentEventAppliers(state);
    registerVariableEventAppliers(state);
    register(JobBatchIntent.ACTIVATED, new JobBatchActivatedApplier(state));
    registerIncidentEventAppliers(state);
    registerProcessMessageSubscriptionEventAppliers(state);
    registerTimeEventAppliers(state);
    registerProcessEventAppliers(state);

    registerDecisionAppliers(state);
    registerDecisionRequirementsAppliers(state);
    registerDecisionEvaluationAppliers(state);

    registerFormAppliers(state);

    registerResourceAppliers(state);

    registerUserTaskAppliers(state);
    registerUserTaskLookupAppliers();

    registerCaseAppliers(state);

    registerSignalAppliers(state);

    registerCompensationSubscriptionApplier(state);

    registerCommandDistributionAppliers(state);
    registerEscalationAppliers();
    registerResourceDeletionAppliers();

    registerAdHocSubProcessInstructionAppliers(state);

    registerUserAppliers(state);
    registerAuthorizationAppliers(state);
    registerClockAppliers(state);
    registerRoleAppliers(state);
    registerGroupAppliers(state);
    registerScalingAppliers(state);
    registerTenantAppliers(state);
    registerMappingRuleAppliers(state);
    registerBatchOperationAppliers(state);
    registerIdentitySetupAppliers();
    registerAsyncRequestAppliers(state);
    registerUsageMetricsAppliers(state);
    registerMultiInstanceAppliers(state);
    registerClusterVariableEventAppliers(state);
    registerHistoryDeletionAppliers();
    registerConditionalSubscriptionAppliers(state);
    registerConditionalEvaluationAppliers();
    registerExpressionEvaluationEventAppliers();
    registerGlobalListenersEventAppliers(state);
    registerJobMetricsBatchEventAppliers(state);
    registerAgentInstanceEventAppliers(state);
    registerAgentHistoryEventAppliers(state);
    registerAgentHistoryBatchEventAppliers(state);
    registerAgentDefinitionEventAppliers(state);
    registerSecretReferenceEventAppliers(state);
    registerProcessDefinitionRestoreAppliers(state);
    registerPolicyUpdateAppliers(state);
    registerProbeAppliers(state);
    registerProcessDefinitionSuspensionAppliers(state);
    registerClusterBehaviorAppliers(state);
    return this;
  }

  private void registerSecretReferenceEventAppliers(final MutableProcessingState state) {
    register(
        SecretReferenceIntent.RESOLUTION_REQUESTED,
        new SecretReferenceResolutionRequestedApplier(
            state.getSecretReferenceState(), state.getJobState()));
    register(
        SecretReferenceIntent.RESOLUTION_REQUESTED,
        2,
        new SecretReferenceResolutionRequestedV2Applier(
            state.getSecretReferenceState(), state.getJobState(), state.getProbeState()));
    register(
        SecretReferenceIntent.RESOLUTION_COMPLETED,
        new SecretReferenceResolutionCompletedApplier(state.getSecretReferenceState()));
    register(
        SecretReferenceIntent.RESOLUTION_COMPLETED,
        2,
        new SecretReferenceResolutionCompletedV2Applier(
            state.getSecretReferenceState(), state.getProbeState()));
    register(
        SecretReferenceIntent.RESOLUTION_FAILED,
        new SecretReferenceResolutionFailedApplier(state.getSecretReferenceState()));
    register(
        SecretReferenceIntent.BATCH_JOBS_REACTIVATED,
        new SecretReferenceBatchJobsReactivatedApplier(state));
    register(
        SecretReferenceIntent.BATCH_INCIDENTS_CREATED,
        new SecretReferenceBatchIncidentsCreatedApplier(state.getSecretReferenceState()));
  }

  private void registerPolicyUpdateAppliers(final MutableProcessingState state) {
    register(
        PolicyUpdateIntent.CHUNK_APPENDED,
        new PolicyUpdateChunkAppendedApplier(
            state.getPolicyUpdateState(), state.getHubEventState()));
    register(
        PolicyUpdateIntent.CHUNK_APPLIED,
        new PolicyUpdateChunkAppliedApplier(state.getHubEventState()));
    register(
        PolicyUpdateIntent.VERSION_COMMITTED,
        new PolicyUpdateVersionCommittedApplier(
            state.getPolicyState(), state.getPolicyUpdateState(), state.getHubEventState()));
    register(
        PolicyUpdateIntent.CANCELED,
        new PolicyUpdateCanceledApplier(state.getPolicyUpdateState(), state.getHubEventState()));
    register(
        PolicyUpdateIntent.FAILED,
        new PolicyUpdateFailedApplier(state.getPolicyUpdateState(), state.getHubEventState()));
    register(
        PolicyUpdateIntent.REJECTED,
        new PolicyUpdateRejectedApplier(state.getPolicyUpdateState(), state.getHubEventState()));
  }

  private void registerProbeAppliers(final MutableProcessingState state) {
    register(ProbeIntent.CREATED, new ProbeCreatedApplier(state.getProbeState()));
    register(ProbeIntent.TIMED_OUT, new ProbeEndedApplier(state.getProbeState()));
    register(ProbeIntent.YIELDED, new ProbeYieldedApplier(state.getProbeState()));
    register(ProbeIntent.ANSWERED, new ProbeEndedApplier(state.getProbeState()));
    register(ProbeBatchIntent.ACTIVATED, new ProbeBatchActivatedApplier(state.getProbeState()));
    register(ProbeIntent.CANCELED, new ProbeEndedApplier(state.getProbeState()));
  }

  private void registerProcessDefinitionSuspensionAppliers(final MutableProcessingState state) {
    register(ProcessDefinitionSuspensionIntent.SUSPENDED, NOOP_EVENT_APPLIER);
    register(ProcessDefinitionSuspensionIntent.RESUMED, NOOP_EVENT_APPLIER);
  }

  private void registerClusterBehaviorAppliers(final MutableProcessingState state) {
    register(
        ClusterBehaviorIntent.COMMITTED,
        new ClusterBehaviorCommittedApplier(state.getClusterBehaviorState()));
  }

  private void registerProcessDefinitionRestoreAppliers(final MutableProcessingState state) {
    register(
        ProcessDefinitionRestoreIntent.STARTED,
        new ProcessDefinitionRestoreStartedApplier(state.getProcessState()));
    register(
        ProcessDefinitionRestoreIntent.RESTORED,
        new ProcessDefinitionRestoredApplier(state.getProcessState()));
    register(ProcessDefinitionRestoreIntent.FINISHED, NOOP_EVENT_APPLIER);
  }

  private void registerAgentHistoryEventAppliers(final MutableProcessingState state) {
    register(AgentHistoryIntent.CREATED, new AgentHistoryCreatedApplier(state));
    register(AgentHistoryIntent.CREATED, 2, new AgentHistoryCreatedV2Applier(state));
    register(AgentHistoryIntent.COMMITTED, new AgentHistoryCommittedApplier(state));
    register(AgentHistoryIntent.DISCARDED, new AgentHistoryDiscardedApplier(state));
  }

  private void registerAgentHistoryBatchEventAppliers(final MutableProcessingState state) {
    register(
        AgentHistoryBatchIntent.CLEANED,
        new AgentHistoryBatchCleanedApplier(state.getAgentHistoryState()));
  }

  private void registerAgentDefinitionEventAppliers(final MutableProcessingState state) {
    register(
        AgentDefinitionIntent.CREATED,
        new AgentDefinitionCreatedApplier(state.getAgentDefinitionState()));
    register(
        AgentDefinitionIntent.DELETED,
        new AgentDefinitionDeletedApplier(state.getAgentDefinitionState()));
  }

  private void registerAgentInstanceEventAppliers(final MutableProcessingState state) {
    register(
        AgentInstanceIntent.CREATED,
        new AgentInstanceCreatedApplier(
            state.getAgentInstanceState(), state.getElementInstanceState()));
    register(
        AgentInstanceIntent.UPDATED,
        1,
        new AgentInstanceUpdatedV1Applier(
            state.getAgentInstanceState(), state.getElementInstanceState()));
    register(
        AgentInstanceIntent.UPDATED,
        2,
        new AgentInstanceUpdatedV2Applier(
            state.getAgentInstanceState(), state.getElementInstanceState()));
    register(
        AgentInstanceIntent.COMPLETED,
        new AgentInstanceCompletedApplier(state.getAgentInstanceState()));
    register(
        AgentInstanceIntent.MIGRATED,
        new AgentInstanceMigratedApplier(state.getAgentInstanceState()));
  }

  private void registerJobMetricsBatchEventAppliers(final MutableProcessingState state) {
    register(JobMetricsBatchIntent.EXPORTED, new JobMetricsBatchExportedApplier(state));
  }

  private void registerExpressionEvaluationEventAppliers() {
    register(ExpressionIntent.EVALUATED, NOOP_EVENT_APPLIER);
  }

  private void registerConditionalSubscriptionAppliers(final MutableProcessingState state) {
    register(
        ConditionalSubscriptionIntent.CREATED,
        new ConditionalSubscriptionCreatedApplier(state.getConditionalSubscriptionState()));
    register(
        ConditionalSubscriptionIntent.TRIGGERED,
        new ConditionalSubscriptionTriggeredApplier(state.getConditionalSubscriptionState()));
    register(
        ConditionalSubscriptionIntent.DELETED,
        new ConditionalSubscriptionDeletedApplier(state.getConditionalSubscriptionState()));
    register(
        ConditionalSubscriptionIntent.MIGRATED,
        new ConditionalSubscriptionMigratedApplier(state.getConditionalSubscriptionState()));
  }

  private void registerGlobalListenersEventAppliers(final MutableProcessingState state) {
    register(GlobalListenerBatchIntent.CONFIGURED, new GlobalListenerBatchConfiguredApplier(state));
    register(GlobalListenerIntent.CREATED, new GlobalListenerCreatedApplier(state));
    register(GlobalListenerIntent.UPDATED, new GlobalListenerUpdatedApplier(state));
    register(GlobalListenerIntent.DELETED, new GlobalListenerDeletedApplier(state));
  }

  private void registerClusterVariableEventAppliers(final MutableProcessingState state) {
    register(
        ClusterVariableIntent.CREATED,
        new ClusterVariableCreatedApplier(state.getClusterVariableState()));
    register(
        ClusterVariableIntent.UPDATED,
        new ClusterVariableUpdatedApplier(state.getClusterVariableState()));
    register(
        ClusterVariableIntent.DELETED,
        new ClusterVariableDeletedApplier(state.getClusterVariableState()));
  }

  private void registerMultiInstanceAppliers(final MutableProcessingState state) {
    register(
        MultiInstanceIntent.INPUT_COLLECTION_EVALUATED,
        new MultiInstanceInputCollectionEvaluatedApplier(state.getMultiInstanceState()));
  }

  private void registerUsageMetricsAppliers(final MutableProcessingState state) {
    register(UsageMetricIntent.EXPORTED, new UsageMetricsExportedApplier(state));
  }

  private void registerProcessAppliers(final MutableProcessingState state) {
    register(ProcessIntent.CREATED, 1, new ProcessCreatedV1Applier(state));
    register(ProcessIntent.CREATED, 2, new ProcessCreatedV2Applier(state));
    register(ProcessIntent.DELETING, new ProcessDeletingApplier(state));
    register(ProcessIntent.DELETED, 1, new ProcessDeletedV1Applier(state));
    register(ProcessIntent.DELETED, 2, new ProcessDeletedV2Applier(state));
    register(ProcessIntent.DRAINING, new ProcessDrainingApplier(state));
    register(ProcessIntent.DELETE_COMPLETED, new ProcessDeleteCompletedApplier(state));
    register(ProcessIntent.FULLY_DELETED, NOOP_EVENT_APPLIER);
    register(ProcessIntent.SUSPENDED, new ProcessSuspendedApplier(state.getProcessState()));
    register(ProcessIntent.RESUMED, new ProcessResumedApplier(state.getProcessState()));
  }

  private void registerTimeEventAppliers(final MutableProcessingState state) {
    register(TimerIntent.CREATED, new TimerCreatedApplier(state.getTimerState()));
    register(TimerIntent.CREATED, 2, new TimerCreatedV2Applier(state.getTimerState()));
    register(TimerIntent.CREATED, 3, new TimerCreatedV3Applier(state.getTimerState()));
    register(TimerIntent.CANCELED, new TimerCancelledApplier(state.getTimerState()));
    register(TimerIntent.TRIGGERED, new TimerTriggeredApplier(state.getTimerState()));
    register(TimerIntent.MIGRATED, new TimerInstanceMigratedApplier(state.getTimerState()));
    register(TimerIntent.SUSPENDED, new TimerSuspendedApplier(state.getTimerState()));
    register(TimerIntent.RESUMED, new TimerResumedApplier(state.getTimerState()));
  }

  private void registerDeploymentAppliers(final MutableProcessingState state) {
    register(DeploymentDistributionIntent.DISTRIBUTING, new DeploymentDistributionApplier(state));
    register(
        DeploymentDistributionIntent.COMPLETED,
        new DeploymentDistributionCompletedApplier(state.getDeploymentState()));

    register(
        DeploymentIntent.CREATED, 1, new DeploymentCreatedV1Applier(state.getDeploymentState()));
    register(DeploymentIntent.CREATED, 2, NOOP_EVENT_APPLIER);
    register(
        DeploymentIntent.CREATED, 3, new DeploymentCreatedV3Applier(state.getDeploymentState()));
    register(
        DeploymentIntent.DISTRIBUTED,
        new DeploymentDistributedApplier(state.getProcessState(), state.getDecisionState()));
    register(
        DeploymentIntent.FULLY_DISTRIBUTED,
        new DeploymentFullyDistributedApplier(state.getDeploymentState()));
    register(DeploymentIntent.RECONSTRUCTED, new DeploymentReconstructedApplier(state));
    register(
        DeploymentIntent.RECONSTRUCTED_ALL,
        new DeploymentReconstructedAllApplier(state.getDeploymentState()));
  }

  private void registerVariableEventAppliers(final MutableProcessingState state) {
    final var variableState = state.getVariableState();
    final var variableApplier = new VariableApplier(variableState);
    register(VariableIntent.CREATED, variableApplier);
    register(VariableIntent.UPDATED, variableApplier);
    register(VariableIntent.MIGRATED, new VariableMigratedApplier());
    register(VariableDocumentIntent.UPDATING, new VariableDocumentUpdatingApplier(variableState));
    register(VariableDocumentIntent.UPDATED, new VariableDocumentUpdatedApplier(variableState));
    register(
        VariableDocumentIntent.UPDATE_DENIED,
        new VariableDocumentUpdateDeniedApplier(variableState));
  }

  private void registerProcessInstanceEventAppliers(final MutableProcessingState state) {
    final var elementInstanceState = state.getElementInstanceState();
    final var eventScopeInstanceState = state.getEventScopeInstanceState();
    final var processState = state.getProcessState();
    final var variableState = state.getVariableState();
    final var bufferedStartMessageEventStateApplier =
        new BufferedStartMessageEventStateApplier(processState, state.getMessageState());
    final var multiInstanceState = state.getMultiInstanceState();

    register(
        ProcessInstanceIntent.ELEMENT_ACTIVATING,
        1,
        new ProcessInstanceElementActivatingV1Applier(
            elementInstanceState, processState, eventScopeInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_ACTIVATING,
        2,
        new ProcessInstanceElementActivatingV2Applier(
            elementInstanceState, processState, eventScopeInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_ACTIVATING,
        3,
        new ProcessInstanceElementActivatingV3Applier(
            elementInstanceState, processState, eventScopeInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_ACTIVATED,
        new ProcessInstanceElementActivatedApplier(elementInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_COMPLETING,
        new ProcessInstanceElementCompletingApplier(elementInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_COMPLETED,
        1,
        new ProcessInstanceElementCompletedV1Applier(
            elementInstanceState,
            eventScopeInstanceState,
            variableState,
            processState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier));
    register(
        ProcessInstanceIntent.ELEMENT_COMPLETED,
        2,
        new ProcessInstanceElementCompletedV2Applier(
            elementInstanceState,
            eventScopeInstanceState,
            variableState,
            processState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier));
    register(
        ProcessInstanceIntent.ELEMENT_COMPLETED,
        3,
        new ProcessInstanceElementCompletedV3Applier(
            elementInstanceState,
            eventScopeInstanceState,
            variableState,
            processState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier));
    register(
        ProcessInstanceIntent.ELEMENT_TERMINATING,
        new ProcessInstanceElementTerminatingApplier(elementInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_TERMINATED,
        1,
        new ProcessInstanceElementTerminatedV1Applier(
            elementInstanceState,
            eventScopeInstanceState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier));
    register(
        ProcessInstanceIntent.ELEMENT_TERMINATED,
        2,
        new ProcessInstanceElementTerminatedV2Applier(
            elementInstanceState,
            eventScopeInstanceState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier));
    register(
        ProcessInstanceIntent.ELEMENT_TERMINATED,
        3,
        new ProcessInstanceElementTerminatedV3Applier(
            elementInstanceState,
            eventScopeInstanceState,
            multiInstanceState,
            bufferedStartMessageEventStateApplier,
            state.getSuspensionState()));
    register(
        ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN,
        new ProcessInstanceSequenceFlowTakenApplier(elementInstanceState, processState));
    register(
        ProcessInstanceIntent.SEQUENCE_FLOW_DELETED,
        new ProcessInstanceSequenceFlowDeletedApplier(elementInstanceState, processState));
    register(
        ProcessInstanceIntent.ELEMENT_MIGRATED,
        1,
        new ProcessInstanceElementMigratedV1Applier(elementInstanceState));
    register(
        ProcessInstanceIntent.ELEMENT_MIGRATED,
        2,
        new ProcessInstanceElementMigratedV2Applier(
            elementInstanceState, processState, state.getMessageState()));
    register(
        ProcessInstanceIntent.ELEMENT_MIGRATED,
        3,
        new ProcessInstanceElementMigratedV3Applier(
            elementInstanceState, processState, state.getMessageState()));
    register(
        ProcessInstanceIntent.ELEMENT_MIGRATED,
        4,
        new ProcessInstanceElementMigratedV4Applier(
            elementInstanceState, processState, state.getMessageState()));
    register(
        ProcessInstanceIntent.ELEMENT_MIGRATED,
        5,
        new ProcessInstanceElementMigratedV5Applier(
            elementInstanceState, processState, state.getMessageState()));
    register(
        ProcessInstanceIntent.ANCESTOR_MIGRATED,
        new ProcessInstanceAncestorMigratedApplier(elementInstanceState));
    register(
        RuntimeInstructionIntent.INTERRUPTED,
        new RuntimeInstructionInterruptedApplier(elementInstanceState));
    register(ProcessInstanceIntent.CANCELING, NOOP_EVENT_APPLIER);
    register(
        ProcessInstanceIntent.RESUMING,
        new ProcessInstanceResumingApplier(state.getSuspensionState()));
    register(
        ProcessInstanceIntent.RESUMED,
        new ProcessInstanceResumedApplier(state.getSuspensionState()));
    register(
        ProcessInstanceIntent.SUSPENDING,
        new ProcessInstanceSuspendingApplier(state.getSuspensionState()));
    register(
        ProcessInstanceIntent.SUSPENDED,
        new ProcessInstanceSuspendedApplier(state.getSuspensionState()));
  }

  private void registerProcessInstanceCreationAppliers(final MutableProcessingState state) {
    final var processState = state.getProcessState();
    final var elementInstanceState = state.getElementInstanceState();
    final var usageMetricState = state.getUsageMetricState();

    register(
        ProcessInstanceCreationIntent.CREATED,
        1,
        new ProcessInstanceCreationCreatedV1Applier(processState, elementInstanceState));
    register(
        ProcessInstanceCreationIntent.CREATED,
        2,
        new ProcessInstanceCreationCreatedV2Applier(
            processState, elementInstanceState, usageMetricState));
    register(
        ProcessInstanceCreationIntent.CREATED,
        3,
        new ProcessInstanceCreationCreatedV3Applier(
            processState, elementInstanceState, usageMetricState));
  }

  private void registerProcessInstanceModificationAppliers(final MutableProcessingState state) {
    register(
        ProcessInstanceModificationIntent.MODIFIED,
        new ProcessInstanceModifiedEventApplier(
            state.getElementInstanceState(), state.getProcessState()));
  }

  private void registerProcessInstanceMigrationAppliers() {
    register(ProcessInstanceMigrationIntent.MIGRATED, NOOP_EVENT_APPLIER);
  }

  private void registerProcessInstanceBusinessIdAppliers(final MutableProcessingState state) {
    register(
        ProcessInstanceBusinessIdIntent.ASSIGNED,
        1,
        new ProcessInstanceBusinessIdAssignedV1Applier(state.getElementInstanceState()));
  }

  private void registerBufferedCommandAppliers(final MutableProcessingState state) {
    final var suspensionState = state.getSuspensionState();
    register(BufferedCommandIntent.BUFFERED, new BufferedCommandBufferedApplier(suspensionState));
    register(BufferedCommandIntent.DRAINED, new BufferedCommandDrainedApplier(suspensionState));
  }

  private void registerJobIntentEventAppliers(final MutableProcessingState state) {
    register(JobIntent.CANCELED, 1, new JobCanceledV1Applier(state));
    register(JobIntent.CANCELED, 2, new JobCanceledV2Applier(state));
    register(JobIntent.CANCELED, 3, new JobCanceledV3Applier(state));
    register(JobIntent.CANCELED, 4, new JobCanceledV4Applier(state));
    register(JobIntent.COMPLETED, 1, new JobCompletedV1Applier(state));
    register(JobIntent.COMPLETED, 2, new JobCompletedV2Applier(state));
    register(JobIntent.COMPLETED, 3, new JobCompletedV3Applier(state));
    register(JobIntent.COMPLETED, 4, new JobCompletedV4Applier(state));
    register(JobIntent.CREATED, 1, new JobCreatedV1Applier(state));
    register(JobIntent.CREATED, 2, new JobCreatedV2Applier(state));
    register(JobIntent.CREATED, 3, new JobCreatedV3Applier(state));
    register(JobIntent.ERROR_THROWN, 1, new JobErrorThrownV1Applier(state));
    register(JobIntent.ERROR_THROWN, 2, new JobErrorThrownV2Applier(state));
    register(JobIntent.ERROR_THROWN, 3, new JobErrorThrownV3Applier(state));
    register(JobIntent.FAILED, 1, new JobFailedV1Applier(state));
    register(JobIntent.FAILED, 2, new JobFailedV2Applier(state));
    register(JobIntent.FAILED, 3, new JobFailedV3Applier(state));
    register(JobIntent.YIELDED, 1, new JobYieldedApplier(state));
    register(JobIntent.YIELDED, 2, new JobYieldedV2Applier(state));
    register(JobIntent.RETRIES_UPDATED, new JobRetriesUpdatedApplier(state));
    register(JobIntent.TIMED_OUT, 1, new JobTimedOutV1Applier(state));
    register(JobIntent.TIMED_OUT, 2, new JobTimedOutV2Applier(state));
    register(JobIntent.TIMED_OUT, 3, new JobTimedOutV3Applier(state));
    register(JobIntent.RECURRED_AFTER_BACKOFF, 1, new JobRecurredApplier(state));
    register(JobIntent.RECURRED_AFTER_BACKOFF, 2, new JobRecurredV2Applier(state));
    register(JobIntent.TIMEOUT_UPDATED, new JobTimeoutUpdatedApplier(state));
    register(JobIntent.UPDATED, 1, new JobUpdatedApplier(state));
    register(JobIntent.UPDATED, 2, NOOP_EVENT_APPLIER);
    register(JobIntent.MIGRATED, new JobMigratedApplier(state));
    register(JobIntent.PRIORITY_UPDATED, new JobPriorityUpdatedApplier(state));
    register(JobIntent.SUSPENDED, new JobSuspendedApplier(state));
    register(JobIntent.RESUMED, new JobResumedApplier(state));
    register(JobIntent.RESUMED, 2, new JobResumedV2Applier(state));
  }

  private void registerMessageAppliers(final MutableProcessingState state) {
    register(MessageIntent.PUBLISHED, new MessagePublishedApplier(state.getMessageState()));
    register(MessageIntent.EXPIRED, 1, new MessageExpiredApplier(state.getMessageState()));
    register(
        MessageIntent.EXPIRED,
        2,
        new MessageExpiredV2Applier(
            state.getMessageState(), state.getMessageStartProcessInstanceAskState()));
  }

  private void registerMessageCorrelationAppliers(final MutableProcessingState state) {
    register(MessageCorrelationIntent.CORRELATING, new MessageCorrelationCorrelatingApplier(state));
    register(MessageCorrelationIntent.CORRELATED, new MessageCorrelationCorrelatedApplier(state));
    register(
        MessageCorrelationIntent.NOT_CORRELATED, new MessageCorrelationNotCorrelatedApplier(state));
  }

  private void registerUserAppliers(final MutableProcessingState state) {
    register(UserIntent.CREATED, new UserCreatedApplier(state.getUserState()));
    register(UserIntent.UPDATED, new UserUpdatedApplier(state.getUserState()));
    register(UserIntent.DELETED, new UserDeletedApplier(state));
    register(UserIntent.INITIAL_ADMIN_CREATED, NOOP_EVENT_APPLIER);
  }

  private void registerMessageSubscriptionAppliers(final MutableProcessingState state) {
    register(
        MessageSubscriptionIntent.CREATED,
        new MessageSubscriptionCreatedApplier(state.getMessageSubscriptionState()));
    register(
        MessageSubscriptionIntent.CORRELATING,
        new MessageSubscriptionCorrelatingApplier(
            state.getMessageSubscriptionState(), state.getMessageState()));
    register(
        MessageSubscriptionIntent.CORRELATED,
        new MessageSubscriptionCorrelatedApplier(state.getMessageSubscriptionState()));
    register(
        MessageSubscriptionIntent.REJECTED,
        new MessageSubscriptionRejectedApplier(
            state.getMessageState(), state.getMessageSubscriptionState()));
    register(
        MessageSubscriptionIntent.REJECTED,
        2,
        new MessageSubscriptionRejectedV2Applier(
            state.getMessageState(), state.getMessageSubscriptionState()));
    register(
        MessageSubscriptionIntent.DELETED,
        new MessageSubscriptionDeletedApplier(state.getMessageSubscriptionState()));
    register(
        MessageSubscriptionIntent.MIGRATED,
        new MessageSubscriptionMigratedApplier(state.getMessageSubscriptionState()));
  }

  private void registerConditionalEvaluationAppliers() {
    register(ConditionalEvaluationIntent.EVALUATED, NOOP_EVENT_APPLIER);
  }

  private void registerMessageStartEventSubscriptionAppliers(final MutableProcessingState state) {
    register(
        MessageStartEventSubscriptionIntent.CREATED,
        new MessageStartEventSubscriptionCreatedApplier(
            state.getMessageStartEventSubscriptionState()));
    register(
        MessageStartEventSubscriptionIntent.CORRELATED,
        new MessageStartEventSubscriptionCorrelatedApplier(state.getMessageState()));
    register(
        MessageStartEventSubscriptionIntent.DELETED,
        new MessageStartEventSubscriptionDeletedApplier(
            state.getMessageStartEventSubscriptionState()));
  }

  /**
   * Appliers for the cross-partition {@code MessageStartProcessInstanceRequest} handshake. All
   * intents were introduced together with this feature, so each starts at a single V1 applier.
   * {@code STARTED} additionally has a V2 that persists the storage ordinal on the dedup entry; V1
   * stays registered to replay {@code STARTED} events written before the ordinal existed.
   *
   * <ul>
   *   <li>{@code REQUESTED}: acknowledgement event with no state effect.
   *   <li>{@code STARTED}: applied on {@code P_B} on cache miss + success; records the {@code
   *       (processDefinitionKey, messageKey) → processInstanceKey} dedup entry that lets retries
   *       from {@code P_K} be re-replied without a second activation. Also applied on {@code P_K}
   *       when the success reply is processed; removes the pending-ask entry so the scheduler stops
   *       retrying.
   *   <li>{@code UNIQUENESS_REJECTED}: applied on {@code P_K} when the rejection reply is
   *       processed; backs the pending-ask entry off (increments its rejection count, keeps it) so
   *       the scheduler re-sends it under exponential back-off until the holder frees the {@code
   *       businessId} or the buffered message expires.
   *   <li>{@code NO_SUBSCRIPTION_REJECTED}: applied on {@code P_K} when the rejection reply is
   *       processed; backs the pending-ask entry off (increments its rejection count, keeps it) so
   *       the scheduler re-sends it under exponential back-off until the subscription reaches
   *       {@code P_B} or the buffered message expires.
   *   <li>{@code EXPIRED_REJECTED}: applied on {@code P_K} when the TTL-gated expiry guard's
   *       rejection reply is processed; backs the pending-ask entry off (does not remove it —
   *       removal stays owned by {@code P_K}'s message-expiry path).
   *   <li>{@code EXPIRED_DEDUP_DELETED}: removes a dedup entry after its post-completion expired
   *       dedup entry window has passed; emitted by the scheduled sweep.
   * </ul>
   *
   * <p>All three rejection intents ({@code UNIQUENESS_REJECTED}, {@code NO_SUBSCRIPTION_REJECTED},
   * {@code EXPIRED_REJECTED}) share the same {@code askState.backOff(...)} semantics: the pending
   * ask is kept with an incremented rejection count, never removed. Ask removal is owned
   * exclusively by success ({@code STARTED}) and by {@code P_K}'s message-expiry path, which drops
   * the buffered message and its ask at the message TTL.
   */
  private void registerMessageStartProcessInstanceRequestAppliers(
      final MutableProcessingState state) {
    register(
        MessageStartProcessInstanceRequestIntent.REQUESTED,
        new MessageStartProcessInstanceRequestedV1Applier(
            state.getPartitionId(), state.getMessageStartProcessInstanceAskState()));
    register(
        MessageStartProcessInstanceRequestIntent.STARTED,
        new MessageStartProcessInstanceStartedV1Applier(
            state.getMessageStartProcessInstanceDedupState(),
            state.getMessageStartProcessInstanceAskState(),
            state.getMessageState(),
            state.getPartitionId()));
    register(
        MessageStartProcessInstanceRequestIntent.STARTED,
        2,
        new MessageStartProcessInstanceStartedV2Applier(
            state.getMessageStartProcessInstanceDedupState(),
            state.getMessageStartProcessInstanceAskState(),
            state.getMessageState(),
            state.getPartitionId()));
    register(
        MessageStartProcessInstanceRequestIntent.EXPIRED_DEDUP_DELETED,
        new MessageStartProcessInstanceExpiredDedupDeletedV1Applier(
            state.getMessageStartProcessInstanceDedupState()));
    register(
        MessageStartProcessInstanceRequestIntent.UNIQUENESS_REJECTED,
        new MessageStartProcessInstanceUniquenessRejectedV1Applier(
            state.getMessageStartProcessInstanceAskState()));
    register(
        MessageStartProcessInstanceRequestIntent.NO_SUBSCRIPTION_REJECTED,
        new MessageStartProcessInstanceNoSubscriptionRejectedV1Applier(
            state.getMessageStartProcessInstanceAskState()));
    register(
        MessageStartProcessInstanceRequestIntent.EXPIRED_REJECTED,
        new MessageStartProcessInstanceExpiredRejectedV1Applier(
            state.getMessageStartProcessInstanceAskState()));
  }

  /**
   * Appliers for the cross-partition correlation-key lock release. The release is normally pushed
   * by {@code P_B} on holder completion; these query/reconciliation intents are the backstop half.
   * Both event intents are introduced together with this feature and have no prior stream history,
   * so a single V1 applier per intent is sufficient.
   *
   * <ul>
   *   <li>{@code QUERIED}: acknowledgement event on {@code P_B} with no state effect.
   *   <li>{@code RELEASED}: applied on {@code P_K} for each holder reported gone; removes the
   *       active process-instance lock and the cross-partition lock marker for that correlation
   *       key. The buffered-message pick-up is not done here but in the RELEASE command processor.
   *   <li>{@code PUSHED}: applied on {@code P_B} when a holder completes/terminates and its {@code
   *       RELEASE} was pushed to {@code P_K}; drops the holder-origin entry {@code P_B} kept for
   *       it.
   * </ul>
   */
  private void registerMessageStartCorrelationKeyLockReleaseAppliers(
      final MutableProcessingState state) {
    register(MessageStartCorrelationKeyLockReleaseIntent.QUERIED, NOOP_EVENT_APPLIER);
    register(
        MessageStartCorrelationKeyLockReleaseIntent.RELEASED,
        new MessageStartCorrelationKeyLockReleaseReleasedV1Applier(state.getMessageState()));
    register(
        MessageStartCorrelationKeyLockReleaseIntent.PUSHED,
        new MessageStartCorrelationKeyLockReleasePushedV1Applier(state.getMessageState()));
  }

  private void registerIncidentEventAppliers(final MutableProcessingState state) {
    register(
        IncidentIntent.CREATED,
        1,
        new IncidentCreatedApplier(state.getIncidentState(), state.getJobState()));
    register(
        IncidentIntent.CREATED,
        2,
        new IncidentCreatedV2Applier(state.getIncidentState(), state.getJobState()));
    register(
        IncidentIntent.RESOLVED,
        1,
        new IncidentResolvedV1Applier(
            state.getIncidentState(), state.getJobState(), state.getElementInstanceState()));
    register(
        IncidentIntent.RESOLVED,
        2,
        new IncidentResolvedV2Applier(
            state.getIncidentState(), state.getJobState(), state.getElementInstanceState()));
    register(
        IncidentIntent.RESOLVED,
        3,
        new IncidentResolvedV3Applier(
            state.getIncidentState(), state.getJobState(), state.getElementInstanceState()));
    register(
        IncidentIntent.RESOLVED,
        4,
        new IncidentResolvedV4Applier(
            state.getIncidentState(), state.getJobState(), state.getElementInstanceState()));
    register(IncidentIntent.MIGRATED, new IncidentMigratedApplier(state.getIncidentState()));
  }

  private void registerProcessMessageSubscriptionEventAppliers(final MutableProcessingState state) {
    final MutableProcessMessageSubscriptionState subscriptionState =
        state.getProcessMessageSubscriptionState();

    register(
        ProcessMessageSubscriptionIntent.CREATING,
        new ProcessMessageSubscriptionCreatingApplier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.CREATING,
        2,
        new ProcessMessageSubscriptionCreatingV2Applier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.CREATED,
        new ProcessMessageSubscriptionCreatedApplier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.CORRELATED,
        new ProcessMessageSubscriptionCorrelatedApplier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.DELETING,
        new ProcessMessageSubscriptionDeletingApplier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.DELETED,
        new ProcessMessageSubscriptionDeletedApplier(subscriptionState));
    register(
        ProcessMessageSubscriptionIntent.MIGRATED,
        new ProcessMessageSubscriptionMigratedApplier(subscriptionState));
  }

  private void registerProcessEventAppliers(final MutableProcessingState state) {
    register(
        ProcessEventIntent.TRIGGERING,
        1,
        new ProcessEventTriggeringApplier(
            state.getEventScopeInstanceState(),
            state.getElementInstanceState(),
            state.getProcessState()));
    register(
        ProcessEventIntent.TRIGGERING,
        2,
        new ProcessEventTriggeringV2Applier(
            state.getEventScopeInstanceState(),
            state.getElementInstanceState(),
            state.getProcessState(),
            state.getUsageMetricState()));
    register(
        ProcessEventIntent.TRIGGERING,
        3,
        new ProcessEventTriggeringV3Applier(
            state.getEventScopeInstanceState(),
            state.getElementInstanceState(),
            state.getProcessState()));
    register(
        ProcessEventIntent.TRIGGERED,
        new ProcessEventTriggeredApplier(state.getEventScopeInstanceState()));
  }

  private void registerSignalAppliers(final MutableProcessingState state) {
    register(
        SignalSubscriptionIntent.CREATED,
        new SignalSubscriptionCreatedApplier(state.getSignalSubscriptionState()));
    register(
        SignalSubscriptionIntent.DELETED,
        new SignalSubscriptionDeletedApplier(state.getSignalSubscriptionState()));
    register(
        SignalSubscriptionIntent.MIGRATED,
        new SignalSubscriptionMigratedApplier(state.getSignalSubscriptionState()));
    register(SignalIntent.BROADCASTED, NOOP_EVENT_APPLIER);
  }

  private void registerDecisionAppliers(final MutableProcessingState state) {
    register(DecisionIntent.CREATED, 1, new DecisionCreatedV1Applier(state.getDecisionState()));
    register(DecisionIntent.CREATED, 2, new DecisionCreatedV2Applier(state.getDecisionState()));
    register(DecisionIntent.DELETED, new DecisionDeletedApplier(state.getDecisionState()));
  }

  private void registerDecisionRequirementsAppliers(final MutableProcessingState state) {
    register(
        DecisionRequirementsIntent.CREATED,
        new DecisionRequirementsCreatedApplier(state.getDecisionState()));
    register(
        DecisionRequirementsIntent.DELETED,
        new DecisionRequirementsDeletedApplier(state.getDecisionState()));
  }

  private void registerDecisionEvaluationAppliers(final MutableProcessingState state) {
    register(DecisionEvaluationIntent.EVALUATED, 1, NOOP_EVENT_APPLIER);
    register(
        DecisionEvaluationIntent.EVALUATED,
        2,
        new DecisionEvaluationV2Applier(state.getUsageMetricState()));
    register(DecisionEvaluationIntent.FAILED, NOOP_EVENT_APPLIER);
  }

  private void registerFormAppliers(final MutableProcessingState state) {
    register(FormIntent.CREATED, 1, new FormCreatedV1Applier(state.getFormState()));
    register(FormIntent.CREATED, 2, new FormCreatedV2Applier(state.getFormState()));
    register(FormIntent.DELETED, new FormDeletedApplier(state.getFormState()));
  }

  private void registerResourceAppliers(final MutableProcessingState state) {
    register(ResourceIntent.CREATED, new ResourceCreatedApplier(state.getResourceState()));
    register(ResourceIntent.DELETED, new ResourceDeletedApplier(state.getResourceState()));
    register(ResourceIntent.FETCHED, NOOP_EVENT_APPLIER);
    register(ResourceIntent.REEXPORTED, NOOP_EVENT_APPLIER);
    register(
        ResourceReexportIntent.STARTED,
        new ResourceReexportStartedApplier(state.getResourceState()));
    register(ResourceReexportIntent.FINISHED, NOOP_EVENT_APPLIER);
  }

  private void registerUserTaskAppliers(final MutableProcessingState state) {
    register(UserTaskIntent.CREATING, new UserTaskCreatingApplier(state));
    register(UserTaskIntent.CREATING, 2, new UserTaskCreatingV2Applier(state));
    register(UserTaskIntent.CREATING, 3, new UserTaskCreatingV3Applier(state));
    register(UserTaskIntent.CREATED, new UserTaskCreatedApplier(state));
    register(UserTaskIntent.CREATED, 2, new UserTaskCreatedV2Applier(state));
    register(UserTaskIntent.CREATED, 3, new UserTaskCreatedV3Applier(state));
    register(UserTaskIntent.CANCELING, 1, new UserTaskCancelingV1Applier(state));
    register(UserTaskIntent.CANCELING, 2, new UserTaskCancelingV2Applier(state));
    register(UserTaskIntent.CANCELING, 3, new UserTaskCancelingV3Applier(state));
    register(UserTaskIntent.CANCELING, 4, new UserTaskCancelingV4Applier(state));
    register(UserTaskIntent.CANCELED, new UserTaskCanceledApplier(state));
    register(UserTaskIntent.CANCELED, 2, new UserTaskCanceledV2Applier(state));
    register(UserTaskIntent.COMPLETING, 1, new UserTaskCompletingV1Applier(state));
    register(UserTaskIntent.COMPLETING, 2, new UserTaskCompletingV2Applier(state));
    register(UserTaskIntent.COMPLETING, 3, new UserTaskCompletingV3Applier(state));
    register(UserTaskIntent.COMPLETED, 1, new UserTaskCompletedV1Applier(state));
    register(UserTaskIntent.COMPLETED, 2, new UserTaskCompletedV2Applier(state));
    register(UserTaskIntent.COMPLETED, 3, new UserTaskCompletedV3Applier(state));
    register(UserTaskIntent.ASSIGNING, 1, new UserTaskAssigningV1Applier(state));
    register(UserTaskIntent.ASSIGNING, 2, new UserTaskAssigningV2Applier(state));
    register(UserTaskIntent.ASSIGNING, 3, new UserTaskAssigningV3Applier(state));
    register(UserTaskIntent.ASSIGNED, 1, new UserTaskAssignedV1Applier(state));
    register(UserTaskIntent.ASSIGNED, 2, new UserTaskAssignedV2Applier(state));
    register(UserTaskIntent.ASSIGNED, 3, new UserTaskAssignedV3Applier(state));
    register(UserTaskIntent.ASSIGNED, 4, new UserTaskAssignedV4Applier(state));
    register(UserTaskIntent.CLAIMING, 1, new UserTaskClaimingV1Applier(state));
    register(UserTaskIntent.CLAIMING, 2, new UserTaskClaimingV2Applier(state));
    register(UserTaskIntent.UPDATING, 1, new UserTaskUpdatingV1Applier(state));
    register(UserTaskIntent.UPDATING, 2, new UserTaskUpdatingV2Applier(state));
    register(UserTaskIntent.UPDATING, 3, new UserTaskUpdatingV3Applier(state));
    register(UserTaskIntent.UPDATED, 1, new UserTaskUpdatedV1Applier(state));
    register(UserTaskIntent.UPDATED, 2, new UserTaskUpdatedV2Applier(state));
    register(UserTaskIntent.UPDATED, 3, new UserTaskUpdatedV3Applier(state));
    register(UserTaskIntent.MIGRATED, new UserTaskMigratedApplier(state));
    register(UserTaskIntent.CORRECTED, new UserTaskCorrectedApplier(state));
    register(UserTaskIntent.COMPLETION_DENIED, new UserTaskCompletionDeniedApplier(state));
    register(UserTaskIntent.ASSIGNMENT_DENIED, new UserTaskAssignmentDeniedApplier(state));
    register(UserTaskIntent.UPDATE_DENIED, new UserTaskUpdateDeniedApplier(state));
    register(UserTaskIntent.SUSPENDED, new UserTaskSuspendedApplier(state));
    register(UserTaskIntent.RESUMED, new UserTaskResumedApplier(state));
  }

  private void registerUserTaskLookupAppliers() {
    register(UserTaskLookupIntent.FETCHED, NOOP_EVENT_APPLIER);
  }

  private void registerCaseAppliers(final MutableProcessingState state) {
    register(CaseIntent.CREATED, new CaseCreatedApplier(state));
    register(CaseIntent.BUSINESS_ID_ASSIGNED, new CaseBusinessIdAssignedApplier(state));
    register(CaseIntent.SUSPENDED, new CaseSuspendedApplier(state));
    register(CaseIntent.RESUMED, new CaseResumedApplier(state));
    register(CaseIntent.COMPLETED, new CaseCompletedApplier(state));
    register(CaseIntent.TERMINATED, new CaseTerminatedApplier(state));
    register(CaseIntent.MIGRATED, new CaseMigratedApplier(state));
    register(CaseStageIntent.CREATED, new CaseStageCreatedApplier(state));
    register(CaseStageIntent.ACTIVATED, new CaseStageActivatedApplier(state));
    register(CaseStageIntent.COMPLETED, new CaseStageCompletedApplier(state));
    register(CaseStageIntent.TERMINATED, new CaseStageTerminatedApplier(state));
    register(CaseStageIntent.MIGRATED, new CaseStageMigratedApplier(state));
    register(CaseStageIntent.DELETED, new CaseStageDeletedApplier(state));
  }

  private void registerCompensationSubscriptionApplier(
      final MutableProcessingState processingState) {
    register(
        CompensationSubscriptionIntent.CREATED,
        new CompensationSubscriptionCreatedApplier(
            processingState.getCompensationSubscriptionState()));
    register(
        CompensationSubscriptionIntent.TRIGGERED,
        new CompensationSubscriptionTriggeredApplier(
            processingState.getCompensationSubscriptionState()));
    register(
        CompensationSubscriptionIntent.COMPLETED,
        new CompensationSubscriptionCompletedApplier(
            processingState.getCompensationSubscriptionState()));
    register(
        CompensationSubscriptionIntent.DELETED,
        new CompensationSubscriptionDeletedApplier(
            processingState.getCompensationSubscriptionState()));
    register(
        CompensationSubscriptionIntent.MIGRATED,
        new CompensationSubscriptionMigratedApplier(
            processingState.getCompensationSubscriptionState()));
  }

  private void registerCommandDistributionAppliers(final MutableProcessingState state) {
    final var distributionState = state.getDistributionState();
    register(
        CommandDistributionIntent.STARTED,
        1,
        new CommandDistributionStartedApplier(distributionState));
    register(
        CommandDistributionIntent.STARTED,
        2,
        new CommandDistributionStartedV2Applier(distributionState));
    register(
        CommandDistributionIntent.DISTRIBUTING,
        1,
        new CommandDistributionDistributingApplier(distributionState));
    register(
        CommandDistributionIntent.DISTRIBUTING,
        2,
        new CommandDistributionDistributingApplierV2(distributionState));
    register(
        CommandDistributionIntent.ACKNOWLEDGED,
        new CommandDistributionAcknowledgedApplier(distributionState));
    register(
        CommandDistributionIntent.ACKNOWLEDGED,
        2,
        new CommandDistributionAcknowledgedV2Applier(distributionState));
    register(
        CommandDistributionIntent.FINISHED,
        new CommandDistributionFinishedApplier(distributionState));
    register(
        CommandDistributionIntent.FINISHED,
        2,
        new CommandDistributionFinishedV2Applier(distributionState));
    register(
        CommandDistributionIntent.ENQUEUED,
        new CommandDistributionEnqueuedApplier(distributionState));
    register(
        CommandDistributionIntent.CONTINUATION_REQUESTED,
        new CommandDistributionContinuationRequestedApplier(distributionState));
    register(
        CommandDistributionIntent.CONTINUED,
        new CommandDistributionContinuedApplier(distributionState));
    register(
        CommandDistributionIntent.COMPLETED,
        new CommandDistributionCompletedApplier(distributionState));
    register(
        CommandDistributionIntent.PARTITION_COMPLETED,
        new CommandDistributionPartitionCompletedApplier(distributionState));
    register(
        CommandDistributionIntent.COMPLETION_DEFERRED,
        new CommandDistributionCompletionDeferredApplier(distributionState));
    register(
        CommandDistributionIntent.DEFERRAL_COMPLETED,
        new CommandDistributionDeferralCompletedApplier(distributionState));
  }

  private void registerAuthorizationAppliers(final MutableProcessingState state) {
    register(
        AuthorizationIntent.CREATED,
        new AuthorizationCreatedApplier(state.getAuthorizationState()));
    register(
        AuthorizationIntent.DELETED,
        new AuthorizationDeletedApplier(state.getAuthorizationState()));
    register(
        AuthorizationIntent.UPDATED,
        new AuthorizationUpdatedApplier(state.getAuthorizationState()));
  }

  private void registerEscalationAppliers() {
    register(EscalationIntent.ESCALATED, NOOP_EVENT_APPLIER);
    register(EscalationIntent.NOT_ESCALATED, NOOP_EVENT_APPLIER);
  }

  private void registerResourceDeletionAppliers() {
    register(ResourceDeletionIntent.DELETING, NOOP_EVENT_APPLIER);
    register(ResourceDeletionIntent.DELETED, NOOP_EVENT_APPLIER);
  }

  private void registerAdHocSubProcessInstructionAppliers(final MutableProcessingState state) {
    register(AdHocSubProcessInstructionIntent.ACTIVATED, NOOP_EVENT_APPLIER);
    register(
        AdHocSubProcessInstructionIntent.COMPLETED,
        new AdHocSubProcessInstructionCompletedApplier(state.getElementInstanceState()));
  }

  private void registerClockAppliers(final MutableProcessingState state) {
    register(ClockIntent.PINNED, new ClockPinnedApplier(state.getClockState()));
    register(ClockIntent.RESETTED, new ClockResettedApplier(state.getClockState()));
    register(ClockIntent.FETCHED, NOOP_EVENT_APPLIER);
    register(ClockIntent.OFFSETTED, new ClockOffsettedApplier(state.getClockState()));
  }

  private void registerRoleAppliers(final MutableProcessingState state) {
    register(RoleIntent.CREATED, new RoleCreatedApplier(state.getRoleState()));
    register(RoleIntent.UPDATED, new RoleUpdatedApplier(state.getRoleState()));
    register(RoleIntent.ENTITY_ADDED, new RoleEntityAddedApplier(state));
    register(RoleIntent.ENTITY_REMOVED, new RoleEntityRemovedApplier(state));
    register(RoleIntent.DELETED, new RoleDeletedApplier(state.getRoleState()));
  }

  private void registerGroupAppliers(final MutableProcessingState state) {
    register(GroupIntent.CREATED, new GroupCreatedApplier(state.getGroupState()));
    register(GroupIntent.UPDATED, new GroupUpdatedApplier(state.getGroupState()));
    register(GroupIntent.ENTITY_ADDED, new GroupEntityAddedApplier(state));
    register(GroupIntent.ENTITY_REMOVED, new GroupEntityRemovedApplier(state));
    register(GroupIntent.DELETED, new GroupDeletedApplier(state));
  }

  private void registerScalingAppliers(final MutableProcessingState state) {
    register(ScaleIntent.SCALING_UP, new ScalingUpApplier(state.getRoutingState()));
    register(ScaleIntent.SCALED_UP, NOOP_EVENT_APPLIER);
    register(ScaleIntent.STATUS_RESPONSE, NOOP_EVENT_APPLIER);
    register(ScaleIntent.PARTITION_BOOTSTRAPPED, new PartitionBootstrappedApplier(state));
  }

  private void registerTenantAppliers(final MutableProcessingState state) {
    register(TenantIntent.CREATED, new TenantCreatedApplier(state.getTenantState()));
    register(TenantIntent.UPDATED, new TenantUpdatedApplier(state.getTenantState()));
    register(TenantIntent.ENTITY_ADDED, new TenantEntityAddedApplier(state));
    register(TenantIntent.ENTITY_REMOVED, new TenantEntityRemovedApplier(state));
    register(TenantIntent.DELETED, new TenantDeletedApplier(state.getTenantState()));
  }

  private void registerMappingRuleAppliers(final MutableProcessingState state) {
    register(MappingRuleIntent.CREATED, new MappingRuleCreatedApplier(state.getMappingRuleState()));
    register(MappingRuleIntent.DELETED, new MappingRuleDeletedApplier(state.getMappingRuleState()));
    register(MappingRuleIntent.UPDATED, new MappingRuleUpdatedApplier(state.getMappingRuleState()));
  }

  private void registerBatchOperationAppliers(final MutableProcessingState state) {
    register(
        BatchOperationIntent.CREATED,
        1,
        new BatchOperationCreatedV1Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.CREATED,
        2,
        new BatchOperationCreatedV2Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.CREATED,
        3,
        new BatchOperationCreatedV3Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.INITIALIZING,
        new BatchOperationInitializingApplier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.INITIALIZED,
        new BatchOperationInitializedApplier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.FAILED,
        new BatchOperationFailedApplier(state.getBatchOperationState()));

    register(
        BatchOperationChunkIntent.CREATED,
        1,
        new BatchOperationChunkCreatedV1Applier(state.getBatchOperationState()));
    register(
        BatchOperationChunkIntent.CREATED,
        2,
        new BatchOperationChunkCreatedV2Applier(state.getBatchOperationState()));
    register(
        BatchOperationChunkIntent.CREATED,
        3,
        new BatchOperationChunkCreatedV3Applier(state.getBatchOperationState()));
    register(
        BatchOperationExecutionIntent.EXECUTING,
        new BatchOperationExecutingApplier(state.getBatchOperationState()));
    register(BatchOperationExecutionIntent.EXECUTED, NOOP_EVENT_APPLIER);
    register(
        BatchOperationIntent.CANCELED,
        new BatchOperationCanceledApplier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.SUSPENDED,
        new BatchOperationSuspendedV1Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.SUSPENDED,
        2,
        new BatchOperationSuspendedV2Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.RESUMED,
        new BatchOperationResumedV1Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.RESUMED,
        2,
        new BatchOperationResumedV2Applier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.COMPLETED,
        new BatchOperationCompletedApplier(state.getBatchOperationState()));
    register(
        BatchOperationIntent.PARTITION_COMPLETED,
        new BatchOperationPartitionCompletedApplier(
            state.getBatchOperationState(), state.getPartitionId()));
    register(
        BatchOperationIntent.PARTITION_FAILED,
        new BatchOperationPartitionFailedApplier(
            state.getBatchOperationState(), state.getPartitionId()));
  }

  private void registerIdentitySetupAppliers() {
    register(IdentitySetupIntent.INITIALIZED, NOOP_EVENT_APPLIER);
  }

  private void registerAsyncRequestAppliers(final MutableProcessingState state) {
    final var asyncRequestState = state.getAsyncRequestState();
    register(AsyncRequestIntent.RECEIVED, new AsyncRequestReceivedApplier(asyncRequestState));
    register(AsyncRequestIntent.PROCESSED, new AsyncRequestProcessedApplier(asyncRequestState));
  }

  private void registerHistoryDeletionAppliers() {
    register(HistoryDeletionIntent.DELETED, NOOP_EVENT_APPLIER);
  }

  private <I extends Intent> void register(final I intent, final TypedEventApplier<I, ?> applier) {
    register(intent, RecordMetadata.DEFAULT_RECORD_VERSION, applier);
  }

  /**
   * Registers the applier version for an intent and the capability that it needs. The capability is
   * declared here, where the version is registered, and never in the applier class, so that adding
   * or retiring a gate does not edit a released applier.
   *
   * <p>Replay is not gated: {@link #applyState} applies the version of the record whether or not
   * the capability is enabled.
   */
  <I extends Intent> void register(
      final I intent,
      final int version,
      final TypedEventApplier<I, ?> applier,
      final CapabilityCatalog capability) {
    Objects.requireNonNull(capability, "Capability must not be null");
    register(intent, version, applier);
    capabilities.computeIfAbsent(intent, unused -> new HashMap<>()).put(version, capability);
  }

  <I extends Intent> void register(
      final I intent, final int version, final TypedEventApplier<I, ?> applier) {
    Objects.requireNonNull(intent, "Intent must not be null");
    Objects.requireNonNull(applier, "Applier must not be null");
    if (version < 1) {
      throw new IllegalArgumentException("Version must be greater than 0");
    }
    if (!intent.isEvent()) {
      throw new IllegalArgumentException("Only event intents can be registered");
    }

    final var previousApplier =
        mapping.computeIfAbsent(intent, unused -> new HashMap<>()).putIfAbsent(version, applier);
    if (previousApplier != null) {
      throw new IllegalArgumentException(
          String.format(
              "Applier for intent '%s' and version '%d' is already registered", intent, version));
    }
  }

  @Override
  public int getLatestVersion(final Intent intent) {
    final var gated = capabilities.getOrDefault(intent, Map.of());
    return mapping.getOrDefault(intent, new HashMap<>()).keySet().stream()
        .filter(
            version ->
                !gated.containsKey(version)
                    || capabilityGate.isCapabilityEnabled(gated.get(version)))
        .max(Comparator.naturalOrder())
        .orElse(-1);
  }

  @Override
  public void applyState(
      final long key, final Intent intent, final RecordValue value, final int recordVersion)
      throws NoSuchEventApplier {
    final var applierForIntent = mapping.get(intent);
    if (applierForIntent == null) {
      throw new NoApplierForIntent(intent);
    }
    final var applierForVersion = applierForIntent.get(recordVersion);
    if (applierForVersion == null) {
      throw new NoApplierForVersion(intent, recordVersion, getLatestVersion(intent));
    }

    applierForVersion.applyState(key, value);
  }

  public Map<Intent, Map<Integer, TypedEventApplier>> getRegisteredAppliers() {
    return Map.copyOf(mapping);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.el.ExpressionLanguageMetrics;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.deployment.model.BpmnFactory;
import io.camunda.zeebe.engine.state.batchoperation.DbBatchOperationState;
import io.camunda.zeebe.engine.state.deployment.DbDeploymentState;
import io.camunda.zeebe.engine.state.deployment.DbProcessState;
import io.camunda.zeebe.engine.state.distribution.DbDistributionState;
import io.camunda.zeebe.engine.state.executionlimit.DbExecutionCounterState;
import io.camunda.zeebe.engine.state.hub.DbHubEventState;
import io.camunda.zeebe.engine.state.immutable.BatchOperationState;
import io.camunda.zeebe.engine.state.immutable.DeploymentState;
import io.camunda.zeebe.engine.state.immutable.DistributionState;
import io.camunda.zeebe.engine.state.immutable.ExecutionCounterState;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.JobState;
import io.camunda.zeebe.engine.state.immutable.MessageStartProcessInstanceAskState;
import io.camunda.zeebe.engine.state.immutable.MessageStartProcessInstanceDedupState;
import io.camunda.zeebe.engine.state.immutable.MessageState;
import io.camunda.zeebe.engine.state.immutable.PendingMessageSubscriptionState;
import io.camunda.zeebe.engine.state.immutable.PendingProcessMessageSubscriptionState;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.immutable.ProbeState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.engine.state.immutable.SecretReferenceState;
import io.camunda.zeebe.engine.state.immutable.TimerInstanceState;
import io.camunda.zeebe.engine.state.immutable.UserTaskState;
import io.camunda.zeebe.engine.state.instance.DbJobState;
import io.camunda.zeebe.engine.state.instance.DbTimerInstanceState;
import io.camunda.zeebe.engine.state.instance.DbUserTaskState;
import io.camunda.zeebe.engine.state.message.DbMessageStartProcessInstanceAskState;
import io.camunda.zeebe.engine.state.message.DbMessageStartProcessInstanceDedupState;
import io.camunda.zeebe.engine.state.message.DbMessageState;
import io.camunda.zeebe.engine.state.message.DbMessageSubscriptionState;
import io.camunda.zeebe.engine.state.message.DbProcessMessageSubscriptionState;
import io.camunda.zeebe.engine.state.message.TransientPendingMessageStartProcessInstanceAskState;
import io.camunda.zeebe.engine.state.message.TransientPendingSubscriptionState;
import io.camunda.zeebe.engine.state.policy.DbPolicyUpdateState;
import io.camunda.zeebe.engine.state.probe.DbProbeState;
import io.camunda.zeebe.engine.state.routing.DbRoutingState;
import io.camunda.zeebe.engine.state.secretreference.DbSecretReferenceState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import java.time.Instant;
import java.time.InstantSource;
import java.util.function.Supplier;

/** Contains read-only state that can be accessed safely by scheduled tasks. */
public final class ScheduledTaskDbState implements ScheduledTaskState {

  private final DistributionState distributionState;
  private final MessageState messageState;
  private final TimerInstanceState timerInstanceState;
  private final ExecutionCounterState executionCounterState;
  private final Supplier<ProcessState> processStateFactory;
  private ProcessState processState;
  private final JobState jobState;
  private final DeploymentState deploymentState;
  private final PendingMessageSubscriptionState pendingMessageSubscriptionState;
  private final PendingProcessMessageSubscriptionState pendingProcessMessageSubscriptionState;
  private final MessageStartProcessInstanceDedupState messageStartProcessInstanceDedupState;
  private final MessageStartProcessInstanceAskState messageStartProcessInstanceAskState;
  private final UserTaskState userTaskState;
  private final BatchOperationState batchOperationState;
  private final DbRoutingState routingState;
  private final SecretReferenceState secretReferenceState;
  private final ProbeState probeState;
  private final HubEventState hubEventState;
  private final PolicyUpdateState policyUpdateState;

  public ScheduledTaskDbState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb,
      final TransactionContext transactionContext,
      final int partitionId,
      final TransientPendingSubscriptionState transientMessageSubscriptionState,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final TransientPendingMessageStartProcessInstanceAskState transientAskState,
      final InstantSource clock,
      final EngineConfiguration config) {
    distributionState = new DbDistributionState(zeebeDb, transactionContext);
    messageState = new DbMessageState(zeebeDb, transactionContext, partitionId);
    timerInstanceState = new DbTimerInstanceState(zeebeDb, transactionContext);
    executionCounterState = new DbExecutionCounterState(zeebeDb, transactionContext);
    processStateFactory =
        () ->
            new DbProcessState(
                zeebeDb,
                transactionContext,
                config,
                BpmnFactory.createTransformer(
                    InstantSource.fixed(Instant.EPOCH),
                    ExpressionLanguageMetrics.noop(),
                    Integer.MAX_VALUE));
    jobState = new DbJobState(zeebeDb, transactionContext);
    deploymentState = new DbDeploymentState(zeebeDb, transactionContext);
    pendingMessageSubscriptionState =
        new DbMessageSubscriptionState(
            zeebeDb, transactionContext, transientMessageSubscriptionState, clock);
    pendingProcessMessageSubscriptionState =
        new DbProcessMessageSubscriptionState(
            zeebeDb, transactionContext, transientProcessMessageSubscriptionState, clock);
    messageStartProcessInstanceDedupState =
        new DbMessageStartProcessInstanceDedupState(zeebeDb, transactionContext);
    messageStartProcessInstanceAskState =
        new DbMessageStartProcessInstanceAskState(zeebeDb, transactionContext, transientAskState);
    userTaskState = new DbUserTaskState(zeebeDb, transactionContext);
    batchOperationState = new DbBatchOperationState(zeebeDb, transactionContext);
    routingState = new DbRoutingState(zeebeDb, transactionContext);
    secretReferenceState = new DbSecretReferenceState(zeebeDb, transactionContext);
    probeState = new DbProbeState(zeebeDb, transactionContext);
    hubEventState = new DbHubEventState(partitionId, zeebeDb, transactionContext);
    policyUpdateState = new DbPolicyUpdateState(zeebeDb, transactionContext);
  }

  @Override
  public SecretReferenceState getSecretReferenceState() {
    return secretReferenceState;
  }

  @Override
  public ProbeState getProbeState() {
    return probeState;
  }

  @Override
  public DistributionState getDistributionState() {
    return distributionState;
  }

  @Override
  public MessageState getMessageState() {
    return messageState;
  }

  @Override
  public TimerInstanceState getTimerState() {
    return timerInstanceState;
  }

  @Override
  public ExecutionCounterState getExecutionCounterState() {
    return executionCounterState;
  }

  @Override
  public ProcessState getProcessState() {
    if (processState == null) {
      processState = processStateFactory.get();
    }
    return processState;
  }

  @Override
  public JobState getJobState() {
    return jobState;
  }

  @Override
  public DeploymentState getDeploymentState() {
    return deploymentState;
  }

  @Override
  public PendingMessageSubscriptionState getPendingMessageSubscriptionState() {
    return pendingMessageSubscriptionState;
  }

  @Override
  public PendingProcessMessageSubscriptionState getPendingProcessMessageSubscriptionState() {
    return pendingProcessMessageSubscriptionState;
  }

  @Override
  public MessageStartProcessInstanceDedupState getMessageStartProcessInstanceDedupState() {
    return messageStartProcessInstanceDedupState;
  }

  @Override
  public MessageStartProcessInstanceAskState getMessageStartProcessInstanceAskState() {
    return messageStartProcessInstanceAskState;
  }

  @Override
  public UserTaskState getUserTaskState() {
    return userTaskState;
  }

  @Override
  public BatchOperationState getBatchOperationState() {
    return batchOperationState;
  }

  @Override
  public DbRoutingState getRoutingState() {
    return routingState;
  }

  @Override
  public HubEventState getHubEventState() {
    return hubEventState;
  }

  @Override
  public PolicyUpdateState getPolicyUpdateState() {
    return policyUpdateState;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing;

import static io.camunda.zeebe.protocol.record.intent.DeploymentIntent.CREATE;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.api.context.MembershipResolutionContextPropagator;
import io.camunda.security.api.context.PropertyAuthorizationEvaluator;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.authz.AuthorizationPortsFactory;
import io.camunda.security.core.authz.LazyTokenClaimsConverter;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.dmn.DecisionEngineFactory;
import io.camunda.zeebe.el.ExpressionLanguageMetrics;
import io.camunda.zeebe.el.impl.ExpressionLanguageMetricsImpl;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.metrics.BatchOperationMetrics;
import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.metrics.IncidentMetrics;
import io.camunda.zeebe.engine.metrics.JobProcessingMetrics;
import io.camunda.zeebe.engine.metrics.MessageCorrelationMetrics;
import io.camunda.zeebe.engine.metrics.ProcessDefinitionMetrics;
import io.camunda.zeebe.engine.metrics.ProcessEngineMetrics;
import io.camunda.zeebe.engine.metrics.SecretResolutionMetrics;
import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.metrics.TenantMetrics;
import io.camunda.zeebe.engine.processing.agenthistory.AgentHistoryProcessors;
import io.camunda.zeebe.engine.processing.agenthistorybatch.AgentHistoryBatchProcessors;
import io.camunda.zeebe.engine.processing.agentinstance.AgentInstanceProcessors;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationSetupProcessors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviorsImpl;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobActivationBehavior;
import io.camunda.zeebe.engine.processing.clock.ClockProcessors;
import io.camunda.zeebe.engine.processing.clusterbehavior.ClusterBehaviorProcessors;
import io.camunda.zeebe.engine.processing.clustervariable.ClusterVariableProcessors;
import io.camunda.zeebe.engine.processing.common.DecisionBehavior;
import io.camunda.zeebe.engine.processing.conditional.ConditionalEvaluationEvaluateProcessor;
import io.camunda.zeebe.engine.processing.deployment.DeploymentCreateProcessor;
import io.camunda.zeebe.engine.processing.deployment.StartEventHandover;
import io.camunda.zeebe.engine.processing.deployment.distribute.DeploymentDistributeProcessor;
import io.camunda.zeebe.engine.processing.deployment.distribute.DeploymentDistributionCommandSender;
import io.camunda.zeebe.engine.processing.deployment.distribute.DeploymentDistributionCompleteProcessor;
import io.camunda.zeebe.engine.processing.deployment.distribute.DeploymentRedistributionScheduler;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionAcknowledgeProcessor;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionCompletePartitionProcessor;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionContinueProcessor;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionFinishProcessor;
import io.camunda.zeebe.engine.processing.distribution.CommandRedistributionScheduler;
import io.camunda.zeebe.engine.processing.dmn.DecisionEvaluationEvaluateProcessor;
import io.camunda.zeebe.engine.processing.expression.ExpressionProcessors;
import io.camunda.zeebe.engine.processing.globallistener.GlobalListenersProcessors;
import io.camunda.zeebe.engine.processing.historydeletion.HistoryDeletionProcessors;
import io.camunda.zeebe.engine.processing.hub.HubProcessors;
import io.camunda.zeebe.engine.processing.identity.AuthorizationProcessors;
import io.camunda.zeebe.engine.processing.identity.GroupProcessors;
import io.camunda.zeebe.engine.processing.identity.IdentitySetupProcessors;
import io.camunda.zeebe.engine.processing.identity.MappingRuleProcessors;
import io.camunda.zeebe.engine.processing.identity.PermissionsBehavior;
import io.camunda.zeebe.engine.processing.identity.RoleProcessors;
import io.camunda.zeebe.engine.processing.identity.adapter.AuthorizationScopeStateAdapter;
import io.camunda.zeebe.engine.processing.identity.adapter.MembershipStateAdapter;
import io.camunda.zeebe.engine.processing.identity.adapter.MicrometerAuthorizationCheckLatencyRecorder;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.identity.authorization.CslTenantCheck;
import io.camunda.zeebe.engine.processing.incident.IncidentEventProcessors;
import io.camunda.zeebe.engine.processing.job.JobEventProcessors;
import io.camunda.zeebe.engine.processing.message.MessageEventProcessors;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.metrics.job.JobMetricsProcessors;
import io.camunda.zeebe.engine.processing.metrics.usage.UsageMetricsProcessors;
import io.camunda.zeebe.engine.processing.policy.PolicyUpdateBehavior;
import io.camunda.zeebe.engine.processing.policy.PolicyUpdateProcessors;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetHandler;
import io.camunda.zeebe.engine.processing.probe.ProbeBehavior;
import io.camunda.zeebe.engine.processing.probe.ProbeProcessors;
import io.camunda.zeebe.engine.processing.processdefinition.ProcessDefinitionSuspensionResumeProcessor;
import io.camunda.zeebe.engine.processing.processdefinition.ProcessDefinitionSuspensionSuspendProcessor;
import io.camunda.zeebe.engine.processing.resource.ProcessDefinitionRestoreContinueProcessor;
import io.camunda.zeebe.engine.processing.resource.ProcessDefinitionRestoreStartProcessor;
import io.camunda.zeebe.engine.processing.resource.ProcessDefinitionRestoreTrigger;
import io.camunda.zeebe.engine.processing.resource.ProcessDeleteCompleteProcessor;
import io.camunda.zeebe.engine.processing.resource.ResourceDeletionDeleteProcessor;
import io.camunda.zeebe.engine.processing.resource.ResourceFetchProcessor;
import io.camunda.zeebe.engine.processing.resource.ResourceReexportReexportProcessor;
import io.camunda.zeebe.engine.processing.resource.ResourceReexportStartProcessor;
import io.camunda.zeebe.engine.processing.resource.RpaReexportMigrator;
import io.camunda.zeebe.engine.processing.scaling.ScalingProcessors;
import io.camunda.zeebe.engine.processing.secretreference.SecretReferenceProcessors;
import io.camunda.zeebe.engine.processing.secretreference.SecretResolutionScheduler;
import io.camunda.zeebe.engine.processing.signal.SignalBroadcastProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalProvider;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessorContext;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.processing.tenant.TenantProcessors;
import io.camunda.zeebe.engine.processing.timer.DueDateTimerCheckScheduler;
import io.camunda.zeebe.engine.processing.user.UserProcessors;
import io.camunda.zeebe.engine.processing.usertask.UserTaskLookupFetchProcessor;
import io.camunda.zeebe.engine.processing.usertask.UserTaskProcessor;
import io.camunda.zeebe.engine.processing.usertask.processors.UserTaskAuthorizationCheck;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.engine.state.message.TransientPendingSubscriptionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalEvaluationIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionEvaluationIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionRestoreIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceReexportIntent;
import io.camunda.zeebe.protocol.record.intent.SignalIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskLookupIntent;
import io.camunda.zeebe.stream.api.InterPartitionCommandSender;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.util.FeatureFlags;
import java.time.InstantSource;
import java.util.List;
import java.util.function.Supplier;

public final class EngineProcessors {

  private EngineProcessors() {}

  public static TypedRecordProcessors createEngineProcessors(
      final TypedRecordProcessorContext typedRecordProcessorContext,
      final int partitionsCount,
      final SubscriptionCommandSender subscriptionCommandSender,
      final InterPartitionCommandSender interPartitionCommandSender,
      final FeatureFlags featureFlags,
      final JobStreamer jobStreamer,
      final ProbeNotifier probeNotifier,
      final SearchClientsProxy searchClientsProxy,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter,
      final SecretStoreRegistry secretStoreRegistry,
      final FanoutFactory hubFanoutFactory) {

    final var processingState = typedRecordProcessorContext.getProcessingState();
    final var keyGenerator = processingState.getKeyGenerator();
    final var routingInfo =
        RoutingInfo.dynamic(
            processingState.getRoutingState(), RoutingInfo.forStaticPartitions(partitionsCount));
    final var scheduledTaskStateFactory =
        typedRecordProcessorContext.getScheduledTaskStateFactory();
    final var writers = typedRecordProcessorContext.getWriters();
    final var typedRecordProcessors = TypedRecordProcessors.processors();

    typedRecordProcessors.withListener(processingState);

    final var clock = typedRecordProcessorContext.getClock();
    final int partitionId = typedRecordProcessorContext.getPartitionId();
    final var config = typedRecordProcessorContext.getConfig();
    final var securityConfig = typedRecordProcessorContext.getSecurityConfig();

    final StorageOrdinalProvider storageOrdinalProvider = getStorageOrdinalProvider(config);

    final DueDateTimerCheckScheduler timerChecker =
        new DueDateTimerCheckScheduler(
            scheduledTaskStateFactory.get().getTimerState(), featureFlags, clock);

    final var jobMetrics = new JobProcessingMetrics(typedRecordProcessorContext.getMeterRegistry());
    final var processEngineMetrics =
        new ProcessEngineMetrics(
            typedRecordProcessorContext.getMeterRegistry(),
            processingState.getElementInstanceState().getActiveProcessInstanceCount());
    final var distributionMetrics =
        new DistributionMetrics(typedRecordProcessorContext.getMeterRegistry());
    final var batchOperationMetrics =
        new BatchOperationMetrics(typedRecordProcessorContext.getMeterRegistry(), partitionId);
    final ExpressionLanguageMetricsImpl expressionLanguageMetrics =
        new ExpressionLanguageMetricsImpl(typedRecordProcessorContext.getMeterRegistry());
    final var incidentMetrics = new IncidentMetrics(typedRecordProcessorContext.getMeterRegistry());
    final var processDefinitionMetrics =
        new ProcessDefinitionMetrics(
            typedRecordProcessorContext.getMeterRegistry(), processingState.getProcessState());
    final var tenantMetrics = new TenantMetrics(typedRecordProcessorContext.getMeterRegistry());
    final var messageCorrelationMetrics =
        new MessageCorrelationMetrics(typedRecordProcessorContext.getMeterRegistry());
    final var suspensionMetrics = typedRecordProcessorContext.getSuspensionMetrics();
    final var secretResolutionMetrics =
        new SecretResolutionMetrics(typedRecordProcessorContext.getMeterRegistry());
    // built here rather than with the other secret reference processors because the job activation
    // paths wake it, so it has to exist before the behaviors and job processors that call it
    final var secretResolutionScheduler =
        new SecretResolutionScheduler(
            scheduledTaskStateFactory, secretStoreRegistry, config, secretResolutionMetrics);

    subscriptionCommandSender.setWriters(writers);

    final var decisionBehavior =
        new DecisionBehavior(
            DecisionEngineFactory.createDecisionEngine(), processingState, processEngineMetrics);
    final var asyncRequestBehavior =
        new AsyncRequestBehavior(processingState.getKeyGenerator(), writers.state());
    final var transientProcessMessageSubscriptionState =
        typedRecordProcessorContext.getTransientProcessMessageSubscriptionState();

    // Build CSL authorization ports for identity, UserTask, and Job domain processors
    final var membershipStateAdapter =
        new MembershipStateAdapter(
            processingState.getMappingRuleState(),
            processingState.getMembershipState(),
            config,
            typedRecordProcessorContext.getMeterRegistry());
    final var authorizationScopeStateAdapter =
        new AuthorizationScopeStateAdapter(
            processingState.getAuthorizationState(),
            config,
            typedRecordProcessorContext.getMeterRegistry());
    final var ports =
        AuthorizationPortsFactory.create(
            authorizationScopeStateAdapter,
            membershipStateAdapter,
            List.of(
                new PropertyAuthorizationEvaluator<UserTaskRecord>() {
                  @Override
                  public String propertyName() {
                    return RequiredAuthorization.PROP_ASSIGNEE;
                  }

                  @Override
                  public boolean isAuthorized(
                      final CamundaAuthentication auth, final UserTaskRecord ctx) {
                    final String assignee = ctx.getAssignee();
                    return assignee != null
                        && !assignee.isEmpty()
                        && assignee.equals(auth.authenticatedUsername());
                  }
                },
                new PropertyAuthorizationEvaluator<UserTaskRecord>() {
                  @Override
                  public String propertyName() {
                    return RequiredAuthorization.PROP_CANDIDATE_USERS;
                  }

                  @Override
                  public boolean isAuthorized(
                      final CamundaAuthentication auth, final UserTaskRecord ctx) {
                    final var candidateUsers = ctx.getCandidateUsersList();
                    return candidateUsers != null
                        && candidateUsers.contains(auth.authenticatedUsername());
                  }
                },
                new PropertyAuthorizationEvaluator<UserTaskRecord>() {
                  @Override
                  public String propertyName() {
                    return RequiredAuthorization.PROP_CANDIDATE_GROUPS;
                  }

                  @Override
                  public boolean isAuthorized(
                      final CamundaAuthentication auth, final UserTaskRecord ctx) {
                    final var candidateGroups = ctx.getCandidateGroupsList();
                    if (candidateGroups == null || candidateGroups.isEmpty()) {
                      return false;
                    }
                    final var groupIds = auth.authenticatedGroupIds();
                    return groupIds != null
                        && groupIds.stream().anyMatch(candidateGroups::contains);
                  }
                }),
            securityConfig.isAuthorizationsEnabled(),
            securityConfig.isMultiTenancyChecksEnabled(),
            Authorization.AUTHORIZED_USERNAME,
            Authorization.AUTHORIZED_CLIENT_ID,
            false,
            MembershipResolutionContextPropagator.identity(),
            new MicrometerAuthorizationCheckLatencyRecorder(
                typedRecordProcessorContext.getMeterRegistry()));
    final AuthorizationCheckPort authzService = ports.checkPort();
    final LazyTokenClaimsConverter claimsConverter =
        (LazyTokenClaimsConverter) ports.claimsResolver();
    final var cslCheck = new CslAuthorizationCheck(authzService, claimsConverter, securityConfig);
    final var tenantCheck = new CslTenantCheck(claimsConverter, securityConfig);

    final var permissionsBehavior = new PermissionsBehavior(processingState, cslCheck);
    final var policyUpdateBehavior =
        new PolicyUpdateBehavior(
            processingState.getPolicyUpdateState(), writers.state(), config.isHubManaged());

    final BpmnBehaviorsImpl bpmnBehaviors =
        createBehaviors(
            processingState,
            writers,
            subscriptionCommandSender,
            routingInfo,
            timerChecker,
            jobStreamer,
            jobMetrics,
            decisionBehavior,
            clock,
            transientProcessMessageSubscriptionState,
            expressionLanguageMetrics,
            config,
            storageOrdinalProvider,
            incidentMetrics,
            messageCorrelationMetrics,
            processDefinitionMetrics,
            featureFlags.evaluateBoundaryEventCorrelationKeyInActivityScope(),
            cslCheck,
            tenantCheck,
            secretStoreRegistry,
            secretResolutionScheduler);

    typedRecordProcessors.withListener(bpmnBehaviors.incidentBehavior());

    final var commandDistributionBehavior =
        new CommandDistributionBehavior(
            processingState.getDistributionState(),
            writers,
            typedRecordProcessorContext.getPartitionId(),
            routingInfo,
            interPartitionCommandSender,
            distributionMetrics,
            clock);

    final var deploymentDistributionCommandSender =
        new DeploymentDistributionCommandSender(
            typedRecordProcessorContext.getPartitionId(), interPartitionCommandSender);
    addDeploymentRelatedProcessorAndServices(
        bpmnBehaviors,
        processingState,
        scheduledTaskStateFactory,
        typedRecordProcessors,
        writers,
        deploymentDistributionCommandSender,
        keyGenerator,
        featureFlags,
        commandDistributionBehavior,
        config,
        clock,
        cslCheck,
        routingInfo,
        expressionLanguageMetrics,
        processDefinitionMetrics);
    addMessageProcessors(
        typedRecordProcessorContext.getPartitionId(),
        bpmnBehaviors,
        subscriptionCommandSender,
        processingState,
        scheduledTaskStateFactory,
        typedRecordProcessors,
        writers,
        config,
        featureFlags,
        commandDistributionBehavior,
        clock,
        routingInfo,
        authzService,
        claimsConverter,
        securityConfig,
        messageCorrelationMetrics);

    final TypedRecordProcessor<ProcessInstanceRecord> bpmnStreamProcessor =
        addProcessProcessors(
            processingState,
            scheduledTaskStateFactory,
            bpmnBehaviors,
            typedRecordProcessors,
            subscriptionCommandSender,
            writers,
            timerChecker,
            commandDistributionBehavior,
            partitionId,
            routingInfo,
            clock,
            config,
            storageOrdinalProvider,
            asyncRequestBehavior,
            cslCheck,
            transientProcessMessageSubscriptionState,
            processEngineMetrics,
            suspensionMetrics);
    typedRecordProcessors.withListener(suspensionMetrics);

    addDecisionProcessors(
        typedRecordProcessors,
        decisionBehavior,
        writers,
        processingState,
        storageOrdinalProvider,
        cslCheck);

    JobEventProcessors.addJobProcessors(
        typedRecordProcessors,
        processingState,
        scheduledTaskStateFactory,
        bpmnBehaviors,
        writers,
        jobMetrics,
        config,
        clock,
        cslCheck,
        tenantCheck,
        incidentMetrics,
        secretStoreRegistry,
        secretResolutionScheduler,
        suspensionMetrics);

    final var userTaskProcessor =
        createUserTaskProcessor(
            processingState, bpmnBehaviors, writers, asyncRequestBehavior, cslCheck, tenantCheck);
    addUserTaskProcessors(typedRecordProcessors, userTaskProcessor);
    typedRecordProcessors.onCommand(
        ValueType.USER_TASK_LOOKUP,
        UserTaskLookupIntent.FETCH,
        new UserTaskLookupFetchProcessor(
            processingState,
            writers,
            tenantCheck,
            new UserTaskAuthorizationCheck(cslCheck),
            config.getMaxResponseMessageSize()));

    addIncidentProcessors(
        processingState,
        bpmnStreamProcessor,
        userTaskProcessor,
        typedRecordProcessors,
        writers,
        bpmnBehaviors.jobActivationBehavior(),
        cslCheck,
        tenantCheck,
        incidentMetrics);
    final var startEventHandover =
        new StartEventHandover(
            partitionId,
            processingState,
            processingState.getKeyGenerator(),
            writers.state(),
            bpmnBehaviors.expressionProcessor(),
            bpmnBehaviors.catchEventBehavior());
    addResourceDeletionProcessors(
        partitionId,
        typedRecordProcessors,
        writers,
        processingState,
        commandDistributionBehavior,
        bpmnBehaviors,
        permissionsBehavior,
        tenantCheck,
        processDefinitionMetrics,
        routingInfo,
        startEventHandover);
    addProcessDefinitionSuspensionProcessors(
        typedRecordProcessors,
        writers,
        processingState,
        cslCheck,
        tenantCheck,
        commandDistributionBehavior,
        startEventHandover,
        suspensionMetrics);
    addSignalBroadcastProcessors(
        typedRecordProcessors,
        bpmnBehaviors,
        writers,
        processingState,
        commandDistributionBehavior,
        cslCheck,
        tenantCheck);
    addConditionalEvaluationProcessors(
        typedRecordProcessors, bpmnBehaviors, writers, processingState, cslCheck, tenantCheck);
    addCommandDistributionProcessors(
        commandDistributionBehavior,
        scheduledTaskStateFactory,
        typedRecordProcessors,
        writers,
        processingState,
        keyGenerator,
        partitionId,
        partitionsCount,
        config);

    UserProcessors.addUserProcessors(
        keyGenerator,
        typedRecordProcessors,
        processingState,
        writers,
        commandDistributionBehavior,
        permissionsBehavior,
        policyUpdateBehavior);

    ClockProcessors.addClockProcessors(
        typedRecordProcessors,
        writers,
        keyGenerator,
        processingState.getClockState(),
        clock,
        commandDistributionBehavior,
        cslCheck);

    ClusterBehaviorProcessors.addClusterBehaviorProcessors(
        typedRecordProcessors, writers, keyGenerator);

    addIdentityProcessors(
        keyGenerator,
        typedRecordProcessors,
        processingState,
        writers,
        commandDistributionBehavior,
        securityConfig,
        cslCheck,
        authorizationScopeStateAdapter,
        membershipStateAdapter,
        policyUpdateBehavior);

    ScalingProcessors.addScalingProcessors(
        commandDistributionBehavior,
        bpmnBehaviors,
        typedRecordProcessors,
        writers,
        keyGenerator,
        processingState,
        startEventHandover);

    TenantProcessors.addTenantProcessors(
        typedRecordProcessors,
        processingState,
        permissionsBehavior,
        keyGenerator,
        writers,
        commandDistributionBehavior,
        securityConfig,
        authorizationScopeStateAdapter,
        membershipStateAdapter,
        policyUpdateBehavior);

    IdentitySetupProcessors.addIdentitySetupProcessors(
        keyGenerator, typedRecordProcessors, writers, securityConfig, config, policyUpdateBehavior);

    PolicyUpdateProcessors.addPolicyUpdateProcessors(
        typedRecordProcessors,
        processingState,
        keyGenerator,
        writers,
        commandDistributionBehavior,
        policyUpdateBehavior);
    HubProcessors.addHubProcessors(
        typedRecordProcessors,
        scheduledTaskStateFactory,
        PolicyChangeSetHandler::create,
        hubFanoutFactory,
        config);

    addResourceFetchProcessors(
        typedRecordProcessors, writers, processingState, permissionsBehavior, tenantCheck, config);

    BatchOperationSetupProcessors.addBatchOperationProcessors(
        keyGenerator,
        storageOrdinalProvider,
        typedRecordProcessors,
        writers,
        commandDistributionBehavior,
        cslCheck,
        scheduledTaskStateFactory,
        searchClientsProxy,
        processingState,
        config,
        partitionId,
        routingInfo,
        batchOperationMetrics,
        brokerRequestAuthorizationConverter);

    ClusterVariableProcessors.addClusterVariableProcessors(
        keyGenerator,
        typedRecordProcessors,
        processingState.getClusterVariableState(),
        processingState.getTenantState(),
        writers,
        commandDistributionBehavior,
        cslCheck,
        config);

    UsageMetricsProcessors.addUsageMetricsProcessors(
        typedRecordProcessors,
        config,
        clock,
        processingState,
        writers,
        keyGenerator,
        tenantMetrics);

    HistoryDeletionProcessors.addHistoryDeletionProcessors(
        typedRecordProcessors, writers, processingState, cslCheck);
    GlobalListenersProcessors.addGlobalListenersProcessors(
        keyGenerator,
        typedRecordProcessors,
        writers,
        commandDistributionBehavior,
        config,
        processingState,
        cslCheck);

    ExpressionProcessors.addProcessors(
        keyGenerator,
        typedRecordProcessors,
        writers,
        bpmnBehaviors.expressionBehavior(),
        bpmnBehaviors.expressionLanguage(),
        processingState.getElementInstanceState(),
        cslCheck,
        tenantCheck);

    // shared with the secret reference processors, which announce and cancel parked probes
    final var probeBehavior =
        new ProbeBehavior(probeNotifier, processingState.getAsyncRequestState(), writers);
    ProbeProcessors.addProbeProcessors(
        typedRecordProcessors,
        processingState,
        scheduledTaskStateFactory,
        keyGenerator,
        writers,
        bpmnBehaviors.expressionLanguage(),
        bpmnBehaviors.expressionProcessor(),
        cslCheck,
        tenantCheck,
        asyncRequestBehavior,
        probeBehavior,
        secretStoreRegistry,
        secretResolutionScheduler,
        clock);

    JobMetricsProcessors.addJobMetricsProcessors(
        typedRecordProcessors,
        config,
        processingState.getJobMetricsState(),
        writers,
        keyGenerator,
        clock);

    AgentInstanceProcessors.addAgentInstanceProcessors(
        keyGenerator, typedRecordProcessors, writers, cslCheck, processingState);

    AgentHistoryProcessors.addAgentHistoryProcessors(
        typedRecordProcessors, writers, processingState);

    AgentHistoryBatchProcessors.addAgentHistoryBatchProcessors(
        typedRecordProcessors, writers, processingState);

    SecretReferenceProcessors.addSecretReferenceProcessors(
        typedRecordProcessors,
        writers,
        keyGenerator,
        processingState,
        incidentMetrics,
        secretResolutionScheduler,
        bpmnBehaviors.jobActivationBehavior(),
        probeBehavior,
        secretStoreRegistry.isConfigured(SecretStoreRegistry.DEFAULT_STORE_ID));

    return typedRecordProcessors;
  }

  private static StorageOrdinalProvider getStorageOrdinalProvider(
      final EngineConfiguration config) {
    if (config.isArchiverlessEnabled()) {
      return StorageOrdinalProvider.getFixedProvider(config);
    } else {
      return StorageOrdinalProvider.getDisabledProvider();
    }
  }

  /**
   * Wires the identity/authorization subsystem: builds the CSL authorization graph via {@link
   * AuthorizationPortsFactory} and registers the authorization command processors on the given
   * {@link TypedRecordProcessors}.
   */
  private static void addIdentityProcessors(
      final KeyGenerator keyGenerator,
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessingState processingState,
      final Writers writers,
      final CommandDistributionBehavior commandDistributionBehavior,
      final EngineSecurityConfig securityConfig,
      final CslAuthorizationCheck cslCheck,
      final AuthorizationScopeStateAdapter authorizationScopeStateAdapter,
      final MembershipStateAdapter membershipStateAdapter,
      final PolicyUpdateBehavior policyUpdateBehavior) {
    AuthorizationProcessors.addAuthorizationProcessors(
        keyGenerator,
        typedRecordProcessors,
        processingState,
        writers,
        commandDistributionBehavior,
        cslCheck,
        securityConfig,
        authorizationScopeStateAdapter,
        policyUpdateBehavior);

    GroupProcessors.addGroupProcessors(
        typedRecordProcessors,
        processingState,
        cslCheck,
        keyGenerator,
        writers,
        commandDistributionBehavior,
        securityConfig,
        membershipStateAdapter,
        policyUpdateBehavior);

    RoleProcessors.addRoleProcessors(
        typedRecordProcessors,
        processingState,
        cslCheck,
        keyGenerator,
        writers,
        commandDistributionBehavior,
        securityConfig,
        membershipStateAdapter,
        policyUpdateBehavior);

    MappingRuleProcessors.addMappingRuleProcessors(
        typedRecordProcessors,
        processingState,
        cslCheck,
        keyGenerator,
        writers,
        commandDistributionBehavior,
        policyUpdateBehavior);
  }

  private static TypedRecordProcessor<UserTaskRecord> createUserTaskProcessor(
      final MutableProcessingState processingState,
      final BpmnBehaviorsImpl bpmnBehaviors,
      final Writers writers,
      final AsyncRequestBehavior asyncRequestBehavior,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck) {
    return new UserTaskProcessor(
        processingState,
        processingState.getUserTaskState(),
        processingState.getKeyGenerator(),
        bpmnBehaviors,
        writers,
        asyncRequestBehavior,
        cslCheck,
        tenantCheck);
  }

  private static BpmnBehaviorsImpl createBehaviors(
      final MutableProcessingState processingState,
      final Writers writers,
      final SubscriptionCommandSender subscriptionCommandSender,
      final RoutingInfo routingInfo,
      final DueDateTimerCheckScheduler timerChecker,
      final JobStreamer jobStreamer,
      final JobProcessingMetrics jobMetrics,
      final DecisionBehavior decisionBehavior,
      final InstantSource clock,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final ExpressionLanguageMetrics expressionLanguageMetrics,
      final EngineConfiguration config,
      final StorageOrdinalProvider storageOrdinalProvider,
      final IncidentMetrics incidentMetrics,
      final MessageCorrelationMetrics messageCorrelationMetrics,
      final ProcessDefinitionMetrics processDefinitionMetrics,
      final boolean evaluateBoundaryEventCorrelationKeyInActivityScope,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck,
      final SecretStoreRegistry secretStoreRegistry,
      final SecretResolutionScheduler secretResolutionScheduler) {
    return new BpmnBehaviorsImpl(
        processingState,
        writers,
        jobMetrics,
        decisionBehavior,
        subscriptionCommandSender,
        routingInfo,
        timerChecker,
        jobStreamer,
        clock,
        transientProcessMessageSubscriptionState,
        expressionLanguageMetrics,
        config,
        storageOrdinalProvider,
        incidentMetrics,
        messageCorrelationMetrics,
        processDefinitionMetrics,
        evaluateBoundaryEventCorrelationKeyInActivityScope,
        cslCheck,
        tenantCheck,
        secretStoreRegistry,
        secretResolutionScheduler);
  }

  private static TypedRecordProcessor<ProcessInstanceRecord> addProcessProcessors(
      final MutableProcessingState processingState,
      final Supplier<ScheduledTaskState> scheduledTaskState,
      final BpmnBehaviorsImpl bpmnBehaviors,
      final TypedRecordProcessors typedRecordProcessors,
      final SubscriptionCommandSender subscriptionCommandSender,
      final Writers writers,
      final DueDateTimerCheckScheduler timerChecker,
      final CommandDistributionBehavior commandDistributionBehavior,
      final int partitionId,
      final RoutingInfo routingInfo,
      final InstantSource clock,
      final EngineConfiguration config,
      final StorageOrdinalProvider storageOrdinalProvider,
      final AsyncRequestBehavior asyncRequestBehavior,
      final CslAuthorizationCheck cslCheck,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final ProcessEngineMetrics processEngineMetrics,
      final SuspensionMetrics suspensionMetrics) {
    return BpmnProcessors.addBpmnStreamProcessor(
        processingState,
        scheduledTaskState,
        bpmnBehaviors,
        typedRecordProcessors,
        subscriptionCommandSender,
        timerChecker,
        writers,
        commandDistributionBehavior,
        partitionId,
        routingInfo,
        clock,
        config,
        storageOrdinalProvider,
        asyncRequestBehavior,
        cslCheck,
        transientProcessMessageSubscriptionState,
        processEngineMetrics,
        suspensionMetrics);
  }

  private static void addDeploymentRelatedProcessorAndServices(
      final BpmnBehaviorsImpl bpmnBehaviors,
      final ProcessingState processingState,
      final Supplier<ScheduledTaskState> scheduledTaskStateSupplier,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final DeploymentDistributionCommandSender deploymentDistributionCommandSender,
      final KeyGenerator keyGenerator,
      final FeatureFlags featureFlags,
      final CommandDistributionBehavior distributionBehavior,
      final EngineConfiguration config,
      final InstantSource clock,
      final CslAuthorizationCheck cslCheck,
      final RoutingInfo routingInfo,
      final ExpressionLanguageMetrics expressionLanguageMetrics,
      final ProcessDefinitionMetrics processDefinitionMetrics) {

    // on deployment partition CREATE Command is received and processed
    // it will cause a distribution to other partitions
    final var processor =
        new DeploymentCreateProcessor(
            processingState,
            bpmnBehaviors,
            writers,
            keyGenerator,
            featureFlags,
            distributionBehavior,
            config,
            clock,
            cslCheck,
            expressionLanguageMetrics,
            processDefinitionMetrics);

    typedRecordProcessors.onCommand(ValueType.DEPLOYMENT, CREATE, processor);

    // periodically retries deployment distribution
    final var deploymentRedistributor =
        new DeploymentRedistributionScheduler(
            deploymentDistributionCommandSender,
            scheduledTaskStateSupplier.get().getDeploymentState(),
            routingInfo);
    typedRecordProcessors.withListener(deploymentRedistributor);

    // on other partitions DISTRIBUTE command is received and processed
    final DeploymentDistributeProcessor deploymentDistributeProcessor =
        new DeploymentDistributeProcessor(
            processingState, deploymentDistributionCommandSender, writers, keyGenerator);
    typedRecordProcessors.onCommand(
        ValueType.DEPLOYMENT, DeploymentIntent.DISTRIBUTE, deploymentDistributeProcessor);

    // completes the deployment distribution
    final var completeDeploymentDistributionProcessor =
        new DeploymentDistributionCompleteProcessor(processingState.getDeploymentState(), writers);
    typedRecordProcessors.onCommand(
        ValueType.DEPLOYMENT_DISTRIBUTION,
        DeploymentDistributionIntent.COMPLETE,
        completeDeploymentDistributionProcessor);
  }

  private static void addIncidentProcessors(
      final ProcessingState processingState,
      final TypedRecordProcessor<ProcessInstanceRecord> bpmnStreamProcessor,
      final TypedRecordProcessor<UserTaskRecord> userTaskProcessor,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final BpmnJobActivationBehavior jobActivationBehavior,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck,
      final IncidentMetrics incidentMetrics) {
    IncidentEventProcessors.addProcessors(
        typedRecordProcessors,
        processingState,
        bpmnStreamProcessor,
        userTaskProcessor,
        writers,
        jobActivationBehavior,
        cslCheck,
        tenantCheck,
        incidentMetrics);
  }

  private static void addMessageProcessors(
      final int partitionId,
      final BpmnBehaviorsImpl bpmnBehaviors,
      final SubscriptionCommandSender subscriptionCommandSender,
      final MutableProcessingState processingState,
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final EngineConfiguration config,
      final FeatureFlags featureFlags,
      final CommandDistributionBehavior commandDistributionBehavior,
      final InstantSource clock,
      final RoutingInfo routingInfo,
      final AuthorizationCheckPort authzService,
      final LazyTokenClaimsConverter claimsConverter,
      final EngineSecurityConfig securityConfig,
      final MessageCorrelationMetrics messageCorrelationMetrics) {
    MessageEventProcessors.addMessageProcessors(
        partitionId,
        bpmnBehaviors,
        typedRecordProcessors,
        processingState,
        scheduledTaskStateFactory,
        subscriptionCommandSender,
        writers,
        config,
        featureFlags,
        commandDistributionBehavior,
        clock,
        routingInfo,
        authzService,
        claimsConverter,
        securityConfig,
        messageCorrelationMetrics);
  }

  private static void addDecisionProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final DecisionBehavior decisionBehavior,
      final Writers writers,
      final MutableProcessingState processingState,
      final StorageOrdinalProvider storageOrdinalProvider,
      final CslAuthorizationCheck cslCheck) {

    final DecisionEvaluationEvaluateProcessor decisionEvaluationEvaluateProcessor =
        new DecisionEvaluationEvaluateProcessor(
            decisionBehavior,
            processingState.getKeyGenerator(),
            storageOrdinalProvider,
            writers,
            cslCheck);
    typedRecordProcessors.onCommand(
        ValueType.DECISION_EVALUATION,
        DecisionEvaluationIntent.EVALUATE,
        decisionEvaluationEvaluateProcessor);
  }

  private static void addResourceDeletionProcessors(
      final int partitionId,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final MutableProcessingState processingState,
      final CommandDistributionBehavior commandDistributionBehavior,
      final BpmnBehaviors bpmnBehaviors,
      final PermissionsBehavior permissionsBehavior,
      final CslTenantCheck tenantCheck,
      final ProcessDefinitionMetrics processDefinitionMetrics,
      final RoutingInfo routingInfo,
      final StartEventHandover startEventHandover) {
    final var resourceDeletionProcessor =
        new ResourceDeletionDeleteProcessor(
            writers,
            processingState.getKeyGenerator(),
            processingState,
            commandDistributionBehavior,
            bpmnBehaviors,
            permissionsBehavior,
            tenantCheck,
            processDefinitionMetrics,
            routingInfo,
            startEventHandover);
    typedRecordProcessors.onCommand(
        ValueType.RESOURCE_DELETION, ResourceDeletionIntent.DELETE, resourceDeletionProcessor);

    final var deleteCompleteProcessor =
        new ProcessDeleteCompleteProcessor(
            partitionId, writers, processingState, commandDistributionBehavior);
    typedRecordProcessors.onCommand(
        ValueType.PROCESS, ProcessIntent.DELETE_COMPLETE, deleteCompleteProcessor);
  }

  private static void addProcessDefinitionSuspensionProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final MutableProcessingState processingState,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck,
      final CommandDistributionBehavior commandDistributionBehavior,
      final StartEventHandover startEventHandover,
      final SuspensionMetrics suspensionMetrics) {
    final var keyGenerator = processingState.getKeyGenerator();
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_DEFINITION_SUSPENSION,
        ProcessDefinitionSuspensionIntent.SUSPEND,
        new ProcessDefinitionSuspensionSuspendProcessor(
            processingState,
            keyGenerator,
            writers,
            cslCheck,
            tenantCheck,
            commandDistributionBehavior,
            startEventHandover,
            suspensionMetrics));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_DEFINITION_SUSPENSION,
        ProcessDefinitionSuspensionIntent.RESUME,
        new ProcessDefinitionSuspensionResumeProcessor(
            processingState,
            keyGenerator,
            writers,
            cslCheck,
            tenantCheck,
            commandDistributionBehavior,
            startEventHandover,
            suspensionMetrics));
  }

  private static void addResourceFetchProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final ProcessingState processingState,
      final PermissionsBehavior permissionsBehavior,
      final CslTenantCheck tenantCheck,
      final EngineConfiguration config) {
    final var resourceFetchProcessor =
        new ResourceFetchProcessor(writers, processingState, permissionsBehavior, tenantCheck);
    typedRecordProcessors.onCommand(
        ValueType.RESOURCE, ResourceIntent.FETCH, resourceFetchProcessor);
    // Migration to reexport resources to secondary storage
    typedRecordProcessors.withListener(
        new RpaReexportMigrator(
            config.isEnableRpaReexportMigration(), processingState.getResourceState()));
    typedRecordProcessors.onCommand(
        ValueType.RESOURCE_REEXPORT,
        ResourceReexportIntent.START,
        new ResourceReexportStartProcessor(writers));
    typedRecordProcessors.onCommand(
        ValueType.RESOURCE_REEXPORT,
        ResourceReexportIntent.REEXPORT,
        new ResourceReexportReexportProcessor(writers, processingState));

    // Startup cleanup to restore stray resting PENDING_DELETION process definitions
    typedRecordProcessors.withListener(
        new ProcessDefinitionRestoreTrigger(
            config.isEnableProcessDefinitionRestore(), processingState.getProcessState()));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_DEFINITION_RESTORE,
        ProcessDefinitionRestoreIntent.START,
        new ProcessDefinitionRestoreStartProcessor(writers, processingState.getProcessState()));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_DEFINITION_RESTORE,
        ProcessDefinitionRestoreIntent.CONTINUE,
        new ProcessDefinitionRestoreContinueProcessor(writers, processingState));
  }

  private static void addSignalBroadcastProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final BpmnBehaviorsImpl bpmnBehaviors,
      final Writers writers,
      final MutableProcessingState processingState,
      final CommandDistributionBehavior commandDistributionBehavior,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck) {
    final var signalBroadcastProcessor =
        new SignalBroadcastProcessor(
            writers,
            processingState.getKeyGenerator(),
            processingState,
            bpmnBehaviors.stateBehavior(),
            bpmnBehaviors.eventTriggerBehavior(),
            commandDistributionBehavior,
            cslCheck,
            tenantCheck,
            bpmnBehaviors.variableBehavior(),
            bpmnBehaviors.storageOrdinalProvider(),
            bpmnBehaviors.caseBehavior());
    typedRecordProcessors.onCommand(
        ValueType.SIGNAL, SignalIntent.BROADCAST, signalBroadcastProcessor);
  }

  private static void addConditionalEvaluationProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final BpmnBehaviors bpmnBehaviors,
      final Writers writers,
      final MutableProcessingState processingState,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck) {
    final var conditionalEvaluationProcessor =
        new ConditionalEvaluationEvaluateProcessor(
            writers,
            processingState.getKeyGenerator(),
            processingState,
            bpmnBehaviors.stateBehavior(),
            bpmnBehaviors.eventTriggerBehavior(),
            cslCheck,
            tenantCheck,
            bpmnBehaviors.expressionProcessor(),
            bpmnBehaviors.storageOrdinalProvider(),
            bpmnBehaviors.caseBehavior());
    typedRecordProcessors.onCommand(
        ValueType.CONDITIONAL_EVALUATION,
        ConditionalEvaluationIntent.EVALUATE,
        conditionalEvaluationProcessor);
  }

  private static void addUserTaskProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final TypedRecordProcessor<UserTaskRecord> userTaskProcessor) {

    UserTaskIntent.commands()
        .forEach(
            intent ->
                typedRecordProcessors.onCommand(ValueType.USER_TASK, intent, userTaskProcessor));
  }

  private static void addCommandDistributionProcessors(
      final CommandDistributionBehavior commandDistributionBehavior,
      final Supplier<ScheduledTaskState> scheduledTaskStateSupplier,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final ProcessingState processingState,
      final KeyGenerator keyGenerator,
      final int partitionId,
      final int staticPartitionsCount,
      final EngineConfiguration config) {

    {
      final var scheduledTaskState = scheduledTaskStateSupplier.get();
      // periodically retries command distribution
      // Note that the CommandRedistributionScheduler runs in a separate actor, so it must not use
      // the same
      // state as the StreamProcessors as it runs in another RocksDB transaction as well.
      // It can only use the state from scheduledTaskStateSupplier.
      typedRecordProcessors.withListener(
          new CommandRedistributionScheduler(
              commandDistributionBehavior.withScheduledState(
                  scheduledTaskState.getDistributionState()),
              RoutingInfo.dynamic(
                  scheduledTaskState.getRoutingState(),
                  RoutingInfo.forStaticPartitions(staticPartitionsCount)),
              config));
    }

    final var distributionState = processingState.getDistributionState();
    typedRecordProcessors.onCommand(
        ValueType.COMMAND_DISTRIBUTION,
        CommandDistributionIntent.ACKNOWLEDGE,
        new CommandDistributionAcknowledgeProcessor(
            commandDistributionBehavior, distributionState, writers));
    typedRecordProcessors.onCommand(
        ValueType.COMMAND_DISTRIBUTION,
        CommandDistributionIntent.FINISH,
        new CommandDistributionFinishProcessor(commandDistributionBehavior));
    typedRecordProcessors.onCommand(
        ValueType.COMMAND_DISTRIBUTION,
        CommandDistributionIntent.CONTINUE,
        new CommandDistributionContinueProcessor(distributionState, writers));
    typedRecordProcessors.onCommand(
        ValueType.COMMAND_DISTRIBUTION,
        CommandDistributionIntent.COMPLETE_PARTITION,
        new CommandDistributionCompletePartitionProcessor(
            commandDistributionBehavior, keyGenerator, writers, partitionId));

    typedRecordProcessors.withListener(commandDistributionBehavior);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.db.rdbms.RdbmsSchemaManagerRegistry;
import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.RdbmsServiceFactory;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.HistoryDeletionConfig;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.db.rdbms.write.service.HistoryDeletionService;
import io.camunda.exporter.rdbms.RdbmsExporter.Builder;
import io.camunda.exporter.rdbms.cache.RdbmsCacheRegistry;
import io.camunda.exporter.rdbms.handlers.AgentDefinitionExportHandler;
import io.camunda.exporter.rdbms.handlers.AgentHistoryExportHandler;
import io.camunda.exporter.rdbms.handlers.AgentInstanceExportHandler;
import io.camunda.exporter.rdbms.handlers.AuditLogExportHandler;
import io.camunda.exporter.rdbms.handlers.CaseExportHandler;
import io.camunda.exporter.rdbms.handlers.CaseStageExportHandler;
import io.camunda.exporter.rdbms.handlers.ClusterVariableExportHandler;
import io.camunda.exporter.rdbms.handlers.CorrelatedMessageSubscriptionFromMessageStartEventSubscriptionExportHandler;
import io.camunda.exporter.rdbms.handlers.CorrelatedMessageSubscriptionFromProcessMessageSubscriptionExportHandler;
import io.camunda.exporter.rdbms.handlers.DecisionDefinitionExportHandler;
import io.camunda.exporter.rdbms.handlers.DecisionInstanceExportHandler;
import io.camunda.exporter.rdbms.handlers.DecisionRequirementsExportHandler;
import io.camunda.exporter.rdbms.handlers.FlowNodeExportHandler;
import io.camunda.exporter.rdbms.handlers.FlowNodeInstanceIncidentExportHandler;
import io.camunda.exporter.rdbms.handlers.FlowNodeInstanceNameFromAdHocActivityHandler;
import io.camunda.exporter.rdbms.handlers.FormExportHandler;
import io.camunda.exporter.rdbms.handlers.GlobalListenerExportHandler;
import io.camunda.exporter.rdbms.handlers.GroupExportHandler;
import io.camunda.exporter.rdbms.handlers.HistoryDeletionDeletedHandler;
import io.camunda.exporter.rdbms.handlers.IncidentExportHandler;
import io.camunda.exporter.rdbms.handlers.JobExportHandler;
import io.camunda.exporter.rdbms.handlers.JobMetricsBatchExportHandler;
import io.camunda.exporter.rdbms.handlers.MappingRuleExportHandler;
import io.camunda.exporter.rdbms.handlers.MessageSubscriptionExportHandler;
import io.camunda.exporter.rdbms.handlers.MessageSubscriptionFromMessageStartEventSubscriptionExportHandler;
import io.camunda.exporter.rdbms.handlers.ProcessExportHandler;
import io.camunda.exporter.rdbms.handlers.ProcessInstanceBusinessIdExportHandler;
import io.camunda.exporter.rdbms.handlers.ProcessInstanceExportHandler;
import io.camunda.exporter.rdbms.handlers.ProcessInstanceIncidentExportHandler;
import io.camunda.exporter.rdbms.handlers.ResourceExportHandler;
import io.camunda.exporter.rdbms.handlers.RoleExportHandler;
import io.camunda.exporter.rdbms.handlers.SequenceFlowExportHandler;
import io.camunda.exporter.rdbms.handlers.TenantExportHandler;
import io.camunda.exporter.rdbms.handlers.UsageMetricExportHandler;
import io.camunda.exporter.rdbms.handlers.UserExportHandler;
import io.camunda.exporter.rdbms.handlers.UserTaskExportHandler;
import io.camunda.exporter.rdbms.handlers.VariableExportHandler;
import io.camunda.exporter.rdbms.handlers.VariableHistoryExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.BatchOperationChunkExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.BatchOperationCreatedExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.BatchOperationInitializedExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.BatchOperationLifecycleManagementExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.DecisionInstanceHistoryDeletionBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.IncidentBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.JobBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceCancellationBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceHistoryDeletionBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceMigrationBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceModificationBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceResumptionBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.batchoperation.ProcessInstanceSuspensionBatchOperationExportHandler;
import io.camunda.exporter.rdbms.handlers.waitstate.WaitStateAddUpdateHandler;
import io.camunda.exporter.rdbms.handlers.waitstate.WaitStateRemoveHandler;
import io.camunda.exporter.rdbms.replication.DelayReplicationControllerFactory;
import io.camunda.exporter.rdbms.replication.LsnReplicationControllerFactory;
import io.camunda.exporter.rdbms.replication.ReplicationControllerFactory;
import io.camunda.exporter.rdbms.replication.TimeMonitoringReplicationControllerFactory;
import io.camunda.search.entities.BatchOperationType;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuditLogTransformerRegistry;
import io.camunda.zeebe.exporter.common.waitstate.transformers.WaitStateTransformerRegistry;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.util.VisibleForTesting;
import java.time.InstantSource;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** https://docs.camunda.io/docs/next/components/zeebe/technical-concepts/process-lifecycles/ */
public class RdbmsExporterWrapper implements Exporter {

  /** The partition on which all process deployments are published */
  public static final long PROCESS_DEFINITION_PARTITION = 1L;

  private final RdbmsServiceFactory rdbmsServiceFactory;
  private final RdbmsSchemaManagerRegistry rdbmsSchemaManagerRegistry;
  private final Map<String, ExporterConfiguration> exporterConfigByPhysicalTenantId;

  private RdbmsExporter exporter;
  private RdbmsCacheRegistry cacheRegistry;

  public RdbmsExporterWrapper(
      final RdbmsServiceFactory rdbmsServiceFactory,
      final RdbmsSchemaManagerRegistry rdbmsSchemaManagerRegistry,
      final Map<String, ExporterConfiguration> exporterConfigByPhysicalTenantId) {
    this.rdbmsServiceFactory = rdbmsServiceFactory;
    this.rdbmsSchemaManagerRegistry = rdbmsSchemaManagerRegistry;
    this.exporterConfigByPhysicalTenantId = Map.copyOf(exporterConfigByPhysicalTenantId);
  }

  @Override
  public void configure(final Context context) {
    final int partitionId = context.getPartitionId();
    final var physicalTenantId = context.getPhysicalTenantId();

    // The RDBMS exporter is provisioned outside the Broker via Spring, so the broker-supplied
    // context configuration is not physical-tenant aware; resolve the config for this physical
    // tenant from the factory-supplied map instead (see #57804).
    final var config = exporterConfigByPhysicalTenantId.get(physicalTenantId);
    if (config == null) {
      throw new ExporterException(
          "No RDBMS exporter configuration for physical tenant '%s'; known physical tenants: %s"
              .formatted(physicalTenantId, exporterConfigByPhysicalTenantId.keySet()));
    }
    config.validate(); // throws exception if configuration is invalid

    final var rdbmsWriterConfig =
        config.createRdbmsWriterConfig(partitionId, physicalTenantId, context.clock());
    // Use the partition-scoped meter registry so the writer metrics inherit the partition and
    // physicalTenant common tags, consistent with the other exporter metrics.
    final var rdbmsService =
        rdbmsServiceFactory.createRdbmsService(physicalTenantId, context.getMeterRegistry());
    final RdbmsWriters rdbmsWriters = rdbmsService.createWriter(rdbmsWriterConfig);

    final var builder =
        new RdbmsExporter.Builder()
            .context(context)
            .partitionId(partitionId)
            .physicalTenantId(physicalTenantId)
            .flushInterval(config.getFlushInterval())
            .queueSize(config.getQueueSize())
            .rdbmsWriter(rdbmsWriters);

    cacheRegistry = new RdbmsCacheRegistry(config, rdbmsService, context.getMeterRegistry());

    final var historyCleanupService =
        new HistoryCleanupService(
            rdbmsWriterConfig,
            rdbmsWriters,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());
    builder.historyCleanupService(historyCleanupService);
    final var historyDeletionService =
        new HistoryDeletionService(
            rdbmsWriters,
            rdbmsService.getHistoryDeletionDbReader(),
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getDecisionInstanceReader(),
            new HistoryDeletionConfig(
                config.getHistoryDeletion().getDelayBetweenRuns(),
                config.getHistoryDeletion().getMaxDelayBetweenRuns(),
                config.getHistoryDeletion().getQueueBatchSize(),
                config.getHistoryDeletion().getDependentRowLimit()),
            context.clock());
    builder.historyDeletionService(historyDeletionService);
    configureReplicationController(
        config, builder, rdbmsService, rdbmsWriters, partitionId, context.clock());

    createHandlers(partitionId, rdbmsWriters, builder, config, historyCleanupService);
    createBatchOperationHandlers(rdbmsWriters, builder, historyCleanupService);

    exporter = builder.rdbmsSchemaManagerRegistry(rdbmsSchemaManagerRegistry).build();
  }

  private void configureReplicationController(
      final ExporterConfiguration config,
      final Builder builder,
      final RdbmsService rdbmsService,
      final RdbmsWriters rdbmsWriters,
      final int partitionId,
      final InstantSource clock) {
    if (!config.getAsyncReplication().isEnabled()) {
      builder.replicationControllerFactory(ReplicationControllerFactory.noop());
      return;
    }

    switch (config.getAsyncReplication().getType()) {
      case LOG_SEQ ->
          builder.replicationControllerFactory(
              new LsnReplicationControllerFactory(
                  rdbmsService.getReplicationLsnProviderFactory(),
                  config.getAsyncReplication(),
                  partitionId,
                  clock,
                  rdbmsWriters.getMetrics()));
      case TIME_LAG ->
          builder.replicationControllerFactory(
              new TimeMonitoringReplicationControllerFactory(
                  rdbmsService.getReplicationLagProviderFactory(),
                  config.getAsyncReplication(),
                  partitionId,
                  clock,
                  rdbmsWriters.getMetrics()));
      case DELAY ->
          builder.replicationControllerFactory(
              new DelayReplicationControllerFactory(
                  config.getAsyncReplication(), partitionId, clock, rdbmsWriters.getMetrics()));
      default ->
          throw new IllegalArgumentException(
              "Unknown replication type: " + config.getAsyncReplication().getType());
    }
  }

  @Override
  public void open(final Controller controller) {
    exporter.open(controller);
  }

  @Override
  public void close() {
    exporter.close();
  }

  @Override
  public void export(final Record<?> record) {
    exporter.export(record);
  }

  @Override
  public void purge() throws Exception {
    exporter.purge();
  }

  @VisibleForTesting("Allows verification of handler registration in tests")
  RdbmsExporter getExporter() {
    return exporter;
  }

  private void createHandlers(
      final int partitionId,
      final RdbmsWriters rdbmsWriters,
      final Builder builder,
      final ExporterConfiguration config,
      final HistoryCleanupService historyCleanupService) {

    builder.withHandler(
        ValueType.PROCESS,
        new ProcessExportHandler(
            rdbmsWriters.getProcessDefinitionWriter(),
            cacheRegistry.processCache(),
            config.getExtensionProperties(),
            partitionId == PROCESS_DEFINITION_PARTITION));

    if (partitionId == PROCESS_DEFINITION_PARTITION) {
      builder.withHandler(
          ValueType.MAPPING_RULE,
          new MappingRuleExportHandler(rdbmsWriters.getMappingRuleWriter()));
      builder.withHandler(
          ValueType.TENANT, new TenantExportHandler(rdbmsWriters.getTenantWriter()));
      builder.withHandler(ValueType.ROLE, new RoleExportHandler(rdbmsWriters.getRoleWriter()));
      builder.withHandler(ValueType.USER, new UserExportHandler(rdbmsWriters.getUserWriter()));
      builder.withHandler(ValueType.GROUP, new GroupExportHandler(rdbmsWriters.getGroupWriter()));
      builder.withHandler(
          ValueType.AUTHORIZATION,
          new AuthorizationExportHandler(rdbmsWriters.getAuthorizationWriter()));
      builder.withHandler(
          ValueType.DECISION,
          new DecisionDefinitionExportHandler(
              rdbmsWriters.getDecisionDefinitionWriter(),
              cacheRegistry.decisionRequirementsCache()));
      builder.withHandler(
          ValueType.DECISION_REQUIREMENTS,
          new DecisionRequirementsExportHandler(
              rdbmsWriters.getDecisionRequirementsWriter(),
              cacheRegistry.decisionRequirementsCache()));
      builder.withHandler(ValueType.FORM, new FormExportHandler(rdbmsWriters.getFormWriter()));
      builder.withHandler(
          ValueType.CLUSTER_VARIABLE,
          new ClusterVariableExportHandler(rdbmsWriters.getClusterVariableWriter()));
      builder.withHandler(
          ValueType.GLOBAL_LISTENER,
          new GlobalListenerExportHandler(rdbmsWriters.getGlobalListenerWriter()));
      builder.withHandler(
          ValueType.RESOURCE, new ResourceExportHandler(rdbmsWriters.getResourceWriter()));
      builder.withHandler(
          ValueType.AGENT_DEFINITION,
          new AgentDefinitionExportHandler(rdbmsWriters.getAgentDefinitionWriter()));
    }

    builder.withHandler(
        ValueType.DECISION_EVALUATION,
        new DecisionInstanceExportHandler(rdbmsWriters.getDecisionInstanceWriter()));
    builder.withHandler(
        ValueType.INCIDENT,
        new IncidentExportHandler(
            rdbmsWriters.getIncidentWriter(),
            cacheRegistry.processCache(),
            rdbmsWriters.getTreePathSize()));
    builder.withHandler(
        ValueType.INCIDENT,
        new ProcessInstanceIncidentExportHandler(rdbmsWriters.getProcessInstanceWriter()));
    builder.withHandler(
        ValueType.INCIDENT,
        new FlowNodeInstanceIncidentExportHandler(rdbmsWriters.getFlowNodeInstanceWriter()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new ProcessInstanceExportHandler(
            rdbmsWriters.getProcessInstanceWriter(),
            historyCleanupService,
            cacheRegistry.processCache(),
            rdbmsWriters.getTreePathSize()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE_BUSINESS_ID,
        new ProcessInstanceBusinessIdExportHandler(rdbmsWriters.getProcessInstanceWriter()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new FlowNodeExportHandler(
            rdbmsWriters.getFlowNodeInstanceWriter(),
            cacheRegistry.processCache(),
            rdbmsWriters.getTreePathSize()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new FlowNodeInstanceNameFromAdHocActivityHandler(
            rdbmsWriters.getFlowNodeInstanceWriter(), cacheRegistry.processCache()));
    builder.withHandler(
        ValueType.VARIABLE, new VariableExportHandler(rdbmsWriters.getVariableWriter()));
    builder.withHandler(
        ValueType.USER_TASK,
        new UserTaskExportHandler(rdbmsWriters.getUserTaskWriter(), cacheRegistry.processCache()));
    builder.withHandler(ValueType.CASE, new CaseExportHandler(rdbmsWriters.getCaseWriter()));
    builder.withHandler(
        ValueType.CASE_STAGE, new CaseStageExportHandler(rdbmsWriters.getCaseWriter()));
    builder.withHandler(ValueType.JOB, new JobExportHandler(rdbmsWriters.getJobWriter()));
    builder.withHandler(
        ValueType.AGENT_INSTANCE,
        new AgentInstanceExportHandler(rdbmsWriters.getAgentInstanceWriter()));
    builder.withHandler(
        ValueType.AGENT_HISTORY,
        new AgentHistoryExportHandler(rdbmsWriters.getAgentHistoryWriter()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new SequenceFlowExportHandler(rdbmsWriters.getSequenceFlowWriter()));
    builder.withHandler(
        ValueType.USAGE_METRIC,
        new UsageMetricExportHandler(
            rdbmsWriters.getUsageMetricWriter(), rdbmsWriters.getUsageMetricTUWriter()));
    builder.withHandler(
        ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
        new MessageSubscriptionExportHandler(
            rdbmsWriters.getMessageSubscriptionWriter(),
            cacheRegistry.processCache(),
            config.getExtensionProperties()));
    builder.withHandler(
        ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
        new CorrelatedMessageSubscriptionFromProcessMessageSubscriptionExportHandler(
            rdbmsWriters.getCorrelatedMessageSubscriptionWriter()));
    builder.withHandler(
        ValueType.MESSAGE_START_EVENT_SUBSCRIPTION,
        new CorrelatedMessageSubscriptionFromMessageStartEventSubscriptionExportHandler(
            rdbmsWriters.getCorrelatedMessageSubscriptionWriter()));
    builder.withHandler(
        ValueType.MESSAGE_START_EVENT_SUBSCRIPTION,
        new MessageSubscriptionFromMessageStartEventSubscriptionExportHandler(
            rdbmsWriters.getMessageSubscriptionWriter(),
            cacheRegistry.processCache(),
            config.getExtensionProperties()));
    builder.withHandler(
        ValueType.HISTORY_DELETION,
        new HistoryDeletionDeletedHandler(rdbmsWriters.getHistoryDeletionWriter()));
    builder.withHandler(
        ValueType.JOB_METRICS_BATCH,
        new JobMetricsBatchExportHandler(rdbmsWriters.getJobMetricsBatchWriter()));

    if (config.getAuditLog().isEnabled()) {
      registerAuditLogHandlers(rdbmsWriters, builder, config, partitionId);
      // the history follows the audit log check, so it is registered only with the audit log
      if (config.getAuditLog().isVariableHistoryEnabled()) {
        builder.withHandler(
            ValueType.VARIABLE,
            new VariableHistoryExportHandler(
                rdbmsWriters.getVariableHistoryWriter(), config.getAuditLog()));
      }
    }

    if (config.getWaitState().isEnabled()) {
      registerWaitStateHandlers(rdbmsWriters, builder);
    }
  }

  private void createBatchOperationHandlers(
      final RdbmsWriters rdbmsWriters,
      final Builder builder,
      final HistoryCleanupService historyCleanupService) {
    builder.withHandler(
        ValueType.BATCH_OPERATION_CREATION,
        new BatchOperationCreatedExportHandler(
            rdbmsWriters.getBatchOperationWriter(),
            historyCleanupService,
            cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.BATCH_OPERATION_INITIALIZATION,
        new BatchOperationInitializedExportHandler(rdbmsWriters.getBatchOperationWriter()));
    builder.withHandler(
        ValueType.BATCH_OPERATION_CHUNK,
        new BatchOperationChunkExportHandler(rdbmsWriters.getBatchOperationWriter()));
    builder.withHandler(
        ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
        new BatchOperationLifecycleManagementExportHandler(
            rdbmsWriters.getBatchOperationWriter(),
            historyCleanupService,
            cacheRegistry.batchOperationCache()));

    // Handlers per batch operation to track status
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new ProcessInstanceCancellationBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new ProcessInstanceSuspensionBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE,
        new ProcessInstanceResumptionBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.INCIDENT,
        new IncidentBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE_MIGRATION,
        new ProcessInstanceMigrationBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.PROCESS_INSTANCE_MODIFICATION,
        new ProcessInstanceModificationBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
    builder.withHandler(
        ValueType.HISTORY_DELETION,
        new ProcessInstanceHistoryDeletionBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(),
            cacheRegistry.batchOperationCache(),
            BatchOperationType.DELETE_PROCESS_INSTANCE));
    builder.withHandler(
        ValueType.HISTORY_DELETION,
        new DecisionInstanceHistoryDeletionBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(),
            cacheRegistry.batchOperationCache(),
            BatchOperationType.DELETE_DECISION_INSTANCE));
    builder.withHandler(
        ValueType.JOB,
        new JobBatchOperationExportHandler(
            rdbmsWriters.getBatchOperationWriter(), cacheRegistry.batchOperationCache()));
  }

  private void registerAuditLogHandlers(
      final RdbmsWriters rdbmsWriters,
      final Builder builder,
      final ExporterConfiguration config,
      final int partitionId) {
    final Set<AuditLogTransformer<?>> transformers = new HashSet<>();
    transformers.addAll(AuditLogTransformerRegistry.createAllPartitionTransformers());

    if (partitionId == PROCESS_DEFINITION_PARTITION) {
      transformers.addAll(AuditLogTransformerRegistry.createPartitionSpecificTransformers());
    }

    transformers.forEach(
        transformer ->
            builder.withHandler(
                transformer.config().valueType(),
                new AuditLogExportHandler<>(
                    rdbmsWriters.getAuditLogWriter(), transformer, config.getAuditLog())));
  }

  private void registerWaitStateHandlers(final RdbmsWriters rdbmsWriters, final Builder builder) {
    final var waitStateWriter = rdbmsWriters.getWaitStateWriter();
    final var objectMapper = new ObjectMapper();

    WaitStateTransformerRegistry.createAllTransformers()
        .forEach(
            transformer -> {
              builder.withHandler(
                  transformer.config().valueType(),
                  new WaitStateAddUpdateHandler<>(waitStateWriter, transformer, objectMapper));
              builder.withHandler(
                  transformer.config().valueType(),
                  new WaitStateRemoveHandler<>(waitStateWriter, transformer));
            });
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableSet;
import io.camunda.exporter.cache.ExporterEntityCacheProvider;
import io.camunda.exporter.cache.form.CachedFormEntity;
import io.camunda.exporter.config.ConnectionTypes;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.errorhandling.Error;
import io.camunda.exporter.errorhandling.ErrorHandler;
import io.camunda.exporter.errorhandling.ErrorHandlers;
import io.camunda.exporter.handlers.AgentDefinitionHandler;
import io.camunda.exporter.handlers.AgentHistoryHandler;
import io.camunda.exporter.handlers.AgentInstanceHandler;
import io.camunda.exporter.handlers.AuthorizationCreatedUpdatedHandler;
import io.camunda.exporter.handlers.AuthorizationDeletedHandler;
import io.camunda.exporter.handlers.CaseHandler;
import io.camunda.exporter.handlers.CaseStageDeletedHandler;
import io.camunda.exporter.handlers.CaseStageHandler;
import io.camunda.exporter.handlers.ClusterVariableCreatedUpdatedHandler;
import io.camunda.exporter.handlers.ClusterVariableDeletedHandler;
import io.camunda.exporter.handlers.CorrelatedMessageSubscriptionFromMessageStartEventSubscriptionHandler;
import io.camunda.exporter.handlers.CorrelatedMessageSubscriptionFromProcessMessageSubscriptionHandler;
import io.camunda.exporter.handlers.DecisionEvaluationHandler;
import io.camunda.exporter.handlers.DecisionHandler;
import io.camunda.exporter.handlers.DecisionRequirementsHandler;
import io.camunda.exporter.handlers.EmbeddedFormHandler;
import io.camunda.exporter.handlers.ExportHandler;
import io.camunda.exporter.handlers.FlowNodeInstanceFromIncidentHandler;
import io.camunda.exporter.handlers.FlowNodeInstanceFromProcessInstanceHandler;
import io.camunda.exporter.handlers.FlowNodeInstanceNameFromAdHocActivityHandler;
import io.camunda.exporter.handlers.FormHandler;
import io.camunda.exporter.handlers.GlobalListenerCreatedUpdatedHandler;
import io.camunda.exporter.handlers.GlobalListenerDeletedHandler;
import io.camunda.exporter.handlers.GroupCreatedUpdatedHandler;
import io.camunda.exporter.handlers.GroupDeletedHandler;
import io.camunda.exporter.handlers.GroupEntityAddedHandler;
import io.camunda.exporter.handlers.GroupEntityRemovedHandler;
import io.camunda.exporter.handlers.HistoryDeletionDeletedHandler;
import io.camunda.exporter.handlers.IncidentHandler;
import io.camunda.exporter.handlers.JobBatchMetricsExportedHandler;
import io.camunda.exporter.handlers.JobHandler;
import io.camunda.exporter.handlers.ListViewFlowNodeFromIncidentHandler;
import io.camunda.exporter.handlers.ListViewFlowNodeFromJobHandler;
import io.camunda.exporter.handlers.ListViewFlowNodeFromProcessInstanceHandler;
import io.camunda.exporter.handlers.ListViewProcessInstanceBusinessIdFromProcessInstanceBusinessIdHandler;
import io.camunda.exporter.handlers.ListViewProcessInstanceFromIncidentHandler;
import io.camunda.exporter.handlers.ListViewProcessInstanceFromProcessInstanceHandler;
import io.camunda.exporter.handlers.ListViewVariableFromVariableHandler;
import io.camunda.exporter.handlers.MappingRuleCreatedUpdatedHandler;
import io.camunda.exporter.handlers.MappingRuleDeletedHandler;
import io.camunda.exporter.handlers.MessageSubscriptionFromMessageStartEventSubscriptionHandler;
import io.camunda.exporter.handlers.MessageSubscriptionFromProcessMessageSubscriptionHandler;
import io.camunda.exporter.handlers.MigratedVariableHandler;
import io.camunda.exporter.handlers.PostImporterQueueFromIncidentHandler;
import io.camunda.exporter.handlers.ProcessCreatedHandler;
import io.camunda.exporter.handlers.ProcessFullyDeletedHandler;
import io.camunda.exporter.handlers.ProcessStateHandler;
import io.camunda.exporter.handlers.ResourceCreatedHandler;
import io.camunda.exporter.handlers.ResourceDeletedHandler;
import io.camunda.exporter.handlers.RoleCreateUpdateHandler;
import io.camunda.exporter.handlers.RoleDeletedHandler;
import io.camunda.exporter.handlers.RoleMemberAddedHandler;
import io.camunda.exporter.handlers.RoleMemberRemovedHandler;
import io.camunda.exporter.handlers.SequenceFlowDeletedHandler;
import io.camunda.exporter.handlers.SequenceFlowHandler;
import io.camunda.exporter.handlers.StorageOrdinalHandler;
import io.camunda.exporter.handlers.TenantCreateUpdateHandler;
import io.camunda.exporter.handlers.TenantDeletedHandler;
import io.camunda.exporter.handlers.TenantEntityAddedHandler;
import io.camunda.exporter.handlers.TenantEntityRemovedHandler;
import io.camunda.exporter.handlers.UserCreatedUpdatedHandler;
import io.camunda.exporter.handlers.UserDeletedHandler;
import io.camunda.exporter.handlers.UserTaskCompletionVariableHandler;
import io.camunda.exporter.handlers.UserTaskCreatingHandler;
import io.camunda.exporter.handlers.UserTaskHandler;
import io.camunda.exporter.handlers.UserTaskJobBasedHandler;
import io.camunda.exporter.handlers.UserTaskProcessInstanceHandler;
import io.camunda.exporter.handlers.UserTaskVariableHandler;
import io.camunda.exporter.handlers.VariableHandler;
import io.camunda.exporter.handlers.VariableHistoryHandler;
import io.camunda.exporter.handlers.auditlog.AuditLogHandlerBuilder;
import io.camunda.exporter.handlers.batchoperation.BatchOperationChunkCreatedHandler;
import io.camunda.exporter.handlers.batchoperation.BatchOperationChunkCreatedItemHandler;
import io.camunda.exporter.handlers.batchoperation.BatchOperationCreatedHandler;
import io.camunda.exporter.handlers.batchoperation.BatchOperationInitializedHandler;
import io.camunda.exporter.handlers.batchoperation.BatchOperationLifecycleManagementHandler;
import io.camunda.exporter.handlers.batchoperation.DecisionInstanceHistoryDeletionOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceCancellationOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceHistoryDeletionOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceMigrationOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceModificationOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceResumptionOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ProcessInstanceSuspensionOperationHandler;
import io.camunda.exporter.handlers.batchoperation.ResolveIncidentOperationHandler;
import io.camunda.exporter.handlers.batchoperation.UpdateJobOperationHandler;
import io.camunda.exporter.handlers.batchoperation.listview.ListViewFromChunkItemHandler;
import io.camunda.exporter.handlers.batchoperation.listview.ListViewFromIncidentResolutionOperationHandler;
import io.camunda.exporter.handlers.batchoperation.listview.ListViewFromProcessInstanceCancellationOperationHandler;
import io.camunda.exporter.handlers.batchoperation.listview.ListViewFromProcessInstanceMigrationOperationHandler;
import io.camunda.exporter.handlers.batchoperation.listview.ListViewFromProcessInstanceModificationOperationHandler;
import io.camunda.exporter.handlers.usage.UsageMetricExportedHandler;
import io.camunda.exporter.handlers.usage.UsageMetricTUExportedHandler;
import io.camunda.exporter.handlers.waitstate.WaitStateHandlerBuilder;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import io.camunda.webapps.schema.descriptors.IndexDescriptors;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.index.AgentDefinitionIndex;
import io.camunda.webapps.schema.descriptors.index.AuditLogCleanupIndex;
import io.camunda.webapps.schema.descriptors.index.AuthorizationIndex;
import io.camunda.webapps.schema.descriptors.index.ClusterVariableIndex;
import io.camunda.webapps.schema.descriptors.index.DecisionIndex;
import io.camunda.webapps.schema.descriptors.index.DecisionRequirementsIndex;
import io.camunda.webapps.schema.descriptors.index.DeployedResourceIndex;
import io.camunda.webapps.schema.descriptors.index.FormIndex;
import io.camunda.webapps.schema.descriptors.index.GlobalListenerIndex;
import io.camunda.webapps.schema.descriptors.index.GroupIndex;
import io.camunda.webapps.schema.descriptors.index.HistoryDeletionIndex;
import io.camunda.webapps.schema.descriptors.index.MappingRuleIndex;
import io.camunda.webapps.schema.descriptors.index.ProcessIndex;
import io.camunda.webapps.schema.descriptors.index.RoleIndex;
import io.camunda.webapps.schema.descriptors.index.StorageOrdinalIndex;
import io.camunda.webapps.schema.descriptors.index.TenantIndex;
import io.camunda.webapps.schema.descriptors.index.UserIndex;
import io.camunda.webapps.schema.descriptors.template.AgentHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.AgentInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.AuditLogTemplate;
import io.camunda.webapps.schema.descriptors.template.BatchOperationTemplate;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.descriptors.template.CorrelatedMessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.DecisionInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.JobMetricsBatchTemplate;
import io.camunda.webapps.schema.descriptors.template.JobTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.descriptors.template.SequenceFlowTemplate;
import io.camunda.webapps.schema.descriptors.template.SnapshotTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.TaskTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTUTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableTemplate;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.common.auditlog.AuditLogConfiguration;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuditLogTransformerRegistry;
import io.camunda.zeebe.exporter.common.cache.ExporterEntityCacheImpl;
import io.camunda.zeebe.exporter.common.cache.batchoperation.CachedBatchOperationEntity;
import io.camunda.zeebe.exporter.common.cache.decisionRequirements.CachedDecisionRequirementsEntity;
import io.camunda.zeebe.exporter.common.cache.process.CachedProcessEntity;
import io.camunda.zeebe.exporter.common.waitstate.transformers.WaitStateTransformerRegistry;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.cache.CaffeineCacheStatsCounter;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * This is the class where teams should make their components such as handlers, and index/index
 * template descriptors available
 */
public class DefaultExporterResourceProvider implements ExporterResourceProvider {
  public static final String NAMESPACE = "zeebe.camunda.exporter.cache";

  /** The partition on which all process deployments and identity entities are published */
  public static final int PROCESS_DEFINITION_PARTITION = 1;

  private IndexDescriptors indexDescriptors;
  private Set<ExportHandler<?, ?>> exportHandlers;
  private Map<String, ErrorHandler> indicesWithCustomErrorHandlers;
  private ExporterEntityCacheImpl<String, CachedBatchOperationEntity> batchOperationCache;
  private ExporterEntityCacheImpl<String, CachedFormEntity> formCache;
  private ExporterEntityCacheImpl<Long, CachedProcessEntity> processCache;
  private ExporterEntityCacheImpl<Long, CachedDecisionRequirementsEntity> decisionRequirementsCache;
  private ObjectMapper objectMapper;

  @Override
  public void init(
      final ExporterConfiguration configuration,
      final ExporterEntityCacheProvider entityCacheProvider,
      final Context context,
      final ExporterMetadata exporterMetadata,
      final ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
    final var globalPrefix = configuration.getConnect().getIndexPrefix();
    final var isElasticsearch =
        ConnectionTypes.isElasticSearch(configuration.getConnect().getType());
    indexDescriptors = new IndexDescriptors(globalPrefix, isElasticsearch);
    final var meterRegistry = context.getMeterRegistry();
    final var partitionId = context.getPartitionId();

    batchOperationCache =
        new ExporterEntityCacheImpl<>(
            configuration.getBatchOperationCache().getMaxCacheSize(),
            entityCacheProvider.getBatchOperationCacheLoader(
                indexDescriptors.get(BatchOperationTemplate.class).getActiveNames()),
            new CaffeineCacheStatsCounter(NAMESPACE, "batchOperation", meterRegistry));

    processCache =
        new ExporterEntityCacheImpl<>(
            configuration.getProcessCache().getMaxCacheSize(),
            entityCacheProvider.getProcessCacheLoader(
                indexDescriptors.get(ProcessIndex.class).getFullQualifiedName(),
                configuration.getExtensionProperties()),
            new CaffeineCacheStatsCounter(NAMESPACE, "process", meterRegistry));

    decisionRequirementsCache =
        new ExporterEntityCacheImpl<>(
            configuration.getDecisionRequirementsCache().getMaxCacheSize(),
            entityCacheProvider.getDecisionRequirementsCacheLoader(
                indexDescriptors.get(DecisionRequirementsIndex.class).getFullQualifiedName()),
            new CaffeineCacheStatsCounter(NAMESPACE, "decisionRequirements", meterRegistry));

    formCache =
        new ExporterEntityCacheImpl<>(
            configuration.getFormCache().getMaxCacheSize(),
            entityCacheProvider.getFormCacheLoader(
                indexDescriptors.get(FormIndex.class).getFullQualifiedName()),
            new CaffeineCacheStatsCounter(NAMESPACE, "form", meterRegistry));

    exportHandlers = new LinkedHashSet<>();
    exportHandlers.addAll(
        ImmutableSet.of(
            new RoleCreateUpdateHandler(
                indexDescriptors.get(RoleIndex.class).getFullQualifiedName()),
            new RoleDeletedHandler(indexDescriptors.get(RoleIndex.class).getFullQualifiedName()),
            new RoleMemberAddedHandler(
                indexDescriptors.get(RoleIndex.class).getFullQualifiedName()),
            new RoleMemberRemovedHandler(
                indexDescriptors.get(RoleIndex.class).getFullQualifiedName()),
            new UserCreatedUpdatedHandler(
                indexDescriptors.get(UserIndex.class).getFullQualifiedName()),
            new UserDeletedHandler(indexDescriptors.get(UserIndex.class).getFullQualifiedName()),
            new AuthorizationCreatedUpdatedHandler(
                indexDescriptors.get(AuthorizationIndex.class).getFullQualifiedName()),
            new AuthorizationDeletedHandler(
                indexDescriptors.get(AuthorizationIndex.class).getFullQualifiedName()),
            new TenantCreateUpdateHandler(
                indexDescriptors.get(TenantIndex.class).getFullQualifiedName()),
            new TenantDeletedHandler(
                indexDescriptors.get(TenantIndex.class).getFullQualifiedName()),
            new TenantEntityAddedHandler(
                indexDescriptors.get(TenantIndex.class).getFullQualifiedName()),
            new TenantEntityRemovedHandler(
                indexDescriptors.get(TenantIndex.class).getFullQualifiedName()),
            new GroupCreatedUpdatedHandler(
                indexDescriptors.get(GroupIndex.class).getFullQualifiedName()),
            new GroupEntityAddedHandler(
                indexDescriptors.get(GroupIndex.class).getFullQualifiedName()),
            new GroupEntityRemovedHandler(
                indexDescriptors.get(GroupIndex.class).getFullQualifiedName()),
            new GroupDeletedHandler(indexDescriptors.get(GroupIndex.class).getFullQualifiedName()),
            new DecisionHandler(
                indexDescriptors.get(DecisionIndex.class).getFullQualifiedName(),
                decisionRequirementsCache),
            new AgentDefinitionHandler(
                indexDescriptors.get(AgentDefinitionIndex.class).getFullQualifiedName()),
            new ListViewProcessInstanceFromProcessInstanceHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(), processCache),
            new ListViewProcessInstanceBusinessIdFromProcessInstanceBusinessIdHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()),
            new ListViewFlowNodeFromIncidentHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()),
            new ListViewProcessInstanceFromIncidentHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()),
            new ListViewFlowNodeFromJobHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()),
            new ListViewFlowNodeFromProcessInstanceHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()),
            new ListViewVariableFromVariableHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
                configuration.getIndex().getVariableSizeThreshold()),
            new ClusterVariableCreatedUpdatedHandler(
                indexDescriptors.get(ClusterVariableIndex.class).getFullQualifiedName(),
                configuration.getIndex().getVariableSizeThreshold()),
            new ClusterVariableDeletedHandler(
                indexDescriptors.get(ClusterVariableIndex.class).getFullQualifiedName()),
            new VariableHandler(
                indexDescriptors.get(VariableTemplate.class).getFullQualifiedName(),
                configuration.getIndex().getVariableSizeThreshold()),
            new DecisionRequirementsHandler(
                indexDescriptors.get(DecisionRequirementsIndex.class).getFullQualifiedName(),
                decisionRequirementsCache),
            new PostImporterQueueFromIncidentHandler(
                indexDescriptors.get(PostImporterQueueTemplate.class).getFullQualifiedName()),
            new FlowNodeInstanceFromIncidentHandler(
                indexDescriptors.get(FlowNodeInstanceTemplate.class).getFullQualifiedName()),
            new FlowNodeInstanceFromProcessInstanceHandler(
                indexDescriptors.get(FlowNodeInstanceTemplate.class).getFullQualifiedName(),
                processCache),
            new FlowNodeInstanceNameFromAdHocActivityHandler(
                indexDescriptors.get(FlowNodeInstanceTemplate.class).getFullQualifiedName(),
                processCache),
            new IncidentHandler(
                indexDescriptors.get(IncidentTemplate.class).getFullQualifiedName(), processCache),
            new SequenceFlowHandler(
                indexDescriptors.get(SequenceFlowTemplate.class).getFullQualifiedName()),
            new SequenceFlowDeletedHandler(
                indexDescriptors.get(SequenceFlowTemplate.class).getFullQualifiedName()),
            new DecisionEvaluationHandler(
                indexDescriptors.get(DecisionInstanceTemplate.class).getFullQualifiedName()),
            new ProcessCreatedHandler(
                indexDescriptors.get(ProcessIndex.class).getFullQualifiedName(),
                processCache,
                configuration.getExtensionProperties(),
                partitionId == PROCESS_DEFINITION_PARTITION),
            new EmbeddedFormHandler(indexDescriptors.get(FormIndex.class).getFullQualifiedName()),
            new FormHandler(
                indexDescriptors.get(FormIndex.class).getFullQualifiedName(), formCache),
            new HistoryDeletionDeletedHandler(
                indexDescriptors.get(HistoryDeletionIndex.class).getFullQualifiedName()),
            new StorageOrdinalHandler(
                indexDescriptors.get(StorageOrdinalIndex.class).getFullQualifiedName()),
            new MessageSubscriptionFromProcessMessageSubscriptionHandler(
                indexDescriptors.get(MessageSubscriptionTemplate.class).getFullQualifiedName(),
                exporterMetadata,
                processCache,
                configuration.getExtensionProperties()),
            new MessageSubscriptionFromMessageStartEventSubscriptionHandler(
                indexDescriptors.get(MessageSubscriptionTemplate.class).getFullQualifiedName(),
                processCache,
                configuration.getExtensionProperties()),
            new UserTaskCreatingHandler(
                indexDescriptors.get(TaskTemplate.class).getFullQualifiedName(),
                formCache,
                processCache,
                exporterMetadata),
            new UserTaskHandler(
                indexDescriptors.get(TaskTemplate.class).getFullQualifiedName(),
                processCache,
                exporterMetadata),
            new UserTaskJobBasedHandler(
                indexDescriptors.get(TaskTemplate.class).getFullQualifiedName(),
                formCache,
                processCache,
                exporterMetadata,
                objectMapper),
            new UserTaskProcessInstanceHandler(
                indexDescriptors.get(TaskTemplate.class).getFullQualifiedName()),
            new UserTaskVariableHandler(
                indexDescriptors.get(TaskTemplate.class).getFullQualifiedName(),
                configuration.getIndex().getVariableSizeThreshold(),
                processCache,
                configuration.isSkipVariableWriteWithoutUserTasks()),
            new UserTaskCompletionVariableHandler(
                indexDescriptors.get(SnapshotTaskVariableTemplate.class).getFullQualifiedName(),
                configuration.getIndex().getVariableSizeThreshold(),
                objectMapper),
            new MappingRuleCreatedUpdatedHandler(
                indexDescriptors.get(MappingRuleIndex.class).getFullQualifiedName()),
            new MappingRuleDeletedHandler(
                indexDescriptors.get(MappingRuleIndex.class).getFullQualifiedName()),
            new AgentInstanceHandler(
                indexDescriptors.get(AgentInstanceTemplate.class).getFullQualifiedName()),
            new AgentHistoryHandler(
                indexDescriptors.get(AgentHistoryTemplate.class).getFullQualifiedName()),
            new CaseHandler(indexDescriptors.get(CaseTemplate.class).getFullQualifiedName()),
            new CaseStageHandler(indexDescriptors.get(CaseTemplate.class).getFullQualifiedName()),
            new CaseStageDeletedHandler(
                indexDescriptors.get(CaseTemplate.class).getFullQualifiedName()),
            new JobHandler(indexDescriptors.get(JobTemplate.class).getFullQualifiedName()),
            new MigratedVariableHandler(
                indexDescriptors.get(VariableTemplate.class).getFullQualifiedName()),
            // Batch Operation Handler
            new BatchOperationCreatedHandler(
                indexDescriptors.get(BatchOperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new BatchOperationInitializedHandler(
                indexDescriptors.get(BatchOperationTemplate.class).getFullQualifiedName()),
            new BatchOperationLifecycleManagementHandler(
                indexDescriptors.get(BatchOperationTemplate.class).getFullQualifiedName()),
            new BatchOperationChunkCreatedHandler(
                indexDescriptors.get(BatchOperationTemplate.class).getFullQualifiedName()),
            new ProcessInstanceCancellationOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ProcessInstanceMigrationOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ProcessInstanceModificationOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ProcessInstanceSuspensionOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ProcessInstanceResumptionOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ResolveIncidentOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new UpdateJobOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ProcessInstanceHistoryDeletionOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new DecisionInstanceHistoryDeletionOperationHandler(
                indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ListViewFromProcessInstanceCancellationOperationHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ListViewFromProcessInstanceMigrationOperationHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ListViewFromProcessInstanceModificationOperationHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new ListViewFromIncidentResolutionOperationHandler(
                indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
                batchOperationCache),
            new UsageMetricExportedHandler(
                indexDescriptors.get(UsageMetricTemplate.class).getFullQualifiedName()),
            new UsageMetricTUExportedHandler(
                indexDescriptors.get(UsageMetricTUTemplate.class).getFullQualifiedName()),
            new JobBatchMetricsExportedHandler(
                indexDescriptors.get(JobMetricsBatchTemplate.class).getFullQualifiedName()),
            new CorrelatedMessageSubscriptionFromMessageStartEventSubscriptionHandler(
                indexDescriptors
                    .get(CorrelatedMessageSubscriptionTemplate.class)
                    .getFullQualifiedName()),
            new CorrelatedMessageSubscriptionFromProcessMessageSubscriptionHandler(
                indexDescriptors
                    .get(CorrelatedMessageSubscriptionTemplate.class)
                    .getFullQualifiedName()),
            new GlobalListenerCreatedUpdatedHandler(
                indexDescriptors.get(GlobalListenerIndex.class).getFullQualifiedName()),
            new GlobalListenerDeletedHandler(
                indexDescriptors.get(GlobalListenerIndex.class).getFullQualifiedName()),
            new ResourceCreatedHandler(
                indexDescriptors.get(DeployedResourceIndex.class).getFullQualifiedName()),
            new ResourceDeletedHandler(
                indexDescriptors.get(DeployedResourceIndex.class).getFullQualifiedName())));

    // The DRAINING, SUSPENDED and RESUMED events are distributed to every partition,
    // so handle them on the deployment partition only: concurrent writes to the same
    // process-definition document could otherwise race.
    if (partitionId == PROCESS_DEFINITION_PARTITION) {
      exportHandlers.add(
          new ProcessStateHandler(indexDescriptors.get(ProcessIndex.class).getFullQualifiedName()));
      exportHandlers.add(
          new ProcessFullyDeletedHandler(
              indexDescriptors.get(ProcessIndex.class).getFullQualifiedName()));
    }

    if (configuration.getAuditLog().isEnabled()) {
      addAuditLogHandlers(configuration.getAuditLog(), partitionId);
      // the history follows the audit log check, so it is registered only with the audit log
      if (configuration.getAuditLog().isVariableHistoryEnabled()) {
        addVariableHistoryHandler(
            configuration.getAuditLog(), configuration.getIndex().getVariableSizeThreshold());
      }
    }

    if (configuration.getWaitState().isEnabled()) {
      addWaitStateHandlers();
    }

    if (configuration.getBatchOperation().isExportItemsOnCreation()) {
      // only add this handler when the items are exported on creation
      exportHandlers.add(
          new BatchOperationChunkCreatedItemHandler(
              indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
              batchOperationCache));
      exportHandlers.add(
          new ListViewFromChunkItemHandler(
              indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName()));
    }

    indicesWithCustomErrorHandlers =
        Map.of(
            indexDescriptors.get(OperationTemplate.class).getFullQualifiedName(),
            ErrorHandlers.IGNORE_DOCUMENT_DOES_NOT_EXIST,
            indexDescriptors.get(BatchOperationTemplate.class).getFullQualifiedName(),
            ErrorHandlers.IGNORE_DOCUMENT_DOES_NOT_EXIST,
            indexDescriptors.get(ListViewTemplate.class).getFullQualifiedName(),
            ErrorHandlers.IGNORE_DOCUMENT_DOES_NOT_EXIST,
            indexDescriptors.get(ProcessIndex.class).getFullQualifiedName(),
            ErrorHandlers.IGNORE_DOCUMENT_DOES_NOT_EXIST);
  }

  @Override
  public void reset() {
    // clean up all references
    indexDescriptors = null;
    if (exportHandlers != null) {
      exportHandlers.clear();
      exportHandlers = null;
    }
    if (batchOperationCache != null) {
      batchOperationCache.clear();
      batchOperationCache = null;
    }
    if (formCache != null) {
      formCache.clear();
      formCache = null;
    }
    if (processCache != null) {
      processCache.clear();
      processCache = null;
    }
    if (decisionRequirementsCache != null) {
      decisionRequirementsCache.clear();
      decisionRequirementsCache = null;
    }
  }

  @Override
  public Collection<IndexDescriptor> getIndexDescriptors() {
    return indexDescriptors.indices();
  }

  @VisibleForTesting
  void setIndexDescriptors(final IndexDescriptors indexDescriptors) {
    this.indexDescriptors = indexDescriptors;
  }

  @Override
  public Collection<IndexTemplateDescriptor> getIndexTemplateDescriptors() {
    return indexDescriptors.templates();
  }

  @Override
  public <T extends IndexTemplateDescriptor> T getIndexTemplateDescriptor(
      final Class<T> descriptorClass) {
    return indexDescriptors.get(descriptorClass);
  }

  @Override
  public <T extends IndexDescriptor> T getIndexDescriptor(final Class<T> descriptorClass) {
    return indexDescriptors.get(descriptorClass);
  }

  @Override
  public Set<ExportHandler<?, ?>> getExportHandlers() {
    // Register all handlers here
    return Collections.unmodifiableSet(exportHandlers);
  }

  @Override
  public BiConsumer<String, Error> getCustomErrorHandlers() {
    return (index, error) -> {
      final var indexFamily = TargetIndex.getIndexFamilyFromName(index);
      indicesWithCustomErrorHandlers
          .getOrDefault(indexFamily.name(), ErrorHandlers.THROWING)
          .handle(error);
    };
  }

  @Override
  public ExporterEntityCacheImpl<Long, CachedProcessEntity> getProcessCache() {
    return processCache;
  }

  @Override
  public ExporterEntityCacheImpl<Long, CachedDecisionRequirementsEntity>
      getDecisionRequirementsCache() {
    return decisionRequirementsCache;
  }

  @Override
  public ExporterEntityCacheImpl<String, CachedFormEntity> getFormCache() {
    return formCache;
  }

  private void addWaitStateHandlers() {
    final var indexName = indexDescriptors.get(WaitStateTemplate.class).getFullQualifiedName();
    final var waitStateHandlerBuilder = WaitStateHandlerBuilder.of(indexName, objectMapper);
    WaitStateTransformerRegistry.createAllTransformers()
        .forEach(waitStateHandlerBuilder::addTransformer);
    exportHandlers.addAll(waitStateHandlerBuilder.build());
  }

  private void addAuditLogHandlers(final AuditLogConfiguration auditLog, final int partitionId) {
    final var indexName = (indexDescriptors.get(AuditLogTemplate.class).getFullQualifiedName());
    final var auditLogCleanupIndexName =
        (indexDescriptors.get(AuditLogCleanupIndex.class).getFullQualifiedName());
    final var auditLogBuilder =
        AuditLogHandlerBuilder.builder(indexName, auditLogCleanupIndexName, auditLog);

    if (partitionId == PROCESS_DEFINITION_PARTITION) {
      AuditLogTransformerRegistry.createPartitionSpecificTransformers()
          .forEach(auditLogBuilder::addHandlers);
    }

    AuditLogTransformerRegistry.createAllPartitionTransformers()
        .forEach(auditLogBuilder::addHandlers);

    exportHandlers.addAll(auditLogBuilder.build());
  }

  private void addVariableHistoryHandler(
      final AuditLogConfiguration auditLog, final int variableSizeThreshold) {
    exportHandlers.add(
        new VariableHistoryHandler(
            indexDescriptors.get(VariableHistoryTemplate.class).getFullQualifiedName(),
            variableSizeThreshold,
            auditLog));
  }
}

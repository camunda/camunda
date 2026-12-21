/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors;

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
import io.camunda.webapps.schema.descriptors.index.MetadataIndex;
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
import io.camunda.webapps.schema.descriptors.template.DraftTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.JobMetricsBatchTemplate;
import io.camunda.webapps.schema.descriptors.template.JobTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PersistentWebSessionTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.descriptors.template.SequenceFlowTemplate;
import io.camunda.webapps.schema.descriptors.template.SnapshotTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.TaskTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTUTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableHistoryTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableTemplate;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import java.util.Collection;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class IndexDescriptors {
  private final Map<Class<?>, IndexDescriptor> map;

  public IndexDescriptors(final String indexPrefix, final boolean isElasticsearch) {
    map =
        Stream.of(
                new AuthorizationIndex(indexPrefix, isElasticsearch),
                new BatchOperationTemplate(indexPrefix, isElasticsearch),
                new CorrelatedMessageSubscriptionTemplate(indexPrefix, isElasticsearch),
                new DecisionIndex(indexPrefix, isElasticsearch),
                new DecisionInstanceTemplate(indexPrefix, isElasticsearch),
                new DecisionRequirementsIndex(indexPrefix, isElasticsearch),
                new DraftTaskVariableTemplate(indexPrefix, isElasticsearch),
                new MessageSubscriptionTemplate(indexPrefix, isElasticsearch),
                new FlowNodeInstanceTemplate(indexPrefix, isElasticsearch),
                new FormIndex(indexPrefix, isElasticsearch),
                new GroupIndex(indexPrefix, isElasticsearch),
                new IncidentTemplate(indexPrefix, isElasticsearch),
                new JobTemplate(indexPrefix, isElasticsearch),
                new ListViewTemplate(indexPrefix, isElasticsearch),
                new MappingRuleIndex(indexPrefix, isElasticsearch),
                new OperationTemplate(indexPrefix, isElasticsearch),
                new PersistentWebSessionTemplate(indexPrefix, isElasticsearch),
                new PostImporterQueueTemplate(indexPrefix, isElasticsearch),
                new ProcessIndex(indexPrefix, isElasticsearch),
                new RoleIndex(indexPrefix, isElasticsearch),
                new MetadataIndex(indexPrefix, isElasticsearch),
                new SequenceFlowTemplate(indexPrefix, isElasticsearch),
                new SnapshotTaskVariableTemplate(indexPrefix, isElasticsearch),
                new TaskTemplate(indexPrefix, isElasticsearch),
                new TenantIndex(indexPrefix, isElasticsearch),
                new UserIndex(indexPrefix, isElasticsearch),
                new VariableTemplate(indexPrefix, isElasticsearch),
                new ClusterVariableIndex(indexPrefix, isElasticsearch),
                new MessageTemplate(indexPrefix, isElasticsearch),
                new UsageMetricTemplate(indexPrefix, isElasticsearch),
                new UsageMetricTUTemplate(indexPrefix, isElasticsearch),
                new AuditLogTemplate(indexPrefix, isElasticsearch),
                new WaitStateTemplate(indexPrefix, isElasticsearch),
                new HistoryDeletionIndex(indexPrefix, isElasticsearch),
                new JobMetricsBatchTemplate(indexPrefix, isElasticsearch),
                new AuditLogCleanupIndex(indexPrefix, isElasticsearch),
                new GlobalListenerIndex(indexPrefix, isElasticsearch),
                new DeployedResourceIndex(indexPrefix, isElasticsearch),
                new AgentInstanceTemplate(indexPrefix, isElasticsearch),
                new AgentHistoryTemplate(indexPrefix, isElasticsearch),
                new AgentDefinitionIndex(indexPrefix, isElasticsearch),
                new VariableHistoryTemplate(indexPrefix, isElasticsearch),
                new CaseTemplate(indexPrefix, isElasticsearch),
                new StorageOrdinalIndex(indexPrefix, isElasticsearch))
            .collect(Collectors.toMap(Object::getClass, Function.identity()));
  }

  public <T extends IndexDescriptor> T get(final Class<T> cls) {
    return cls.cast(map.get(cls));
  }

  public Collection<IndexDescriptor> all() {
    return map.values();
  }

  public Collection<IndexDescriptor> indices() {
    return all().stream()
        .filter(indexDescriptor -> !(indexDescriptor instanceof IndexTemplateDescriptor))
        .toList();
  }

  public Collection<IndexTemplateDescriptor> templates() {
    return all().stream()
        .flatMap(
            indexDescriptor ->
                indexDescriptor instanceof final IndexTemplateDescriptor templateDescriptor
                    ? Stream.of(templateDescriptor)
                    : Stream.of())
        .toList();
  }
}

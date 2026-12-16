/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.qa.util.cluster;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.data.secondarystorage.documentbased.DocumentBasedSecondaryStorageDatabase;
import io.camunda.webapps.schema.descriptors.index.DecisionIndex;
import io.camunda.webapps.schema.descriptors.index.DecisionRequirementsIndex;
import io.camunda.webapps.schema.descriptors.index.FormIndex;
import io.camunda.webapps.schema.descriptors.index.ProcessIndex;
import io.camunda.webapps.schema.descriptors.template.BatchOperationTemplate;
import io.camunda.webapps.schema.descriptors.template.DecisionInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.DraftTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.FlowNodeInstanceTemplate;
import io.camunda.webapps.schema.descriptors.template.IncidentTemplate;
import io.camunda.webapps.schema.descriptors.template.JobTemplate;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageSubscriptionTemplate;
import io.camunda.webapps.schema.descriptors.template.MessageTemplate;
import io.camunda.webapps.schema.descriptors.template.OperationTemplate;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.descriptors.template.SequenceFlowTemplate;
import io.camunda.webapps.schema.descriptors.template.SnapshotTaskVariableTemplate;
import io.camunda.webapps.schema.descriptors.template.TaskTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTUTemplate;
import io.camunda.webapps.schema.descriptors.template.UsageMetricTemplate;
import io.camunda.webapps.schema.descriptors.template.VariableTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("test")
public class IndexTemplateDescriptorsConfigurator {

  private final String indexPrefix;
  private final boolean isElasticsearch;

  public IndexTemplateDescriptorsConfigurator(final UnifiedConfiguration unifiedConfiguration) {
    final var secondaryStorage = unifiedConfiguration.getCamunda().getData().getSecondaryStorage();
    indexPrefix =
        secondaryStorage
            .elasticsearchOrOpensearch()
            .map(DocumentBasedSecondaryStorageDatabase::getIndexPrefix)
            .orElse("");
    final var type = secondaryStorage.getType();
    isElasticsearch = !type.isOpenSearch() && !type.isRdbms();
  }

  @Bean
  public DecisionIndex getDecisionIndex() {
    return new DecisionIndex(indexPrefix, isElasticsearch);
  }

  @Bean
  public DecisionRequirementsIndex getDecisionRequirementsIndex() {
    return new DecisionRequirementsIndex(indexPrefix, isElasticsearch);
  }

  @Bean
  public UsageMetricTemplate getUsageMetricTemplate() {
    return new UsageMetricTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public UsageMetricTUTemplate getUsageMetricTU() {
    return new UsageMetricTUTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public ProcessIndex getProcessIndex() {
    return new ProcessIndex(indexPrefix, isElasticsearch);
  }

  @Bean
  public DecisionInstanceTemplate getDecisionInstanceTemplate() {
    return new DecisionInstanceTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public MessageSubscriptionTemplate getMessageSubscriptionTemplate() {
    return new MessageSubscriptionTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public FlowNodeInstanceTemplate getFlowNodeInstanceTemplate() {
    return new FlowNodeInstanceTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public IncidentTemplate getIncidentTemplate() {
    return new IncidentTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public ListViewTemplate getListViewTemplate() {
    return new ListViewTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public MessageTemplate getMessageTemplate() {
    return new MessageTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public PostImporterQueueTemplate getPostImporterQueueTemplate() {
    return new PostImporterQueueTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public SequenceFlowTemplate getSequenceFlowTemplate() {
    return new SequenceFlowTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public JobTemplate getJobTemplate() {
    return new JobTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public VariableTemplate getVariableTemplate() {
    return new VariableTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public OperationTemplate getOperationTemplate() {
    return new OperationTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public BatchOperationTemplate getBatchOperationTemplate() {
    return new BatchOperationTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public DraftTaskVariableTemplate getDraftTaskVariableTemplate() {
    return new DraftTaskVariableTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public FormIndex getFormIndex() {
    return new FormIndex(indexPrefix, isElasticsearch);
  }

  @Bean
  public SnapshotTaskVariableTemplate getSnapshotTaskVariableTemplate() {
    return new SnapshotTaskVariableTemplate(indexPrefix, isElasticsearch);
  }

  @Bean
  public TaskTemplate getTaskTemplate() {
    return new TaskTemplate(indexPrefix, isElasticsearch);
  }
}

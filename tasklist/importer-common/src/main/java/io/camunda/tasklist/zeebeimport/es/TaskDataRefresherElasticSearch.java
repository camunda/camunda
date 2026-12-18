/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport.es;

import io.camunda.tasklist.data.conditionals.ElasticSearchCondition;
import io.camunda.tasklist.schema.indices.FormIndex;
import io.camunda.tasklist.schema.templates.DraftTaskVariableTemplate;
import io.camunda.tasklist.schema.templates.TaskTemplate;
import io.camunda.tasklist.schema.templates.TaskVariableTemplate;
import io.camunda.tasklist.util.ElasticsearchUtil;
import io.camunda.tasklist.zeebeimport.common.TaskDataRefresher;
import java.util.List;
import org.elasticsearch.client.RestHighLevelClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
public class TaskDataRefresherElasticSearch implements TaskDataRefresher {

  @Autowired
  @Qualifier("tasklistEsClient")
  private RestHighLevelClient esClient;

  @Autowired private TaskTemplate taskTemplate;
  @Autowired private TaskVariableTemplate taskVariableTemplate;
  @Autowired private DraftTaskVariableTemplate draftTaskVariableTemplate;
  @Autowired private FormIndex formIndex;

  @Override
  public void refresh() {
    List.of(
            taskTemplate.getAlias(),
            taskVariableTemplate.getAlias(),
            draftTaskVariableTemplate.getFullQualifiedName(),
            formIndex.getFullQualifiedName())
        .forEach(index -> ElasticsearchUtil.refreshIndicesFor(esClient, index));
  }
}

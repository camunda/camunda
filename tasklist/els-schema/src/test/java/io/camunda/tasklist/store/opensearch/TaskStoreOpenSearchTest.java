/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.store.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.tasklist.entities.TaskState;
import io.camunda.tasklist.entities.TaskVariableEntity;
import io.camunda.tasklist.property.TasklistProperties;
import io.camunda.tasklist.queries.TaskByVariables;
import io.camunda.tasklist.queries.TaskQuery;
import io.camunda.tasklist.schema.templates.TaskVariableTemplate;
import io.camunda.tasklist.store.VariableStore;
import io.camunda.tasklist.store.util.TaskVariableSearchUtil;
import io.camunda.tasklist.views.TaskSearchView;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.NullSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.HitsMetadata;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class TaskStoreOpenSearchTest {

  @Captor private ArgumentCaptor<SearchRequest> osSearchRequestCaptor;

  @Mock private OpenSearchClient osClient;

  @Mock private VariableStore variableStoreOpensearch;

  @Mock private TaskVariableSearchUtil taskVariableSearchUtil;

  @Spy private TaskVariableTemplate taskVariableTemplate = new TaskVariableTemplate();

  @Spy private TasklistProperties tasklistProperties = new TasklistProperties();

  @InjectMocks private TaskStoreOpenSearch instance;

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(taskVariableTemplate, "tasklistProperties", tasklistProperties);
  }

  @Test
  void searchWithTaskVariablesAndCreatedStateShouldNotQueryCompletedTaskVariables()
      throws IOException {
    // Given a CREATED search, which is restricted to runtime indices, so snapshot variables of
    // completed tasks can never contribute to the result
    final TaskQuery taskQuery =
        new TaskQuery()
            .setPageSize(50)
            .setState(TaskState.CREATED)
            .setTaskVariables(new TaskByVariables[] {taskVariableFilter()});

    // When
    final List<TaskSearchView> result = instance.getTasks(taskQuery);

    // Then
    assertThat(result).isEmpty();
    verify(osClient, never()).search(any(SearchRequest.class), eq(TaskVariableEntity.class));
  }

  @ParameterizedTest
  @NullSource
  @EnumSource(value = TaskState.class, names = "CREATED", mode = Mode.EXCLUDE)
  void searchWithTaskVariablesShouldScrollCompletedTaskVariablesUsingBatchSize(
      final TaskState taskState) throws IOException {
    // Given
    final int batchSize = 321;
    tasklistProperties.getOpenSearch().setBatchSize(batchSize);
    final TaskQuery taskQuery =
        new TaskQuery()
            .setPageSize(50)
            .setState(taskState)
            .setTaskVariables(new TaskByVariables[] {taskVariableFilter()});

    final SearchResponse<TaskVariableEntity> emptyResponse = mock();
    final HitsMetadata<TaskVariableEntity> emptyHits = mock();
    when(emptyResponse.hits()).thenReturn(emptyHits);
    when(emptyHits.hits()).thenReturn(List.of());
    when(osClient.search(osSearchRequestCaptor.capture(), eq(TaskVariableEntity.class)))
        .thenReturn(emptyResponse);

    // When
    final List<TaskSearchView> result = instance.getTasks(taskQuery);

    // Then
    assertThat(result).isEmpty();
    final SearchRequest searchRequest = osSearchRequestCaptor.getValue();
    assertThat(searchRequest.index()).containsExactly(taskVariableTemplate.getAlias());
    assertThat(searchRequest.size()).isEqualTo(batchSize);
  }

  private static TaskByVariables taskVariableFilter() {
    return new TaskByVariables().setName("varName").setValue("\"varValue\"").setOperator("eq");
  }
}

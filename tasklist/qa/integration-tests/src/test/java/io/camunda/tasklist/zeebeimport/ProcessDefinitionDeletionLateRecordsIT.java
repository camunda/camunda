/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.tasklist.entities.TaskEntity;
import io.camunda.tasklist.exceptions.PersistenceException;
import io.camunda.tasklist.qa.util.TestUtil;
import io.camunda.tasklist.schema.templates.TaskTemplate;
import io.camunda.tasklist.store.VariableStore;
import io.camunda.tasklist.util.DatabaseTestExtension;
import io.camunda.tasklist.util.ElasticsearchUtil;
import io.camunda.tasklist.util.NoSqlHelper;
import io.camunda.tasklist.util.OpenSearchUtil;
import io.camunda.tasklist.util.TasklistIntegrationTest;
import io.camunda.tasklist.zeebe.PartitionHolder;
import io.camunda.tasklist.zeebeimport.v870.processors.es.JobZeebeRecordProcessorElasticSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.es.ProcessZeebeRecordProcessorElasticSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.es.UserTaskZeebeRecordProcessorElasticSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.os.JobZeebeRecordProcessorOpenSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.os.ProcessZeebeRecordProcessorOpenSearch;
import io.camunda.tasklist.zeebeimport.v870.processors.os.UserTaskZeebeRecordProcessorOpenSearch;
import io.camunda.tasklist.zeebeimport.v870.record.RecordImpl;
import io.camunda.tasklist.zeebeimport.v870.record.value.JobRecordValueImpl;
import io.camunda.tasklist.zeebeimport.v870.record.value.UserTaskRecordValueImpl;
import io.camunda.tasklist.zeebeimport.v870.record.value.deployment.DeployedProcessImpl;
import io.camunda.zeebe.protocol.v870.record.Record;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.elasticsearch.action.admin.indices.settings.put.UpdateSettingsRequest;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.common.settings.Settings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;

class ProcessDefinitionDeletionLateRecordsIT extends TasklistIntegrationTest {

  private static final AtomicLong KEYS = new AtomicLong(2251799813700000L);

  @RegisterExtension @Autowired DatabaseTestExtension databaseTestExtension;

  @MockBean private PartitionHolder partitionHolder;

  @Autowired private ApplicationContext applicationContext;
  @Autowired private NoSqlHelper noSqlHelper;
  @Autowired private TaskTemplate taskTemplate;
  @Autowired private VariableStore variableStore;

  @Autowired
  @Qualifier("tasklistObjectMapper")
  private ObjectMapper objectMapper;

  private long processDefinitionKey;
  private long taskKey;

  @Override
  @BeforeEach
  public void before() {
    super.before();
    processDefinitionKey = KEYS.incrementAndGet();
    taskKey = KEYS.incrementAndGet();
  }

  @Test
  void shouldNotRecreateJobWorkerTaskCompletedAfterProcessDefinitionDeletion() throws Exception {
    // given
    importRecords(jobRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();
    assertThat(runtimeTasks()).describedAs("task removed by the cleanup").isEmpty();

    // when
    importRecords(jobRecord("COMPLETED"));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(runtimeTasks()).isEmpty();
  }

  @Test
  void shouldNotRecreateZeebeUserTaskCompletedAfterProcessDefinitionDeletion() throws Exception {
    // given
    importRecords(userTaskRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();
    assertThat(runtimeTasks()).describedAs("task removed by the cleanup").isEmpty();

    // when
    importRecords(userTaskRecord("COMPLETED"));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(runtimeTasks()).isEmpty();
  }

  @Test
  void shouldNotKeepVariablesOfZeebeUserTaskCompletedAfterProcessDefinitionDeletion()
      throws Exception {
    // given
    importRecords(userTaskRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();

    // when
    importRecords(userTaskRecord("COMPLETED", processDefinitionKey, "{\"approved\": true}"));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(
            variableStore.getTaskVariablesIdsWithIndexByTaskIds(List.of(String.valueOf(taskKey))))
        .isEmpty();
  }

  @Test
  void shouldKeepVariablesOfLiveTaskCompletedInSameBulkAsRemovedTask() throws Exception {
    // given
    final long liveTaskKey = KEYS.incrementAndGet();
    final long liveDefinitionKey = KEYS.incrementAndGet();
    importRecords(userTaskRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();

    // when the removed task's late completion and a live task's whole lifecycle share a bulk
    importRecords(
        userTaskRecord("COMPLETED", processDefinitionKey, "{\"approved\": true}"),
        userTaskRecord(liveTaskKey, "CREATED", liveDefinitionKey, "{}"),
        userTaskRecord(liveTaskKey, "COMPLETED", liveDefinitionKey, "{\"approved\": false}"));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(
            variableStore.getTaskVariablesIdsWithIndexByTaskIds(List.of(String.valueOf(taskKey))))
        .isEmpty();
    assertThat(
            variableStore
                .getTaskVariablesIdsWithIndexByTaskIds(List.of(String.valueOf(liveTaskKey)))
                .keySet())
        .containsExactly(liveTaskKey + "-approved");
  }

  @Test
  void shouldRestoreJobWorkerTaskMigratedToLiveDefinitionAfterCleanup() throws Exception {
    // given migrating the last instance drained the source definition, and its cleanup removed
    // the task before the migration was imported
    final long targetDefinitionKey = KEYS.incrementAndGet();
    importRecords(jobRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();
    assertThat(runtimeTasks()).describedAs("task removed by the cleanup").isEmpty();

    // when
    importRecords(jobRecord("MIGRATED", targetDefinitionKey));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(runtimeTasks())
        .singleElement()
        .extracting(TaskEntity::getProcessDefinitionId)
        .isEqualTo(String.valueOf(targetDefinitionKey));
  }

  @Test
  void shouldRestoreZeebeUserTaskMigratedToLiveDefinitionAfterCleanup() throws Exception {
    // given migrating the last instance drained the source definition, and its cleanup removed
    // the task before the migration was imported
    final long targetDefinitionKey = KEYS.incrementAndGet();
    importRecords(userTaskRecord("CREATED"));
    databaseTestExtension.refreshTasklistIndices();
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();
    assertThat(runtimeTasks()).describedAs("task removed by the cleanup").isEmpty();

    // when
    importRecords(userTaskRecord("MIGRATED", targetDefinitionKey));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(runtimeTasks())
        .singleElement()
        .extracting(TaskEntity::getProcessDefinitionId)
        .isEqualTo(String.valueOf(targetDefinitionKey));
  }

  @Test
  void shouldDeleteTaskImportedRightBeforeProcessDefinitionDeletion() throws Exception {
    // given the task is written, but no refresh has made it searchable yet
    disableAutomaticRefresh(taskTemplate.getFullQualifiedName());
    importRecords(jobRecord("CREATED"), jobRecord("COMPLETED"));
    assertThat(runtimeTasks()).describedAs("task not searchable yet").isEmpty();

    // when
    importRecords(processRecord("FULLY_DELETED"));
    databaseTestExtension.refreshTasklistIndices();

    // then
    assertThat(runtimeTasks()).isEmpty();
  }

  private void disableAutomaticRefresh(final String index) throws IOException {
    if (TestUtil.isOpenSearch()) {
      applicationContext
          .getBean("tasklistOsClient", OpenSearchClient.class)
          .indices()
          .putSettings(r -> r.index(index).settings(t -> t.refreshInterval(i -> i.time("-1"))));
    } else {
      applicationContext
          .getBean("tasklistEsClient", RestHighLevelClient.class)
          .indices()
          .putSettings(
              new UpdateSettingsRequest(index)
                  .settings(Settings.builder().put("index.refresh_interval", "-1")),
              RequestOptions.DEFAULT);
    }
  }

  private List<TaskEntity> runtimeTasks() {
    return noSqlHelper.getTasksFromIdAndIndex(
        taskTemplate.getFullQualifiedName(), List.of(String.valueOf(taskKey)));
  }

  // like one import batch: a single bulk request, without refresh
  private void importRecords(final Record<?>... records) throws PersistenceException {
    if (TestUtil.isOpenSearch()) {
      final List<BulkOperation> operations = new ArrayList<>();
      for (final Record record : records) {
        switch (record.getValueType()) {
          case JOB ->
              bean(JobZeebeRecordProcessorOpenSearch.class).processJobRecord(record, operations);
          case USER_TASK ->
              bean(UserTaskZeebeRecordProcessorOpenSearch.class)
                  .processUserTaskRecord(record, operations);
          case PROCESS ->
              bean(ProcessZeebeRecordProcessorOpenSearch.class)
                  .processDeploymentRecord(record, operations);
          default -> throw new IllegalArgumentException(record.getValueType().name());
        }
      }
      OpenSearchUtil.processBulkRequest(
          applicationContext.getBean("tasklistOsClient", OpenSearchClient.class),
          new org.opensearch.client.opensearch.core.BulkRequest.Builder()
              .operations(operations)
              .build());
    } else {
      final BulkRequest bulkRequest = new BulkRequest();
      for (final Record record : records) {
        switch (record.getValueType()) {
          case JOB ->
              bean(JobZeebeRecordProcessorElasticSearch.class)
                  .processJobRecord(record, bulkRequest);
          case USER_TASK ->
              bean(UserTaskZeebeRecordProcessorElasticSearch.class)
                  .processUserTaskRecord(record, bulkRequest);
          case PROCESS ->
              bean(ProcessZeebeRecordProcessorElasticSearch.class)
                  .processDeploymentRecord(record, bulkRequest);
          default -> throw new IllegalArgumentException(record.getValueType().name());
        }
      }
      ElasticsearchUtil.processBulkRequest(
          applicationContext.getBean("tasklistEsClient", RestHighLevelClient.class), bulkRequest);
    }
  }

  private <T> T bean(final Class<T> type) {
    return applicationContext.getBean(type);
  }

  private Record<?> jobRecord(final String intent) throws Exception {
    return jobRecord(intent, processDefinitionKey);
  }

  private Record<?> jobRecord(final String intent, final long definitionKey) throws Exception {
    return record(
        "JOB",
        intent,
        taskKey,
        JobRecordValueImpl.class,
        """
        {
          "type": "io.camunda.zeebe:userTask",
          "bpmnProcessId": "process",
          "elementId": "task",
          "elementInstanceKey": %1$d,
          "processInstanceKey": %1$d,
          "processDefinitionKey": %2$d,
          "processDefinitionVersion": 1,
          "customHeaders": {},
          "retries": 1,
          "tenantId": "<default>"
        }"""
            .formatted(taskKey + 1, definitionKey));
  }

  private Record<?> userTaskRecord(final String intent) throws Exception {
    return userTaskRecord(intent, processDefinitionKey);
  }

  private Record<?> userTaskRecord(final String intent, final long definitionKey) throws Exception {
    return userTaskRecord(intent, definitionKey, "{}");
  }

  private Record<?> userTaskRecord(
      final String intent, final long definitionKey, final String variables) throws Exception {
    return userTaskRecord(taskKey, intent, definitionKey, variables);
  }

  private Record<?> userTaskRecord(
      final long key, final String intent, final long definitionKey, final String variables)
      throws Exception {
    return record(
        "USER_TASK",
        intent,
        key,
        UserTaskRecordValueImpl.class,
        """
        {
          "userTaskKey": %1$d,
          "bpmnProcessId": "process",
          "elementId": "task",
          "elementInstanceKey": %2$d,
          "processInstanceKey": %2$d,
          "processDefinitionKey": %3$d,
          "processDefinitionVersion": 1,
          "formKey": -1,
          "variables": %4$s,
          "customHeaders": {},
          "candidateGroupsList": [],
          "candidateUsersList": [],
          "changedAttributes": [],
          "tenantId": "<default>"
        }"""
            .formatted(key, key + 1, definitionKey, variables));
  }

  private Record<?> processRecord(final String intent) throws Exception {
    return record(
        "PROCESS",
        intent,
        processDefinitionKey,
        DeployedProcessImpl.class,
        """
        {
          "bpmnProcessId": "process",
          "version": 1,
          "processDefinitionKey": %d,
          "resourceName": "process.bpmn",
          "resource": "PGJwbW4vPg==",
          "tenantId": "<default>"
        }"""
            .formatted(processDefinitionKey));
  }

  private Record<?> record(
      final String valueType,
      final String intent,
      final long key,
      final Class<?> valueClass,
      final String value)
      throws Exception {
    final String json =
        """
        {
          "partitionId": 1,
          "position": 1,
          "key": %d,
          "timestamp": %d,
          "recordType": "EVENT",
          "valueType": "%s",
          "intent": "%s",
          "brokerVersion": "8.7.48",
          "value": %s
        }"""
            .formatted(key, System.currentTimeMillis(), valueType, intent, value);
    return objectMapper.readValue(
        json, objectMapper.getTypeFactory().constructParametricType(RecordImpl.class, valueClass));
  }
}

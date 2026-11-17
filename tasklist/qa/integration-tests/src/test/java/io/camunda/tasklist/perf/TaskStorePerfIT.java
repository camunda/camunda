/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.perf;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.tasklist.entities.FlowNodeInstanceEntity;
import io.camunda.tasklist.entities.FlowNodeState;
import io.camunda.tasklist.entities.FlowNodeType;
import io.camunda.tasklist.entities.TaskEntity;
import io.camunda.tasklist.entities.TaskState;
import io.camunda.tasklist.entities.TaskVariableEntity;
import io.camunda.tasklist.entities.VariableEntity;
import io.camunda.tasklist.queries.TaskByVariables;
import io.camunda.tasklist.queries.TaskQuery;
import io.camunda.tasklist.schema.indices.FlowNodeInstanceIndex;
import io.camunda.tasklist.schema.indices.VariableIndex;
import io.camunda.tasklist.schema.templates.TaskTemplate;
import io.camunda.tasklist.schema.templates.TaskVariableTemplate;
import io.camunda.tasklist.store.TaskStore;
import io.camunda.tasklist.util.DatabaseTestExtension;
import io.camunda.tasklist.util.TasklistIntegrationTest;
import io.camunda.tasklist.views.TaskSearchView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

class TaskStorePerfIT extends TasklistIntegrationTest {
  private static final Logger LOG = LoggerFactory.getLogger(TaskStorePerfIT.class);

  @RegisterExtension @Autowired public DatabaseTestExtension databaseTestExtension;

  @Autowired private TaskStore taskStore;

  @Autowired private FlowNodeInstanceIndex flowNodeInstanceIndex;

  @Autowired private VariableIndex variableIndex;

  @Autowired private TaskTemplate taskTemplate;

  @Autowired private TaskVariableTemplate taskVariableTemplate;

  @BeforeEach
  public void setUp() {
    super.before();
    databaseTestExtension.refreshTasklistIndices();
  }

  /**
   * This test depends on many factors like Elasticsearch configuration, hardware, current load,
   * etc. It is mainly meant to assert that the response time is within a certain order of
   * magnitude. In case of failure, please check if the expected response time should be increased.
   */
  @ParameterizedTest
  @MethodSource("performanceTestParams")
  void shouldQueryTasksByVariablesNotExceedResponseTime(
      final int numberOfVariablesPerTask,
      final int numberOfMatchingTasks,
      final int maxResponseTimeMs)
      throws Exception {
    final int total = 100_000;
    /**
     * The test creates 100_000 process instances, flownode instances, tasks and
     * (numberOfVariablesPerTask* 100_000) variables.
     */
    final List<TaskEntity> tasks = new ArrayList<>(total);
    final List<FlowNodeInstanceEntity> flowNodeInstances = new ArrayList<>(total);
    final List<VariableEntity> variables = new ArrayList<>(total * numberOfVariablesPerTask);
    final long piOffset = total * 0;
    final long fniOffset = total * 1;
    final long taskOffset = total * 2;
    final long variableOffset = total * 3;
    for (int i = 0; i < total; i++) {
      flowNodeInstances.add(
          new FlowNodeInstanceEntity()
              .setId(String.valueOf(fniOffset + i))
              .setKey(fniOffset + i)
              .setProcessInstanceId(String.valueOf(piOffset + i))
              .setParentFlowNodeId(String.valueOf(piOffset + i))
              .setType(FlowNodeType.USER_TASK)
              .setState(FlowNodeState.ACTIVE));
      for (int j = 0; j < numberOfVariablesPerTask; j++) {
        variables.add(
            new VariableEntity()
                .setId(String.valueOf(variableOffset + numberOfVariablesPerTask * i + j))
                .setKey(variableOffset + numberOfVariablesPerTask * i + j)
                .setProcessInstanceId(String.valueOf(piOffset + i))
                .setScopeFlowNodeId(String.valueOf(fniOffset + i))
                .setName("var" + j)
                .setValue(
                    i < numberOfMatchingTasks ? String.format("\"value%d\"", j) : "\"other\""));
      }
      tasks.add(
          new TaskEntity()
              .setId(String.valueOf(taskOffset + i))
              .setKey(taskOffset + i)
              .setProcessInstanceId(String.valueOf(piOffset + i))
              .setFlowNodeInstanceId(String.valueOf(fniOffset + i))
              .setState(TaskState.CREATED));
    }
    databaseTestExtension.bulkIndex(flowNodeInstanceIndex, flowNodeInstances);
    databaseTestExtension.bulkIndex(variableIndex, variables);
    databaseTestExtension.bulkIndex(taskTemplate, tasks);

    LOG.info("Data loaded, starting performance test");
    assertWithRetry(
        3,
        () -> {
          final int pageSize = 10_000;
          final long start = System.currentTimeMillis();
          assertThat(
                  taskStore.getTasks(
                      new TaskQuery()
                          .setState(TaskState.CREATED)
                          .setPageSize(
                              pageSize) // use max allowed page size to make sure we get all tasks
                          .setTaskVariables(
                              IntStream.range(0, numberOfVariablesPerTask)
                                  .mapToObj(
                                      i ->
                                          new TaskByVariables()
                                              .setName("var" + i)
                                              .setValue(String.format("\"value%d\"", i)))
                                  .toArray(TaskByVariables[]::new))))
              .hasSize(Math.min(numberOfMatchingTasks, pageSize));
          LOG.info(
              "Performance test, for {} matches, finished in {} ms. Max response time is set to {} ms.",
              numberOfMatchingTasks,
              System.currentTimeMillis() - start,
              maxResponseTimeMs);
          assertThat(System.currentTimeMillis() - start).isLessThan(maxResponseTimeMs);
        });
  }

  /**
   * Seeds a lot of completed-task variable snapshots matching the variable filter and asserts that:
   *
   * <ul>
   *   <li>a CREATED search does not pay for the snapshots, since completed tasks can never be part
   *       of its result and the snapshot scroll is skipped
   *   <li>searches that include completed tasks still return the matching completed tasks, with the
   *       snapshots being scrolled in pages of the configured batch size instead of the default of
   *       10 hits per page
   * </ul>
   *
   * This test depends on many factors like Elasticsearch configuration, hardware, current load,
   * etc. It is mainly meant to assert that the response time is within a certain order of
   * magnitude. In case of failure, please check if the expected response time should be increased.
   */
  @Test
  void shouldQueryTasksByVariablesWithManyCompletedTaskVariableSnapshots() throws Exception {
    final int numberOfCreatedTasks = 2_000;
    final int numberOfMatchingCreatedTasks = 1_000;
    final int numberOfMatchingCompletedTasks = 5_000;
    // snapshots which match the filter, but belong to tasks that are not in the task index (e.g.
    // already removed); they only make the snapshot scroll longer
    final int numberOfOrphanSnapshots = 30_000;
    final int createdMaxResponseTimeMs = 1_000;
    final int completedMaxResponseTimeMs = 10_000;
    final int pageSize = 10_000;
    final String variableName = "var0";
    final String variableValue = "\"value0\"";

    final int total = numberOfCreatedTasks + numberOfMatchingCompletedTasks;
    final List<TaskEntity> tasks = new ArrayList<>(total);
    final List<FlowNodeInstanceEntity> flowNodeInstances = new ArrayList<>(numberOfCreatedTasks);
    final List<VariableEntity> variables = new ArrayList<>(numberOfCreatedTasks);
    final List<TaskVariableEntity> snapshots =
        new ArrayList<>(numberOfMatchingCompletedTasks + numberOfOrphanSnapshots);
    final Set<String> expectedCreatedTaskIds = new HashSet<>();
    final Set<String> expectedCompletedTaskIds = new HashSet<>();
    final long piOffset = 0;
    final long fniOffset = total;
    final long taskOffset = total * 2L;
    final long variableOffset = total * 3L;
    final long snapshotOffset = total * 4L;

    for (int i = 0; i < total; i++) {
      final String processInstanceId = String.valueOf(piOffset + i);
      final long taskKey = taskOffset + i;
      final String taskId = String.valueOf(taskKey);
      if (i < numberOfCreatedTasks) {
        final long fniKey = fniOffset + i;
        final long variableKey = variableOffset + i;
        final boolean matching = i < numberOfMatchingCreatedTasks;
        flowNodeInstances.add(
            new FlowNodeInstanceEntity()
                .setId(String.valueOf(fniKey))
                .setKey(fniKey)
                .setProcessInstanceId(processInstanceId)
                .setParentFlowNodeId(processInstanceId)
                .setType(FlowNodeType.USER_TASK)
                .setState(FlowNodeState.ACTIVE));
        variables.add(
            new VariableEntity()
                .setId(String.valueOf(variableKey))
                .setKey(variableKey)
                .setProcessInstanceId(processInstanceId)
                .setScopeFlowNodeId(String.valueOf(fniKey))
                .setName(variableName)
                .setValue(matching ? variableValue : "\"other\""));
        if (matching) {
          expectedCreatedTaskIds.add(taskId);
        }
        tasks.add(
            new TaskEntity()
                .setId(taskId)
                .setKey(taskKey)
                .setProcessInstanceId(processInstanceId)
                .setFlowNodeInstanceId(String.valueOf(fniKey))
                .setState(TaskState.CREATED));
      } else {
        // completed tasks have no flow node instance or runtime variable anymore, only a snapshot
        expectedCompletedTaskIds.add(taskId);
        snapshots.add(newSnapshot(snapshotOffset + i, taskId, variableName, variableValue));
        tasks.add(
            new TaskEntity()
                .setId(taskId)
                .setKey(taskKey)
                .setProcessInstanceId(processInstanceId)
                .setState(TaskState.COMPLETED));
      }
    }
    for (int i = 0; i < numberOfOrphanSnapshots; i++) {
      snapshots.add(
          newSnapshot(
              snapshotOffset + total + i,
              String.valueOf(taskOffset + total + i),
              variableName,
              variableValue));
    }
    databaseTestExtension.bulkIndex(flowNodeInstanceIndex, flowNodeInstances);
    databaseTestExtension.bulkIndex(variableIndex, variables);
    databaseTestExtension.bulkIndex(taskVariableTemplate, snapshots);
    databaseTestExtension.bulkIndex(taskTemplate, tasks);

    LOG.info(
        "Data loaded ({} completed task variable snapshots), starting performance test",
        snapshots.size());

    // CREATED: the snapshots must not be scrolled, so they must not slow down the search
    assertWithRetry(
        3,
        () -> {
          final long start = System.currentTimeMillis();
          final List<TaskSearchView> result =
              taskStore.getTasks(
                  newVariableTaskQuery(TaskState.CREATED, pageSize, variableName, variableValue));
          final long duration = System.currentTimeMillis() - start;
          LOG.info(
              "CREATED search with {} completed task variable snapshots finished in {} ms. Max response time is set to {} ms.",
              snapshots.size(),
              duration,
              createdMaxResponseTimeMs);
          assertThat(taskIds(result)).containsExactlyInAnyOrderElementsOf(expectedCreatedTaskIds);
          assertThat(duration).isLessThan(createdMaxResponseTimeMs);
        });

    // COMPLETED and without state: the completed tasks are still found via the snapshots
    assertWithRetry(
        3,
        () -> {
          final long start = System.currentTimeMillis();
          final List<TaskSearchView> result =
              taskStore.getTasks(
                  newVariableTaskQuery(TaskState.COMPLETED, pageSize, variableName, variableValue));
          final long duration = System.currentTimeMillis() - start;
          LOG.info(
              "COMPLETED search with {} completed task variable snapshots finished in {} ms. Max response time is set to {} ms.",
              snapshots.size(),
              duration,
              completedMaxResponseTimeMs);
          assertThat(taskIds(result)).containsExactlyInAnyOrderElementsOf(expectedCompletedTaskIds);
          assertThat(duration).isLessThan(completedMaxResponseTimeMs);
        });

    assertWithRetry(
        3,
        () -> {
          final long start = System.currentTimeMillis();
          final List<TaskSearchView> result =
              taskStore.getTasks(newVariableTaskQuery(null, pageSize, variableName, variableValue));
          final long duration = System.currentTimeMillis() - start;
          LOG.info(
              "Search without state with {} completed task variable snapshots finished in {} ms. Max response time is set to {} ms.",
              snapshots.size(),
              duration,
              completedMaxResponseTimeMs);
          final Set<String> expectedTaskIds = new HashSet<>(expectedCreatedTaskIds);
          expectedTaskIds.addAll(expectedCompletedTaskIds);
          assertThat(taskIds(result)).containsExactlyInAnyOrderElementsOf(expectedTaskIds);
          assertThat(duration).isLessThan(completedMaxResponseTimeMs);
        });
  }

  private static TaskQuery newVariableTaskQuery(
      final TaskState state, final int pageSize, final String name, final String value) {
    return new TaskQuery()
        .setState(state)
        .setPageSize(pageSize)
        .setTaskVariables(
            new TaskByVariables[] {new TaskByVariables().setName(name).setValue(value)});
  }

  private static TaskVariableEntity newSnapshot(
      final long key, final String taskId, final String name, final String value) {
    return new TaskVariableEntity()
        .setId(TaskVariableEntity.getIdBy(taskId, name))
        .setKey(key)
        .setPartitionId(1)
        .setTaskId(taskId)
        .setName(name)
        .setValue(value)
        .setFullValue(value)
        .setIsPreview(false);
  }

  private static List<String> taskIds(final List<TaskSearchView> tasks) {
    return tasks.stream().map(TaskSearchView::getId).collect(Collectors.toList());
  }

  /** (int numberOfVariablesPerTask, int numberOfMatchingTasks, int maxResponseTimeMs) */
  private static Stream<Arguments> performanceTestParams() {
    return Stream.of(
        Arguments.of(1, 1000, 500),
        Arguments.of(1, 3000, 1000),
        Arguments.of(2, 1000, 500),
        Arguments.of(2, 3000, 1000),
        Arguments.of(1, 10_000, 2000),
        Arguments.of(1, 30_000, 6000));
  }

  private void assertWithRetry(final int maxAttempts, final Runnable assertion)
      throws InterruptedException {
    int attempt = 0;
    while (attempt < maxAttempts) {
      try {
        assertion.run();
        return;
      } catch (final AssertionError e) {
        attempt++;
        if (attempt == maxAttempts) {
          throw e;
        }
        Thread.sleep(500);
      }
    }
  }
}

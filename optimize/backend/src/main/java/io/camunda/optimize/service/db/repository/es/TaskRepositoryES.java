/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.exceptions.ExceptionHelper.safe;
import static io.camunda.optimize.service.util.mapper.ObjectMapperFactory.OPTIMIZE_MAPPER;

import co.elastic.clients.elasticsearch._types.BulkByPaginatedSearchFailure;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.Script;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.tasks.ListRequest;
import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.repository.TaskRepository;
import io.camunda.optimize.service.exceptions.OptimizeByQueryFailureException;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import io.camunda.optimize.upgrade.es.TaskResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.slf4j.Logger;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
public class TaskRepositoryES extends TaskRepository {

  private static final Logger LOG = org.slf4j.LoggerFactory.getLogger(TaskRepositoryES.class);
  private final OptimizeElasticsearchClient esClient;
  private final ConfigurationService configurationService;

  public TaskRepositoryES(
      final OptimizeElasticsearchClient esClient, final ConfigurationService configurationService) {
    this.esClient = esClient;
    this.configurationService = configurationService;
  }

  @Override
  public List<TaskRepository.TaskProgressInfo> tasksProgress(final String action) {
    final ListRequest request = ListRequest.of(b -> b.actions(action).detailed(true));
    return safe(
        () ->
            Optional.ofNullable(esClient.getTaskList(request).tasks())
                .map(
                    tasks ->
                        tasks.flat().stream()
                            .filter(taskInfo -> taskInfo.status() != null)
                            .map(taskInfo -> taskInfo.status().toJson().asJsonObject())
                            .map(
                                status ->
                                    new TaskProgressInfo(
                                        getProgress(status),
                                        status.getInt("total"),
                                        getProcessedTasksCount(status)))
                            .toList())
                .orElse(List.of()),
        e -> "Failed to fetch task progress from Elasticsearch!",
        LOG);
  }

  @Override
  public TaskResponse getTaskResponse(final String taskId) throws IOException {
    final Request request = new Request(HttpGet.METHOD_NAME, "/" + TASKS_ENDPOINT + "/" + taskId);
    final Response response = esClient.performRequest(request);
    return OPTIMIZE_MAPPER.readValue(response.getEntity().getContent(), TaskResponse.class);
  }

  public boolean tryUpdateByQueryRequest(
      final String updateItemIdentifier,
      final Script updateScript,
      final Query filterQuery,
      final String... indices) {
    return tryUpdateByQueryRequest(updateItemIdentifier, updateScript, filterQuery, false, indices);
  }

  public boolean tryUpdateByQueryRequest(
      final String updateItemIdentifier,
      final Script updateScript,
      final Query filterQuery,
      final boolean failOnVersionConflicts,
      final String... indices) {
    return tryUpdateByQueryRequest(
        updateItemIdentifier, updateScript, filterQuery, failOnVersionConflicts, null, indices);
  }

  public boolean tryUpdateByQueryRequest(
      final String updateItemIdentifier,
      final Script updateScript,
      final Query filterQuery,
      final boolean failOnVersionConflicts,
      final Integer scrollSize,
      final String... indices) {
    LOG.debug("Updating {}", updateItemIdentifier);
    final boolean clusterTaskCheckingEnabled =
        configurationService
            .getElasticSearchConfiguration()
            .getConnection()
            .isClusterTaskCheckingEnabled();

    final UpdateByQueryRequest updateByQueryRequest =
        UpdateByQueryRequest.of(
            b -> {
              b.index(esClient.addPrefixesToIndices(indices))
                  .query(filterQuery)
                  .conflicts(failOnVersionConflicts ? Conflicts.Abort : Conflicts.Proceed)
                  .script(updateScript)
                  .waitForCompletion(!clusterTaskCheckingEnabled)
                  .refresh(true);
              if (scrollSize != null) {
                b.scrollSize(scrollSize.longValue());
              }
              return b;
            });

    if (clusterTaskCheckingEnabled) {
      return asyncUpdate(updateItemIdentifier, filterQuery, updateByQueryRequest);
    } else {
      return syncUpdate(updateByQueryRequest);
    }
  }

  public boolean tryDeleteByQueryRequest(
      final Query query,
      final String deletedItemIdentifier,
      final boolean refresh,
      final String... indices) {
    return tryDeleteByQueryRequest(query, deletedItemIdentifier, refresh, false, indices);
  }

  /**
   * @param failOnVersionConflicts if {@code true}, the request aborts on the first version conflict
   *     (a concurrent write on a matched document), which surfaces the conflict via the existing
   *     failures-check as an {@link OptimizeByQueryFailureException}.
   */
  public boolean tryDeleteByQueryRequest(
      final Query query,
      final String deletedItemIdentifier,
      final boolean refresh,
      final boolean failOnVersionConflicts,
      final String... indices) {
    LOG.debug("Deleting {}", deletedItemIdentifier);
    final boolean clusterTaskCheckingEnabled =
        configurationService
            .getElasticSearchConfiguration()
            .getConnection()
            .isClusterTaskCheckingEnabled();

    final DeleteByQueryRequest request =
        DeleteByQueryRequest.of(
            b ->
                b.index(esClient.addPrefixesToIndices(indices))
                    .query(query)
                    .refresh(refresh)
                    .waitForCompletion(!clusterTaskCheckingEnabled)
                    .conflicts(failOnVersionConflicts ? Conflicts.Abort : Conflicts.Proceed));

    if (clusterTaskCheckingEnabled) {
      return asyncDelete(query, deletedItemIdentifier, request);
    } else {
      return syncDelete(request);
    }
  }

  private boolean syncUpdate(final UpdateByQueryRequest request) {
    try {
      final UpdateByQueryResponse response = esClient.submitUpdateTask(request);
      throwOnFailures(response.failures());
      final Long updated = response.updated();
      return updated != null && updated > 0L;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Error while trying to submit update task", e);
    }
  }

  private boolean asyncUpdate(
      final String updateItemIdentifier,
      final Query filterQuery,
      final UpdateByQueryRequest updateByQueryRequest) {
    final String taskId;
    try {
      taskId = esClient.submitUpdateTask(updateByQueryRequest).task();
    } catch (final IOException e) {
      // The query can hold personal data such as a user ID, so only DEBUG logs it.
      LOG.debug("Failed updateBy task for [{}] had query [{}]", updateItemIdentifier, filterQuery);
      final String errorMessage =
          String.format("Could not create updateBy task for [%s]!", updateItemIdentifier);
      LOG.error(errorMessage, e);
      throw new OptimizeRuntimeException(errorMessage, e);
    }

    waitUntilTaskIsFinished(taskId, updateItemIdentifier);

    try {
      final TaskResponse.Status taskStatus = getTaskResponse(taskId).getTaskStatus();
      LOG.debug("Updated [{}] {}.", taskStatus.getDeleted(), updateItemIdentifier);
      return taskStatus.getUpdated() > 0L;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          String.format(
              "Error while trying to read Elasticsearch task status with ID: [%s]", taskId),
          e);
    }
  }

  private boolean syncDelete(final DeleteByQueryRequest request) {
    try {
      final DeleteByQueryResponse response = esClient.submitDeleteTask(request);
      throwOnFailures(response.failures());
      final Long deleted = response.deleted();
      return deleted != null && deleted > 0L;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Error while trying to submit update task", e);
    }
  }

  private boolean asyncDelete(
      final Query query, final String deletedItemIdentifier, final DeleteByQueryRequest request) {
    final String taskId;
    try {
      taskId = esClient.submitDeleteTask(request).task();
    } catch (final IOException e) {
      // The query can hold personal data such as a user ID, so only DEBUG logs it.
      LOG.debug("Failed delete task for [{}] had query [{}]", deletedItemIdentifier, query);
      final String errorMessage =
          String.format("Could not create delete task for [%s]!", deletedItemIdentifier);
      LOG.error(errorMessage, e);
      throw new OptimizeRuntimeException(errorMessage, e);
    }

    waitUntilTaskIsFinished(taskId, deletedItemIdentifier);

    try {
      final TaskResponse.Status taskStatus = getTaskResponse(taskId).getTaskStatus();
      LOG.debug(
          "Deleted [{}] out of [{}] {}.",
          taskStatus.getDeleted(),
          taskStatus.getTotal(),
          deletedItemIdentifier);
      return taskStatus.getDeleted() > 0L;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          String.format(
              "Error while trying to read Elasticsearch task status with ID: [%s]", taskId),
          e);
    }
  }

  private void throwOnFailures(final List<BulkByPaginatedSearchFailure> failures) {
    if (failures != null && !failures.isEmpty()) {
      final String message =
          "A synchronous delete/update by query task contained failures: " + failures;
      LOG.error(message);
      throw new OptimizeByQueryFailureException(message);
    }
  }
}

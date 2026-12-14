/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import io.camunda.exporter.ExporterMetadata;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.notifier.IncidentNotifier;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.IncidentBulkUpdate;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.IncidentDocument;
import io.camunda.exporter.tasks.incident.IncidentUpdateRepository.NonIncidentBulkUpdate;
import io.camunda.exporter.tasks.util.AdaptiveBatchSize;
import io.camunda.exporter.tasks.util.BulkRequestTooLargeException;
import io.camunda.webapps.operate.TreePath;
import io.camunda.webapps.schema.entities.incident.IncidentEntity;
import io.camunda.webapps.schema.entities.incident.IncidentState;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.common.tasks.BackgroundTask;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.annotation.WillCloseWhenClosed;
import org.agrona.LangUtil;
import org.slf4j.Logger;

public final class IncidentUpdateTask implements BackgroundTask {
  private static final long SHUTDOWN_CHECK_INTERVAL_MS = 100;

  private final ExporterMetadata metadata;
  private final IncidentUpdateRepository repository;
  private final boolean ignoreMissingData;
  private final ExecutorService executor;
  private final Logger logger;
  private final Duration waitForRefreshInterval;
  private final IncidentNotifier incidentNotifier;
  private final CamundaExporterMetrics metrics;

  private final AdaptiveBatchSize batchSize;

  public IncidentUpdateTask(
      final ExporterMetadata metadata,
      final IncidentUpdateRepository repository,
      final boolean ignoreMissingData,
      final int batchSize,
      final ExecutorService executor,
      @WillCloseWhenClosed final IncidentNotifier incidentNotifier,
      final CamundaExporterMetrics metrics,
      final Logger logger) {
    this(
        metadata,
        repository,
        ignoreMissingData,
        batchSize,
        executor,
        incidentNotifier,
        metrics,
        logger,
        Duration.ofSeconds(5));
  }

  @VisibleForTesting("allow configuring the refresh interval to speed tests up")
  IncidentUpdateTask(
      final ExporterMetadata metadata,
      final IncidentUpdateRepository repository,
      final boolean ignoreMissingData,
      final int batchSize,
      final ExecutorService executor,
      @WillCloseWhenClosed final IncidentNotifier incidentNotifier,
      final CamundaExporterMetrics metrics,
      final Logger logger,
      final Duration waitForRefreshInterval) {
    this.metadata = metadata;
    this.repository = repository;
    this.ignoreMissingData = ignoreMissingData;
    this.batchSize = new AdaptiveBatchSize(batchSize);
    this.executor = executor;
    this.metrics = metrics;
    this.logger = logger;
    this.waitForRefreshInterval = waitForRefreshInterval;
    this.incidentNotifier = incidentNotifier;
  }

  @Override
  public CompletionStage<Integer> execute() {
    final CompletableFuture<Integer> result;
    try {
      result = processNextBatch();
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(adjustBatchSizeAndReturnCause(e));
    }

    return result.handleAsync(
        (documentsUpdated, error) -> {
          if (error != null) {
            throw new CompletionException(adjustBatchSizeAndReturnCause(error));
          }

          return documentsUpdated;
        },
        executor);
  }

  @Override
  public String getCaption() {
    return "Incident update task";
  }

  @Override
  public void close() {
    incidentNotifier.close();
  }

  /** The read is the only lever on fan-out, so it is all that is reduced. */
  private Throwable adjustBatchSizeAndReturnCause(final Throwable error) {
    final var cause = FuturesUtil.unwrapCompletionException(error);
    if (!(cause instanceof BulkRequestTooLargeException)) {
      return cause;
    }

    if (batchSize.halve()) {
      logger.warn(
          """
            The store refused the incident update write for being too large; retrying with at most \
            {} pending update(s) per cycle instead of {}.""",
          batchSize.current(),
          batchSize.configured(),
          cause);
    } else {
      logger.warn(
          """
            The store refused the incident update write for being too large at a single pending \
            update; one incident fans out into more documents than it accepts per request.""",
          cause);
    }

    return cause;
  }

  /**
   * To better document which methods run in parallel and which work on the entire batch, this is a
   * simplified call stack hierarchy for incident processing:
   *
   * <p>processNextBatch
   *
   * <ul>
   *   <li>BATCH: getPendingIncidentsBatch
   *   <li>BATCH: searchForInstances
   *       <ul>
   *         <li>BATCH: checkDataAndCollectParentTreePaths (modifies state adding treePath)
   *       </ul>
   *   <li>BATCH: processIncidents
   *       <ul>
   *         <li>PARALLEL: mapActiveIncidentsToAffectedInstances (modifies state w/ computeIfAbsent)
   *         <li>PARALLEL: processIncident
   *             <ul>
   *               <li>PARALLEL: createProcessInstanceUpdates
   *             </ul>
   *         <li>BATCH: BulkUpdate flow nodes + process instances
   *         <li>BATCH: BulkUpdate incidents
   *         <li>Send notifications for incidents that changed state to ACTIVE
   *       </ul>
   * </ul>
   */
  private CompletableFuture<Integer> processNextBatch() {
    final var state = new IncidentsState();
    final var batch = getPendingIncidentsBatch(state);
    if (batch.newIncidentStates().isEmpty()) {
      return CompletableFuture.completedFuture(0);
    }
    logger.trace("Applying the following pending incident updates: {}", batch.newIncidentStates());
    final var check = searchForInstances(state);
    final int incidentCount = batch.newIncidentStates().size();
    if (check != InstancesCheck.OK) {
      // there was missing data, but this is often transient, so we just skip this batch for now.
      // we return the batch size so it's clear that we want to try again soon (as there was work
      // to do, but we just can't do it ATM)
      metrics.recordIncidentUpdatesRetriesNeeded(incidentCount);
      return CompletableFuture.completedFuture(incidentCount);
    }

    state
        .getIncidentDocuments()
        .forEach(
            (incidentDocument) -> {
              if (incidentDocument.incident().getTreePath() == null) {
                final var treePath = state.incidentTreePaths().get(incidentDocument.id());
                incidentDocument.incident().setTreePath(treePath);
              }
            });
    return CompletableFuture.completedFuture(processIncidents(state, batch))
        .thenComposeAsync(
            documentsUpdated -> {
              logger.trace(
                  """
        Finished applying {} pending incident updates ({} documents updated), updating last \
        incident update position to {}""",
                  incidentCount,
                  documentsUpdated,
                  batch.highestPosition());

              metadata.setIncidentQueueState(IncidentQueueState.of(batch.highestPosition()));
              batchSize.reset();

              metrics.recordIncidentUpdatesProcessed(incidentCount);
              metrics.recordIncidentUpdatesDocumentsUpdated(documentsUpdated);
              return CompletableFuture.completedFuture(documentsUpdated);
            },
            executor);
  }

  // Shutdown can discard a continuation on this executor without completing its stage.
  // Check for shutdown periodically, but don't time out work waiting for CPU budget.
  private <T> T await(final CompletionStage<T> stage) {
    final var future = stage.toCompletableFuture();
    while (true) {
      try {
        return future.get(SHUTDOWN_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
      } catch (final TimeoutException e) {
        if (executor.isShutdown()) {
          throw new CancellationException("Incident update executor is shutting down");
        }
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new CompletionException(e);
      } catch (final ExecutionException e) {
        throw new CompletionException(e.getCause());
      }
    }
  }

  private InstancesCheck searchForInstances(final IncidentsState state) {
    queryData(state);
    if (checkDataAndCollectParentTreePaths(state, false) != InstancesCheck.OK) {
      // if it failed once we want to give it a chance and to import more data
      // next failure will fail in case ignoring of missing data is not configured
      uncheckedThreadSleep();
      queryData(state);
      final var check = checkDataAndCollectParentTreePaths(state, ignoreMissingData);
      if (check != InstancesCheck.OK) {
        return check;
      }
    }

    final var flowNodeKeys =
        state.getIncidentDocuments().stream()
            .map(IncidentDocument::incident)
            .map(IncidentEntity::getFlowNodeInstanceKey)
            .map(String::valueOf)
            .distinct()
            .toList();

    final var flowNodes = await(repository.getFlowNodesInListView(flowNodeKeys));

    flowNodes.forEach(doc -> state.addFlowNodeInstanceInListView(doc.id(), doc.index()));

    return InstancesCheck.OK;
  }

  private InstancesCheck checkDataAndCollectParentTreePaths(
      final IncidentsState state, final boolean forceIgnoreMissingData) {
    final var incidentDocuments = state.getIncidentDocuments();
    final Set<Long> processInstanceKeys =
        incidentDocuments.stream()
            .map(IncidentDocument::incident)
            .map(IncidentEntity::getProcessInstanceKey)
            .collect(Collectors.toSet());

    final Set<Long> deletedProcessInstances =
        await(repository.deletedProcessInstances(processInstanceKeys));

    for (final var incidentDocument : incidentDocuments) {
      final IncidentEntity incident = incidentDocument.incident();
      String piTreePath = state.processInstanceTreePaths().get(incident.getProcessInstanceKey());
      if (piTreePath == null || piTreePath.isEmpty()) {
        if (deletedProcessInstances.contains(incident.getProcessInstanceKey())) {
          logger.debug(
              """
                Process instance with the key {} was deleted. Incident post processing will be \
                skipped for id {}.""",
              incident.getProcessInstanceKey(),
              incident.getId());

          state.skipIncident(incidentDocument);
          continue;
        }
        if (!forceIgnoreMissingData) {
          logger.warn(
              """
            Process instance {} is not yet imported for incident {}; the update cannot be \
            correctly applied. Operation will be retried...
            """,
              incident.getProcessInstanceKey(),
              incident.getId());
          return InstancesCheck.MISSING_DATA;
        } else {
          logger.warn(
              """
                Process instance {} is not yet imported for incident {}; the update cannot be \
                correctly applied. Since ignoreMissingData is on, we will apply with sparse tree
                path.
                """,
              incident.getId(),
              incident.getProcessInstanceKey());
          piTreePath =
              new TreePath()
                  .startTreePath(String.valueOf(incident.getProcessInstanceKey()))
                  .toString();
        }
      }

      state
          .incidentTreePaths()
          .put(
              incident.getId(),
              new TreePath(piTreePath)
                  .appendFlowNode(incident.getFlowNodeId())
                  .appendFlowNodeInstance(String.valueOf(incident.getFlowNodeInstanceKey()))
                  .toString());
    }
    return InstancesCheck.OK;
  }

  private void queryData(final IncidentsState state) {
    final var incidents = state.getIncidentDocuments();
    final var processInstanceIds =
        incidents.stream()
            .map(IncidentDocument::incident)
            .map(IncidentEntity::getProcessInstanceKey)
            .map(String::valueOf)
            .distinct()
            .toList();

    final var instances = await(repository.getProcessInstances(processInstanceIds));

    recordDuplicationMetrics(
        instances.stream().map(IncidentUpdateRepository.ProcessInstanceDocument::id).toList(),
        "process instance",
        metrics::recordIncidentUpdatesDuplicateProcessInstances);

    instances.forEach(
        instance -> {
          state.addProcessInstance(instance.id(), instance.index());
          // An imported process instance may have a null/empty treePath (e.g. migrated 8.7 data, or
          // a partial list-view document re-created via upsert after archival, where
          // ListViewProcessInstanceFromProcessInstanceHandler only writes treePath when non-null).
          // The treePath map is a ConcurrentHashMap, which rejects null values, so a raw put would
          // throw an NPE. This is a permanent condition that would never resolve by retrying, so
          // instead of skipping the entry (which would stall downstream as MISSING_DATA, or fail in
          // processIncidentInBatch when the key is absent), we fall back to a sparse tree path so
          // the incident update can still make progress. A genuinely not-yet-imported instance is
          // absent from this result entirely, so it still has no entry here and is retried.
          final var treePath = instance.treePath();
          if (treePath == null || treePath.isEmpty()) {
            final var sparseTreePath =
                new TreePath().startTreePath(String.valueOf(instance.key())).toString();
            logger.warn(
                "Process instance {} has no treePath. Falling back to the sparse tree path {} so incident updates can make progress.",
                instance.key(),
                sparseTreePath);
            state.processInstanceTreePaths().put(instance.key(), sparseTreePath);
          } else {
            state.processInstanceTreePaths().put(instance.key(), treePath);
          }
        });
  }

  private int processIncidents(
      final IncidentsState state, final IncidentUpdateRepository.PendingIncidentUpdateBatch batch) {
    final var incidentBulkUpdate = new IncidentBulkUpdate();
    final var nonIncidentBulkUpdate = new NonIncidentBulkUpdate();
    final var updates =
        mapActiveIncidentsToAffectedInstances(state)
            .thenApplyAsync(
                ignored -> {
                  seedResolvedIncidentsAsActive(state, batch);
                  return null;
                },
                executor)
            .thenComposeAsync(
                ignored ->
                    // processIncident one at a time, stopping if an error is raised
                    FuturesUtil.traverseIgnoring(
                        state.getIncidentDocuments(),
                        incident ->
                            processIncidentInBatch(
                                state, incident, batch, incidentBulkUpdate, nonIncidentBulkUpdate),
                        executor),
                executor)
            .thenCompose(
                ignored -> bulkUpdateAndNotify(state, nonIncidentBulkUpdate, incidentBulkUpdate));
    return await(updates);
  }

  private CompletionStage<Integer> bulkUpdateAndNotify(
      final IncidentsState state,
      final NonIncidentBulkUpdate nonIncidentBulkUpdate,
      final IncidentBulkUpdate incidentBulkUpdate) {
    // bulk update in two parts, so any errors with the non-incident updates won't leave us with a
    // partial update of the incident documents - which might cause us to retry, but skip sending
    // notifications for those incidents on the retry
    return repository
        .bulkUpdate(nonIncidentBulkUpdate)
        .thenCompose(
            nonIncidentUpdatedIds ->
                repository
                    .bulkUpdate(incidentBulkUpdate)
                    .thenApply(
                        incidentUpdatedIds -> mergeIds(nonIncidentUpdatedIds, incidentUpdatedIds)))
        .exceptionallyCompose(
            error -> {
              final var cause = Throwables.getRootCause(error);
              if (cause instanceof final IncidentPartialBulkUpdateException e) {
                // If we get a partial failure (some incidents updates ok in one shard, but
                // not another) then we will do a "best effort" attempt to still send notifications.
                // Otherwise, on a retry we would not reattempt to send notifications as the
                // incident documents would already have been updated.
                // This is very much a workaround to reduce the likelihood of notifications
                // not being sent. We eventually want to rework/remove this task entirely
                // so hopefully we can make sending notifications more robust then.
                final var updatedIds = e.getUpdatedIds();
                logger.warn(
                    "Partial bulk incident update failure, will attempt to send notifications for incidents: {}",
                    updatedIds);

                return notifyIncidents(
                        updatedIds,
                        incidentBulkUpdate.incidentRequests(),
                        state.getIncidentDocuments())
                    .thenCompose(
                        ignored ->
                            CompletableFuture.failedFuture(
                                new ExporterException(
                                    "Not all incidents were updated during bulk update", e)));
              }
              return CompletableFuture.failedFuture(error);
            })
        .thenCompose(
            updatedIds ->
                notifyIncidents(
                    updatedIds,
                    incidentBulkUpdate.incidentRequests(),
                    state.getIncidentDocuments()));
  }

  private List<String> mergeIds(
      final List<String> nonIncidentUpdatedIds, final List<String> incidentUpdatedIds) {
    return ImmutableList.<String>builder()
        .addAll(nonIncidentUpdatedIds)
        .addAll(incidentUpdatedIds)
        .build();
  }

  private void seedResolvedIncidentsAsActive(
      final IncidentsState state, final IncidentUpdateRepository.PendingIncidentUpdateBatch batch) {
    for (final var incident : state.getIncidentDocuments()) {
      final var newState = batch.newIncidentStates().get(incident.incident().getKey());
      if (newState != IncidentState.RESOLVED) {
        continue;
      }

      final var treePath = state.incidentTreePaths().get(incident.id());
      if (treePath == null) {
        continue;
      }

      final var parsedTreePath = new TreePath(treePath);
      parsedTreePath
          .extractProcessInstanceIds()
          .forEach(id -> state.addPiIdsWithIncidentIds(id, incident.id()));
      parsedTreePath
          .extractFlowNodeInstanceIds()
          .forEach(id -> state.addFniIdsWithIncidentIds(id, incident.id()));
    }
  }

  private CompletableFuture<Void> processIncidentInBatch(
      final IncidentsState state,
      final IncidentDocument incident,
      final IncidentUpdateRepository.PendingIncidentUpdateBatch batch,
      final IncidentBulkUpdate incidentBulkUpdate,
      final NonIncidentBulkUpdate nonIncidentBulkUpdate) {
    final var processInstanceKey = incident.incident().getProcessInstanceKey();
    final var treePath = state.incidentTreePaths().get(incident.id());
    final var newState = batch.newIncidentStates().get(incident.incident().getKey());

    final CompletableFuture<?> future;
    if (!state.processInstanceTreePaths().containsKey(processInstanceKey)) {
      if (!ignoreMissingData) {
        return CompletableFuture.failedFuture(
            new ExporterException(
                "Failed to apply incident update for incident '%s'; related process instance '%d' is not visible yet, but may be later."
                    .formatted(incident.id(), processInstanceKey)));
      }

      logger.warn(
          """
            Failed to apply incident update for incident '{}'; related process instance '{}' is \
            not visible. As ignoreMissingData is on, we will skip updating the process instance or \
            flow node instances, and only update the incident.""",
          incident.id(),
          processInstanceKey);
      future = CompletableFuture.completedFuture(null);
    } else {
      final var parsedTreePath = new TreePath(treePath);
      final var piIds = parsedTreePath.extractProcessInstanceIds();
      final var fniIds =
          removeProcessInstanceIds(parsedTreePath.extractFlowNodeInstanceIds(), piIds);

      future =
          createProcessInstanceUpdates(state, incident, newState, piIds, nonIncidentBulkUpdate)
              .thenComposeAsync(
                  unused ->
                      createFlowNodeInstanceUpdates(
                          state, incident, newState, fniIds, nonIncidentBulkUpdate),
                  executor);
    }

    return future.thenApplyAsync(
        unused -> {
          incidentBulkUpdate
              .incidentRequests()
              .add(newIncidentUpdate(incident, newState, treePath));
          return null;
        },
        executor);
  }

  private List<String> removeProcessInstanceIds(
      final List<String> fniIds, final List<String> piIds) {
    final var piIdSet = Set.copyOf(piIds);
    final var fnIdsFiltered = new ArrayList<String>(fniIds.size());
    for (final var fnId : fniIds) {
      if (!piIdSet.contains(fnId)) {
        fnIdsFiltered.add(fnId);
      } else {
        logger.debug("Skipping flow node instance id {} as it is also a process instance id", fnId);
      }
    }
    return fnIdsFiltered;
  }

  private CompletableFuture<Void> createFlowNodeInstanceUpdates(
      final IncidentsState state,
      final IncidentDocument incident,
      final IncidentState newState,
      final List<String> fniIds,
      final NonIncidentBulkUpdate updates) {
    final CompletableFuture<?>[] futures = {
      CompletableFuture.completedFuture(null), CompletableFuture.completedFuture(null)
    };
    if (!state.flowNodeInstanceIndices().keySet().containsAll(fniIds)) {
      futures[0] =
          repository
              .getFlowNodeInstances(fniIds)
              .toCompletableFuture()
              .thenApply(
                  documents -> {
                    for (final var document : documents) {
                      state.addFlowNodeInstance(document.id(), document.index());
                    }
                    return null;
                  });
    }

    if (!state.flowNodeInstanceInListViewIndices().keySet().containsAll(fniIds)) {
      futures[1] =
          repository
              .getFlowNodesInListView(fniIds)
              .toCompletableFuture()
              .thenApply(
                  documents -> {
                    for (final var document : documents) {
                      state.addFlowNodeInstanceInListView(document.id(), document.index());
                    }
                    return null;
                  });
    }

    return CompletableFuture.allOf(futures)
        .thenComposeAsync(
            ignored -> {
              recordFlownodeDuplicationMetrics(state);
              for (final var fniId : fniIds) {
                final var listViewIndices = state.flowNodeInstanceInListViewIndices().get(fniId);
                final var flowNodeIndices = state.flowNodeInstanceIndices().get(fniId);
                if (listViewIndices != null
                    && !listViewIndices.isEmpty()
                    && flowNodeIndices != null
                    && !flowNodeIndices.isEmpty()) {
                  createFlowNodeInstanceUpdate(
                      state, incident, newState, fniId, flowNodeIndices, updates, listViewIndices);
                } else {
                  if (!ignoreMissingData) {
                    return CompletableFuture.failedFuture(
                        new ExporterException(
                            """
              Flow node instance %s affected by incident %s cannot be updated because there is no \
              document for it in the list view index yet; this will be retried later."""
                                .formatted(fniId, incident.id())));
                  }

                  logger.warn(
                      """
            Flow node instance {} affected by incident {} cannot be updated because there is no \
            document for it in the list view index yet; since ignoreMissingData is on, we will \
            skip updating for now, which may result in inconsistencies.""",
                      fniId,
                      incident.id());
                }
              }
              return CompletableFuture.completedFuture(null);
            },
            executor);
  }

  private void createFlowNodeInstanceUpdate(
      final IncidentsState state,
      final IncidentDocument incident,
      final IncidentState newState,
      final String fniId,
      final Collection<String> flowNodeIndices,
      final NonIncidentBulkUpdate updates,
      final Collection<String> listViewIndices) {
    final var hasIncident = IncidentState.ACTIVE == newState;
    final boolean changedState;
    if (hasIncident) {
      changedState = state.addFniIdsWithIncidentIds(fniId, incident.id());
    } else {
      changedState = state.removeIncidentIdByFniId(fniId, incident.id());
    }

    final var treePath = new TreePath(incident.incident().getTreePath());
    final var routing =
        treePath
            .processInstanceForFni(fniId)
            .orElseGet(() -> String.valueOf(incident.incident().getProcessInstanceKey()));
    if (changedState) {
      flowNodeIndices.forEach(
          index ->
              updates
                  .flowNodeInstanceRequests()
                  .add(
                      FlowNodeInstanceUpdate.id(fniId)
                          .index(index)
                          .hasIncident(hasIncident)
                          .build()));
      listViewIndices.forEach(
          index ->
              updates
                  .listViewRequests()
                  .add(
                      ListViewInstanceUpdate.id(fniId)
                          .index(index)
                          .hasIncident(hasIncident)
                          .routing(routing)
                          .build()));
    }
  }

  private CompletableFuture<Void> createProcessInstanceUpdates(
      final IncidentsState state,
      final IncidentDocument incident,
      final IncidentState newState,
      final List<String> piIds,
      final NonIncidentBulkUpdate updates) {
    var fetchMissingProcessInstances = CompletableFuture.completedFuture(null);
    if (!state.processInstanceIndices().keySet().containsAll(piIds)) {
      fetchMissingProcessInstances =
          repository
              .getProcessInstances(piIds)
              .toCompletableFuture()
              .thenApply(
                  processInstances -> {
                    for (final var processInstance : processInstances) {
                      state.addProcessInstance(processInstance.id(), processInstance.index());
                    }
                    return null;
                  });
    }

    return fetchMissingProcessInstances.thenComposeAsync(
        ignored -> {
          for (final var piId : piIds) {
            final var indexes = state.processInstanceIndices().get(piId);
            if (indexes != null) {
              createProcessInstanceUpdate(state, incident.id(), newState, piId, updates, indexes);
            } else {
              if (!ignoreMissingData) {
                return CompletableFuture.failedFuture(
                    new ExporterException(
                        """
                Process instance %s affected by incident %s cannot be updated because there is no \
                document for it in the list view index yet; this will be retried later."""
                            .formatted(piId, incident.id())));
              }

              logger.warn(
                  """
            Process instance {} affected by incident {} cannot be updated because there is no \
            document for it in the list view index yet; since ignoreMissingData is on, we will \
            skip updating for now, which may result in inconsistencies.""",
                  piId,
                  incident.id());
            }
          }
          return CompletableFuture.completedFuture(null);
        },
        executor);
  }

  private void createProcessInstanceUpdate(
      final IncidentsState state,
      final String incidentId,
      final IncidentState newState,
      final String piId,
      final NonIncidentBulkUpdate updates,
      final Collection<String> indexes) {
    final var hasIncident = IncidentState.ACTIVE == newState;
    final boolean changedState;
    if (hasIncident) {
      changedState = state.addPiIdsWithIncidentIds(piId, incidentId);
    } else {
      changedState = state.removeIncidentIdByPiId(piId, incidentId);
    }
    if (changedState) {
      for (final var index : indexes) {
        updates
            .listViewRequests()
            .add(
                ListViewInstanceUpdate.id(piId)
                    .index(index)
                    .hasIncident(hasIncident)
                    .routing(piId)
                    .build());
      }
    }
  }

  private CompletableFuture<Integer> notifyIncidents(
      final List<String> updatedIds,
      final Collection<IncidentUpdate> incidentUpdates,
      final Collection<IncidentDocument> incidentDocuments) {
    final var incidentsById =
        incidentDocuments.stream()
            .map(IncidentDocument::incident)
            .collect(Collectors.groupingBy(IncidentEntity::getId));
    final var incidentUpdatesById =
        incidentUpdates.stream().collect(Collectors.groupingBy(IncidentTaskUpdate::id));
    final var incidentsToNotify =
        updatedIds.stream()
            .filter(incidentUpdatesById::containsKey)
            .filter(id -> shouldNotifyAboutUpdate(incidentUpdatesById.get(id).getFirst()))
            .distinct()
            .map(incidentsById::get)
            .map(List::getFirst)
            .toList();
    if (incidentsToNotify.isEmpty()) {
      return CompletableFuture.completedFuture(updatedIds.size());
    }
    return incidentNotifier.notifyAsync(incidentsToNotify).thenApply(ignored -> updatedIds.size());
  }

  private boolean shouldNotifyAboutUpdate(final IncidentUpdate update) {
    final var stateUpdate = update.state();
    if (stateUpdate != null) {
      return IncidentState.RESOLVED != stateUpdate && IncidentState.MIGRATED != stateUpdate;
    }
    return false;
  }

  private IncidentUpdate newIncidentUpdate(
      final IncidentDocument incident, final IncidentState state, final String treePath) {
    var builder = IncidentUpdate.id(incident.id()).index(incident.index()).state(state);
    if (IncidentState.ACTIVE == state) {
      builder = builder.treePath(treePath);
    }
    return builder.build();
  }

  private CompletableFuture<Void> mapActiveIncidentsToAffectedInstances(
      final IncidentsState state) {
    final CompletableFuture<List<String>> treePathTermsFutures =
        FuturesUtil.parTraverse(
                state.incidentTreePaths().values(),
                treePath -> repository.analyzeTreePath(treePath).toCompletableFuture())
            .thenApply(lists -> lists.stream().flatMap(List::stream).collect(Collectors.toList()));

    return treePathTermsFutures
        .thenComposeAsync(
            treePathTerms ->
                repository.getActiveIncidentsByTreePaths(treePathTerms).toCompletableFuture(),
            executor)
        .thenApplyAsync(
            activeIncidentTreePaths -> {
              for (final var activeIncidentTreePath : activeIncidentTreePaths) {
                final var treePath = new TreePath(activeIncidentTreePath.treePath());
                final var piIds = treePath.extractProcessInstanceIds();
                final var fniIds = treePath.extractFlowNodeInstanceIds();

                piIds.forEach(id -> state.addPiIdsWithIncidentIds(id, activeIncidentTreePath.id()));
                fniIds.forEach(
                    id -> state.addFniIdsWithIncidentIds(id, activeIncidentTreePath.id()));
              }
              return null;
            },
            executor);
  }

  private IncidentUpdateRepository.PendingIncidentUpdateBatch getPendingIncidentsBatch(
      final IncidentsState state) {
    final IncidentUpdateRepository.PendingIncidentUpdateBatch pendingIncidentsBatch =
        await(
            repository.getPendingIncidentsBatch(
                metadata.getIncidentQueueState(), batchSize.current()));

    if (pendingIncidentsBatch.newIncidentStates().isEmpty()) {
      return pendingIncidentsBatch;
    }

    logger.trace(
        "Processing incident ids <-> intents: {}", pendingIncidentsBatch.newIncidentStates());

    final var incidentIds =
        pendingIncidentsBatch.newIncidentStates().keySet().stream().map(String::valueOf).toList();
    final Collection<IncidentDocument> incidents =
        await(repository.getIncidentDocuments(incidentIds));
    final var absentIncidents = new HashSet<>(pendingIncidentsBatch.newIncidentStates().keySet());
    for (final var incident : incidents) {
      state.addIncidentDocument(incident);
      absentIncidents.remove(incident.incident().getKey());
    }

    if (!absentIncidents.isEmpty()) {
      if (!ignoreMissingData) {
        throw new ExporterException(
            """
                Failed to fetch incidents associated with post-export updates; it's possible they \
                are simply not visible yet. Missing incident IDs: [%s]"""
                .formatted(absentIncidents));
      }

      logger.warn(
          """
            Not all incidents to update are visible yet; as ignoreMissingData flag is on, we will \
            ignore this for now, which means updates to the following incidents will be missing: \
            [{}]""",
          absentIncidents);
    }

    if (incidentIds.size() < incidents.size()) {
      recordDuplicationMetrics(
          incidents.stream().map(IncidentDocument::id).toList(),
          "incident",
          metrics::recordIncidentUpdatesDuplicateIncidents);
    }

    return pendingIncidentsBatch;
  }

  private <T> void recordDuplicationMetrics(
      final List<T> ids, final String type, final Consumer<Integer> recordDuplicatesMetric) {
    final var frequencies =
        ids.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    var totalDuplicates = 0;
    final var duplicates = new LinkedHashSet<>();
    for (final var entry : frequencies.entrySet()) {
      if (entry.getValue() > 1L) {
        duplicates.add(entry.getKey());
        totalDuplicates += (entry.getValue().intValue() - 1);
      }
    }

    recordDuplication(totalDuplicates, duplicates, type, recordDuplicatesMetric);
  }

  private void recordFlownodeDuplicationMetrics(final IncidentsState state) {
    var totalDuplicates = 0;
    final var duplicates = new LinkedHashSet<>();

    for (final var entry : state.flowNodeInstanceIndices().entrySet()) {
      final var numIndexes = entry.getValue().size();
      if (numIndexes > 1) {
        duplicates.add(entry.getKey());
        totalDuplicates += (numIndexes - 1);
      }
    }

    for (final var entry : state.flowNodeInstanceInListViewIndices().entrySet()) {
      final var numIndexes = entry.getValue().size();
      if (numIndexes > 1) {
        duplicates.add(entry.getKey());
        totalDuplicates += (numIndexes - 1);
      }
    }

    recordDuplication(
        totalDuplicates,
        duplicates,
        "flow node instance",
        metrics::recordIncidentUpdatesDuplicateFlowNodeInstances);
  }

  private <T> void recordDuplication(
      final int totalDuplicates,
      final Set<T> duplicates,
      final String type,
      final Consumer<Integer> recordDuplicatesMetric) {
    if (totalDuplicates > 0) {
      logger.warn(
          """
        Found {} duplicate {} documents - will update all duplicates. Example IDs: {}.
        This may indicate a problem with archiving.
      """,
          totalDuplicates,
          type,
          duplicates.stream().limit(10).collect(Collectors.toList()));
      recordDuplicatesMetric.accept(totalDuplicates);
    }
  }

  private void uncheckedThreadSleep() {
    try {
      Thread.sleep(waitForRefreshInterval.toMillis(), waitForRefreshInterval.toNanosPart());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      LangUtil.rethrowUnchecked(e);
    }
  }

  enum InstancesCheck {
    OK,
    MISSING_DATA
  }
}

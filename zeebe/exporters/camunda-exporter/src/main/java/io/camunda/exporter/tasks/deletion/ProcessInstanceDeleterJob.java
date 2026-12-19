/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.tasks.retention.ProcessInstanceRetentionBatch;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.zeebe.exporter.common.tasks.BackgroundTask;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import org.slf4j.Logger;

public class ProcessInstanceDeleterJob implements BackgroundTask {
  private static final Map<String, List<String>> PROCESS_INSTANCE_FILTER =
      Map.of(
          ListViewTemplate.JOIN_RELATION, List.of(ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION));
  private static final Map<String, List<String>> VARIABLES_FILTER =
      Map.of(ListViewTemplate.JOIN_RELATION, List.of(ListViewTemplate.VARIABLES_JOIN_RELATION));
  private static final Map<String, List<String>> ACTIVITIES_FILTER =
      Map.of(ListViewTemplate.JOIN_RELATION, List.of(ListViewTemplate.ACTIVITIES_JOIN_RELATION));

  private final TargetIndexLocator targetIndexLocator;
  private final DeletionRepository deletionRepository;
  private final TemplateDeletes processInstanceDeletes;
  private final TemplateDeletes subProcessInstanceDeletes;
  private final List<TemplateDeletes> dependantDeletes;
  private final TemplateDeletes nonProcessInstanceDeletes;
  private final CamundaExporterMetrics metrics;
  private final Logger logger;
  private final Executor executor;

  public ProcessInstanceDeleterJob(
      final TargetIndexLocator targetIndexLocator,
      final DeletionRepository deletionRepository,
      final ListViewTemplate listViewTemplate,
      final List<ProcessInstanceDependant> processInstanceDependants,
      final CamundaExporterMetrics metrics,
      final Logger logger,
      final Executor executor) {
    this.targetIndexLocator = targetIndexLocator;
    this.deletionRepository = deletionRepository;
    processInstanceDeletes =
        new TemplateDeletes(listViewTemplate, PROCESS_INSTANCE_FILTER, Map.of());
    subProcessInstanceDeletes =
        new TemplateDeletes(
            listViewTemplate,
            ProcessInstanceRetentionBatch::createListViewSubProcessInstanceFilterForBatch);
    dependantDeletes = new ArrayList<>(processInstanceDependants.size() + 1);
    for (final var dependant : processInstanceDependants) {
      dependantDeletes.add(new TemplateDeletes(dependant));
    }
    // we can delete the non-process instance documents at the same time as the other dependent
    // docs. we can do this in parallel as they should not overlap with each other
    dependantDeletes.add(new TemplateDeletes(listViewTemplate, VARIABLES_FILTER, Map.of()));
    dependantDeletes.add(new TemplateDeletes(listViewTemplate, ACTIVITIES_FILTER, Map.of()));

    // catch all for anything else that isn't process instance, variable for activity
    nonProcessInstanceDeletes =
        new TemplateDeletes(listViewTemplate, Map.of(), PROCESS_INSTANCE_FILTER);

    this.metrics = metrics;
    this.logger = logger;
    this.executor = executor;
  }

  @Override
  public CompletableFuture<Integer> execute() {
    final var timer = Timer.start();

    return deletionRepository
        .getProcessInstancesNextBatch()
        .thenComposeAsync(this::deleteBatch, executor)
        // measured after the whole run, so it includes searching and deleting
        .whenCompleteAsync((val, err) -> metrics.measureDeletionDuration(timer), executor);
  }

  private CompletableFuture<Integer> deleteBatch(final ProcessInstanceDeletionBatch batch) {
    if (batch == null || batch.isEmpty()) {
      logger.trace("No more process instances to delete.");
      return CompletableFuture.completedFuture(0);
    }

    logger.trace("Following process instances are found for deleting: {}", batch);
    metrics.recordProcessInstancesDeleting(batch.size());

    return deleteDependants(batch)
        .thenComposeAsync(ignore -> delete(nonProcessInstanceDeletes, batch), executor)
        .thenComposeAsync(
            // Deletes the descendant process instances of the batch's root process instances, but
            // not the root process instances themselves. We need to ensure that the root process
            // instances are deleted last, otherwise if we have a partial failure during we could
            // end up with dangling descendant process instances that cannot be deleted as we no
            // longer see the root process instance in the index.
            ignore -> delete(subProcessInstanceDeletes, batch),
            executor)
        .thenComposeAsync(
            // only delete the process instances after all dependants have been deleted, to avoid
            // orphaned documents
            ignored -> deleteProcessInstances(batch),
            executor);
  }

  private CompletableFuture<Void> deleteDependants(final ProcessInstanceDeletionBatch batch) {
    final var futures =
        dependantDeletes.stream()
            .map(deletes -> delete(deletes, batch))
            .toArray(CompletableFuture[]::new);
    return CompletableFuture.allOf(futures);
  }

  private CompletableFuture<Integer> deleteProcessInstances(
      final ProcessInstanceDeletionBatch batch) {
    return delete(processInstanceDeletes, batch)
        .thenApply(
            ignored -> {
              // recorded before the future completes, so before the task is rescheduled
              metrics.recordProcessInstancesDeleted(batch.size());
              return batch.size();
            });
  }

  private CompletableFuture<Void> delete(
      final TemplateDeletes deletes, final ProcessInstanceDeletionBatch batch) {

    final var maybeFilter = deletes.createFilter(batch);
    if (maybeFilter.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    final var filter = maybeFilter.get();
    final var storageOrdinal = batch.storageOrdinal();
    final var template = deletes.template();
    final var index = targetIndexLocator.locateOrdinalIndex(template, storageOrdinal);
    return deletionRepository.deleteDocumentsById(index.name(), filter, executor);
  }

  record TemplateDeletes(
      IndexTemplateDescriptor template,
      Function<ProcessInstanceDeletionBatch, Optional<FilterByKeysQuery<String>>> createFilter,
      Map<String, List<String>> inclusions,
      Map<String, List<String>> exclusions) {

    public TemplateDeletes(final IndexTemplateDescriptor template) {
      this(template, Map.of(), Map.of());
    }

    public TemplateDeletes(
        final IndexTemplateDescriptor template,
        final Function<ProcessInstanceDeletionBatch, Optional<FilterByKeysQuery<String>>>
            createFilter) {
      this(template, createFilter, Map.of(), Map.of());
    }

    public TemplateDeletes(
        final IndexTemplateDescriptor template,
        final Map<String, List<String>> inclusions,
        final Map<String, List<String>> exclusions) {
      this(
          template,
          batch -> Optional.of(batch.createFilterForBatch(template)),
          inclusions,
          exclusions);
    }

    Optional<FilterByKeysQuery<String>> createFilter(final ProcessInstanceDeletionBatch batch) {
      return createFilter
          .apply(batch)
          .map(filter -> filter.inclusions(inclusions).exclusions(exclusions));
    }
  }
}

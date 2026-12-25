/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.archiver;

import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.tasks.archiver.ArchiveBatch.BasicArchiveBatch;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.webapps.schema.descriptors.BatchOperationDependant;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.template.BatchOperationTemplate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

public class BatchOperationArchiverJob extends ArchiverJob<ArchiveBatch.BasicArchiveBatch> {

  private final BatchOperationTemplate batchOperationTemplate;
  private final List<BatchOperationDependant> batchOperationDependants;
  private final Logger logger;

  public BatchOperationArchiverJob(
      final ArchiverRepository repository,
      final BatchOperationTemplate batchOperationTemplate,
      final List<BatchOperationDependant> batchOperationDependants,
      final CamundaExporterMetrics metrics,
      final Logger logger,
      final Executor executor) {
    super(
        repository,
        metrics,
        logger,
        executor,
        metrics::recordBatchOperationsArchiving,
        metrics::recordBatchOperationsArchived);
    this.batchOperationTemplate = batchOperationTemplate;
    this.batchOperationDependants =
        batchOperationDependants.stream()
            .sorted(Comparator.comparing(BatchOperationDependant::getFullQualifiedName))
            .toList(); // sort to ensure the execution order is stable
    this.logger = logger;
  }

  @Override
  String getJobName() {
    return BatchOperationTemplate.INDEX_NAME;
  }

  @Override
  CompletableFuture<ArchiveBatch.BasicArchiveBatch> getNextBatch() {
    return getArchiverRepository().getBatchOperationsNextBatch();
  }

  @Override
  BatchOperationTemplate getTemplateDescriptor() {
    return batchOperationTemplate;
  }

  @Override
  protected CompletableFuture<Integer> archive(
      final IndexTemplateDescriptor templateDescriptor, final BasicArchiveBatch batch) {
    return archiveBatchDependants(batch)
        .thenComposeAsync(v -> super.archive(templateDescriptor, batch), getExecutor());
  }

  @Override
  protected FilterByKeysQuery<String> createFilterForBatch(
      final IndexTemplateDescriptor templateDescriptor, final BasicArchiveBatch batch) {
    final String field;
    final List<String> ids;

    switch (templateDescriptor) {
      case final BatchOperationTemplate ignored:
        field = BatchOperationTemplate.ID;
        ids = batch.ids();
        break;
      case final BatchOperationDependant dependant:
        field = dependant.getBatchOperationDependantField();
        ids = batch.ids().stream().filter(StringUtils::isNumeric).toList();
        final int skipped = batch.ids().size() - ids.size();
        if (skipped > 0) {
          logger.debug(
              "Skipping {} non-numeric batch operation ID(s) when archiving batch dependents from {} index.",
              skipped,
              dependant.getFullQualifiedName());
        }
        break;
      default:
        throw new IllegalArgumentException(
            "Unsupported template descriptor: " + templateDescriptor.getClass().getName());
    }
    return FilterByKeysQuery.of(field, ids);
  }

  private CompletableFuture<Void> archiveBatchDependants(final BasicArchiveBatch batch) {
    final var futures = new ArrayList<CompletableFuture<?>>();

    for (final var dependant : batchOperationDependants) {
      futures.add(super.archive(dependant, batch, dependant.getBatchOperationDependantFilters()));
    }

    return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
  }
}

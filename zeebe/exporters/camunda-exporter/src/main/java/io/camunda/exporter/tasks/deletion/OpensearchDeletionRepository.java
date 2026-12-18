/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import io.camunda.exporter.ExporterResourceProvider;
import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.tasks.util.AsyncDocumentPipeline.DocumentBatch;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.exporter.tasks.util.OpensearchRepository;
import io.camunda.exporter.tasks.util.SearchAfter;
import io.camunda.exporter.tasks.util.SearchAfterOS;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import javax.annotation.WillCloseWhenClosed;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.SortOptions;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.SearchRequest.Builder;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.search.Hit;
import org.slf4j.Logger;

public class OpensearchDeletionRepository extends OpensearchRepository
    implements DeletionRepository {
  private final DeleteByIdPipeline pipeline;
  private final int partitionId;
  private final HistoryConfiguration config;
  private final IndexTemplateDescriptor listViewTemplate;
  private final CamundaExporterMetrics metrics;

  public OpensearchDeletionRepository(
      final int partitionId,
      final HistoryConfiguration config,
      final ExporterResourceProvider resourceProvider,
      @WillCloseWhenClosed final OpenSearchAsyncClient client,
      final Executor executor,
      final CamundaExporterMetrics metrics,
      final Logger logger) {
    super(client, executor, logger);
    this.partitionId = partitionId;
    this.config = config;
    listViewTemplate = resourceProvider.getIndexTemplateDescriptor(ListViewTemplate.class);
    this.metrics = metrics;

    pipeline = new DeleteByIdPipeline(config.getRetention().getDeleter(), this, metrics, logger);
  }

  @Override
  public CompletableFuture<Void> deleteDocumentsById(
      final String indexName, final FilterByKeysQuery<String> filter, final Executor executor) {
    // a query without keys would match every document passing the remaining filters
    if (filter.isEmpty()) {
      return CompletableFuture.completedFuture(null);
    }
    return pipeline.deleteDocumentsById(indexName, filter, executor);
  }

  @Override
  public CompletableFuture<ProcessInstanceDeletionBatch> getProcessInstancesNextBatch() {
    final var request =
        new Builder()
            .trackTotalHits(t -> t.enabled(false))
            .index(listViewTemplate.getOrdinalIndexPattern())
            .requestCache(false)
            .allowNoIndices(true)
            .ignoreUnavailable(true)
            .allowPartialSearchResults(false)
            .query(
                Query.of(
                    q ->
                        q.bool(
                            b ->
                                b.filter(
                                        finishedProcessInstancesQuery(
                                            "now-" + config.getRetention().getMinimumAge(),
                                            partitionId,
                                            config.getProcessInstanceRetentionMode()))
                                    // a document without an ordinal would be deleted from the
                                    // wrong index and, sorting first, block every later batch
                                    .filter(
                                        f ->
                                            f.exists(
                                                e -> e.field(ListViewTemplate.STORAGE_ORDINAL)))
                                    // also exclude document that are set to the main index as
                                    // those should never exist in the ordinal indexes (and the
                                    // deleter should not yet be deleting them). We do not expect
                                    // this to happen, but if it does, we want to avoid deleting
                                    // them
                                    .mustNot(
                                        mn ->
                                            mn.term(
                                                t ->
                                                    t.field(ListViewTemplate.STORAGE_ORDINAL)
                                                        .value(
                                                            FieldValue.of(
                                                                StorageOrdinalRelated
                                                                    .MAIN_INDEX)))))))
            .size(config.getRetention().getDeleter().getEntityBatchSize())
            .source(
                s ->
                    s.filter(
                        f ->
                            f.includes(
                                List.of(
                                    ListViewTemplate.KEY,
                                    ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY,
                                    ListViewTemplate.STORAGE_ORDINAL))))
            .sort(
                // a batch only covers one storage ordinal, so sort by it first to fill batches
                SortOptions.of(
                    sort ->
                        sort.field(
                            field ->
                                field
                                    .field(ListViewTemplate.STORAGE_ORDINAL)
                                    .order(SortOrder.Asc))),
                SortOptions.of(
                    sort ->
                        sort.field(
                            field -> field.field(ListViewTemplate.END_DATE).order(SortOrder.Asc))))
            .build();

    final var timer = Timer.start();
    try {
      return client
          .search(request, ProcessInstanceForListViewEntity.class)
          .whenCompleteAsync((ignored, error) -> metrics.measureDeletionSearch(timer), executor)
          .thenApplyAsync(
              response ->
                  ProcessInstanceDeletionBatch.from(
                      response.hits().hits().stream().map(Hit::source).toList(),
                      config.getProcessInstanceRetentionMode()),
              executor);
    } catch (final IOException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  @Override
  public CompletableFuture<DocumentBatch<DocToDelete, SearchAfter>> searchDocumentsToDelete(
      final String indexName,
      final FilterByKeysQuery<?> filter,
      final SearchAfter searchAfter,
      final int batchSize) {
    final Query query = toQuery(filter);
    final Builder requestBuilder =
        new Builder()
            .trackTotalHits(t -> t.enabled(false))
            .index(indexName)
            .requestCache(false)
            .allowNoIndices(true)
            .ignoreUnavailable(true)
            .allowPartialSearchResults(false)
            .query(query)
            .size(batchSize)
            .source(s -> s.fetch(false))
            .seqNoPrimaryTerm(true)
            .sort(sort -> sort.field(field -> field.field("id").order(SortOrder.Asc)))
            // the same id can exist in several indices matched by the pattern (e.g. runtime and
            // dated); without a tiebreaker, search_after would skip the remaining ones
            .sort(sort -> sort.field(field -> field.field("_index").order(SortOrder.Asc)));

    if (searchAfter != null) {
      ((SearchAfterOS) searchAfter).apply(requestBuilder);
    }

    final var timer = Timer.start();
    try {
      return client
          .search(requestBuilder.build(), Object.class)
          .whenCompleteAsync(
              (response, error) -> metrics.measureDeletionDocIdsSearchDuration(timer), executor)
          .thenApply(
              response -> {
                final List<Hit<Object>> hits = response.hits().hits();
                if (hits.isEmpty()) {
                  return DocumentBatch.empty();
                }

                return DocumentBatch.from(
                    hits.stream()
                        .map(
                            h ->
                                new DocToDelete(
                                    h.id(), h.routing(), h.index(), h.seqNo(), h.primaryTerm()))
                        .toList(),
                    new SearchAfterOS(hits.getLast().sort()));
              });
    } catch (final IOException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  @Override
  public CompletableFuture<Integer> deleteDocBatch(
      final DocumentBatch<DocToDelete, SearchAfter> batch) {
    if (batch.isEmpty()) {
      return CompletableFuture.completedFuture(0);
    }

    final var docs = batch.documents();
    final var operations =
        docs.stream()
            .map(
                d ->
                    BulkOperation.of(
                        b ->
                            b.delete(
                                del ->
                                    del.id(d.id())
                                        .routing(d.routing())
                                        .index(d.index())
                                        .ifSeqNo(d.seqNo())
                                        .ifPrimaryTerm(d.primaryTerm()))))
            .toList();

    final BulkRequest request = BulkRequest.of(b -> b.operations(operations));

    final var timer = Timer.start();
    try {
      return client
          .bulk(request)
          .thenApplyAsync(this::getDeletedDocCount, executor)
          .whenCompleteAsync(
              (deleted, error) -> metrics.measureDeletionDelete(deleted, timer), executor)
          .thenApply(Math::toIntExact);
    } catch (final IOException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private long getDeletedDocCount(final BulkResponse response) {
    if (response.errors()) {
      final var indexes =
          response.items().stream().map(BulkResponseItem::index).collect(Collectors.toSet());
      final var failedItems =
          response.items().stream().filter(item -> item.error() != null).toList();
      final var message =
          "There were %d errors deleting %d docs from %s: %s"
              .formatted(
                  failedItems.size(),
                  response.items().size(),
                  indexes,
                  collectBulkErrorsIntoMessage(response.items()));
      if (failedItems.stream()
          .allMatch(item -> DeleteByIdSupport.isRetryableBulkItemFailure(item.status()))) {
        throw new IncompleteDocumentDeletionException(message);
      }
      throw new IllegalStateException(message);
    }

    // only count DELETE bulk operation where result was `deleted`
    return response.items().stream().filter(i -> "deleted".equals(i.result())).count();
  }
}

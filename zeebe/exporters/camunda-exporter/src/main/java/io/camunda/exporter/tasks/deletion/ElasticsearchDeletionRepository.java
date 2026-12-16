/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest.Builder;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TrackHits;
import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration.ProcessInstanceRetentionMode;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.tasks.util.AsyncDocumentPipeline.DocumentBatch;
import io.camunda.exporter.tasks.util.ElasticsearchRepository;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.exporter.tasks.util.SearchAfter;
import io.camunda.exporter.tasks.util.SearchAfterES;
import io.camunda.search.schema.config.DeleterConfiguration;
import io.camunda.search.schema.config.RetentionConfiguration;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import org.slf4j.Logger;

public class ElasticsearchDeletionRepository extends ElasticsearchRepository
    implements DeletionRepository {
  private final DeleteByIdPipeline pipeline;
  private final DeleterConfiguration config;
  private final RetentionConfiguration retention;
  private final ProcessInstanceRetentionMode retentionMode;
  private final int partitionId;
  private final IndexTemplateDescriptor listViewTemplate;

  public ElasticsearchDeletionRepository(
      final DeleterConfiguration config,
      final RetentionConfiguration retention,
      final ProcessInstanceRetentionMode retentionMode,
      final int partitionId,
      final IndexTemplateDescriptor listViewTemplate,
      final ElasticsearchAsyncClient client,
      final Executor executor,
      final CamundaExporterMetrics metrics,
      final Logger logger) {
    super(client, executor, logger);
    this.config = config;
    this.retention = retention;
    this.retentionMode = retentionMode;
    this.partitionId = partitionId;
    this.listViewTemplate = listViewTemplate;

    pipeline = new DeleteByIdPipeline(config, this, metrics, logger);
  }

  @Override
  public CompletableFuture<ProcessInstanceDeletionBatch> getProcessInstancesNextBatch() {
    final var request =
        new SearchRequest.Builder()
            .trackTotalHits(TrackHits.of(t -> t.enabled(false)))
            .index(listViewTemplate.getOrdinalIndexPattern())
            .requestCache(false)
            .allowNoIndices(true)
            .ignoreUnavailable(true)
            .allowPartialSearchResults(false)
            .query(
                finishedProcessInstancesQuery(
                    "now-" + retention.getMinimumAge(), partitionId, retentionMode))
            .size(config.getEntityBatchSize())
            .source(
                s ->
                    s.filter(
                        f ->
                            f.includes(
                                ListViewTemplate.KEY,
                                ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY,
                                ListViewTemplate.STORAGE_ORDINAL)))
            .sort(
                // a batch only covers one storage ordinal, so sort by it first to fill batches;
                // documents without one are treated as being in the main index
                SortOptions.of(
                    s ->
                        s.field(
                            f ->
                                f.field(ListViewTemplate.STORAGE_ORDINAL)
                                    .order(SortOrder.Asc)
                                    .missing(FieldValue.of(StorageOrdinalRelated.MAIN_INDEX)))),
                SortOptions.of(
                    s -> s.field(f -> f.field(ListViewTemplate.END_DATE).order(SortOrder.Asc))))
            .build();

    return client
        .search(request, ProcessInstanceForListViewEntity.class)
        .thenApplyAsync(
            response ->
                ProcessInstanceDeletionBatch.from(
                    response.hits().hits().stream().map(Hit::source).toList(), retentionMode),
            executor);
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
  public CompletableFuture<DocumentBatch<DocToDelete, SearchAfter>> searchDocumentsToDelete(
      final String indexName,
      final FilterByKeysQuery<?> filter,
      final SearchAfter searchAfter,
      final int batchSize) {
    final Query query = toQuery(filter);
    final Builder requestBuilder =
        new SearchRequest.Builder()
            .trackTotalHits(TrackHits.of(t -> t.enabled(false)))
            .index(indexName)
            .requestCache(false)
            .allowNoIndices(true)
            .ignoreUnavailable(true)
            .allowPartialSearchResults(false)
            .query(query)
            .size(batchSize)
            .source(s -> s.fetch(false))
            .seqNoPrimaryTerm(true)
            .sort(
                SortOptions.of(s -> s.field(f -> f.field("id").order(SortOrder.Asc))),
                // the same id can exist in several indices matched by the pattern (e.g. runtime
                // and dated); without a tiebreaker, search_after would skip the remaining ones
                SortOptions.of(s -> s.field(f -> f.field("_index").order(SortOrder.Asc))));

    if (searchAfter != null) {
      ((SearchAfterES) searchAfter).apply(requestBuilder);
    }

    return client
        .search(requestBuilder.build())
        .thenApply(
            response -> {
              final List<Hit<Void>> hits = response.hits().hits();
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
                  new SearchAfterES(hits.getLast().sort()));
            });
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
                    new BulkOperation.Builder()
                        .delete(
                            del ->
                                del.id(d.id())
                                    .routing(d.routing())
                                    .index(d.index())
                                    .ifSeqNo(d.seqNo())
                                    .ifPrimaryTerm(d.primaryTerm()))
                        .build())
            .toList();

    final var request = new BulkRequest.Builder().operations(operations).build();

    return client
        .bulk(request)
        .thenApplyAsync(this::getDeletedDocCount, executor)
        .thenApply(Math::toIntExact);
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

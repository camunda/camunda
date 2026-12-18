/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.util;

import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration.ProcessInstanceRetentionMode;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.zeebe.exporter.api.ExporterException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.annotation.WillCloseWhenClosed;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.Time;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.QueryBuilders;
import org.opensearch.client.opensearch._types.query_dsl.TermsQuery;
import org.opensearch.client.opensearch.core.ClearScrollRequest;
import org.opensearch.client.opensearch.core.SearchRequest.Builder;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.search.Hit;
import org.slf4j.Logger;

public class OpensearchRepository implements AutoCloseable {

  private static final Time SCROLL_KEEP_ALIVE = Time.of(t -> t.time("1m"));
  private static final int SCROLL_PAGE_SIZE = 100;
  protected final OpenSearchAsyncClient client;
  protected final Executor executor;
  protected final Logger logger;

  public OpensearchRepository(
      @WillCloseWhenClosed final OpenSearchAsyncClient client,
      final Executor executor,
      final Logger logger) {
    this.client = client;
    this.executor = executor;
    this.logger = logger;
  }

  /**
   * Variant of {@link #fetchUnboundedDocumentCollection(Builder, Class, Function)} to use when you
   * don't care about the source document, meaning you won't be using any deserialization
   * functionality.
   */
  public <T> CompletionStage<Collection<T>> fetchUnboundedDocumentCollection(
      final Builder requestBuilder, final Function<Hit<Object>, T> transformer) {
    return fetchUnboundedDocumentCollection(requestBuilder, Object.class, transformer);
  }

  public <TDocument, TResult> CompletionStage<Collection<TResult>> fetchUnboundedDocumentCollection(
      final Builder requestBuilder,
      final Class<TDocument> type,
      final Function<Hit<TDocument>, TResult> transformer) {
    final var request =
        requestBuilder
            .allowNoIndices(true)
            .scroll(SCROLL_KEEP_ALIVE)
            .size(SCROLL_PAGE_SIZE)
            .build();

    try {
      return client
          .search(request, type)
          .thenComposeAsync(
              r -> {
                try {
                  return clearScrollOnComplete(
                      r.scrollId(),
                      scrollDocuments(
                          r.hits().hits(), r.scrollId(), new ArrayList<>(), transformer, type));
                } catch (final Exception e) {
                  // scrollDocuments may fail, in which case we still want to clear the scroll
                  // anyway
                  // we don't need to do this later on however, since at this point our async
                  // pipeline
                  // is set up already to clear it
                  return clearScroll(r.scrollId(), null, e);
                }
              },
              executor);
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  protected static <T> Query toQuery(final FilterByKeysQuery<T> filterByKeys) {
    if (filterByKeys.isEmpty()) {
      // without the key clause the query would match every document passing the other filters
      throw new IllegalArgumentException(
          "Expected filter to have at least one key to match, but got %s".formatted(filterByKeys));
    }
    final Map<String, List<T>> keysByField = filterByKeys.keysByField();
    final Map<String, String> inclusionFilters = filterByKeys.inclusionFilters();
    final Map<String, String> exclusionFilters = filterByKeys.exclusionFilters();
    final var boolBuilder = QueryBuilders.bool();

    // Match any keys
    if (!keysByField.isEmpty()) {
      final var keysBoolBuilder = QueryBuilders.bool();
      for (final var entry : keysByField.entrySet()) {
        keysBoolBuilder.should(buildIdTermsQuery(entry.getKey(), entry.getValue()).toQuery());
      }
      keysBoolBuilder.minimumShouldMatch("1");
      boolBuilder.filter(keysBoolBuilder.build().toQuery());
    }

    // Match all additional inclusion filters
    for (final var filter : inclusionFilters.entrySet()) {
      boolBuilder.filter(
          f -> f.term(t -> t.field(filter.getKey()).value(FieldValue.of(filter.getValue()))));
    }

    // Exclude all docs matching exclusion filters
    for (final var filter : exclusionFilters.entrySet()) {
      boolBuilder.mustNot(
          f -> f.term(t -> t.field(filter.getKey()).value(FieldValue.of(filter.getValue()))));
    }

    // Exclude all docs matching any of the excluded keys
    for (final var entry : filterByKeys.excludedKeysByField().entrySet()) {
      boolBuilder.mustNot(buildIdTermsQuery(entry.getKey(), entry.getValue()).toQuery());
    }

    return boolBuilder.build().toQuery();
  }

  protected static Query finishedProcessInstancesQuery(
      final String archivingTimePoint,
      final int partitionId,
      final ProcessInstanceRetentionMode retentionMode) {
    final var endDateQ =
        QueryBuilders.range()
            .field(ListViewTemplate.END_DATE)
            .lte(JsonData.of(archivingTimePoint))
            .build();
    final var isProcessInstanceQ =
        QueryBuilders.term()
            .field(ListViewTemplate.JOIN_RELATION)
            .value(FieldValue.of(ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION))
            .build();
    final var partitionQ =
        QueryBuilders.term()
            .field(ListViewTemplate.PARTITION_ID)
            .value(FieldValue.of(partitionId))
            .build();

    final Query hierarchyQ;

    if (retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY
        || retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY_IGNORE_LEGACY) {
      final var rootExists =
          QueryBuilders.exists()
              .field(ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY)
              .build()
              .toQuery();
      final var parentExists =
          QueryBuilders.exists()
              .field(ListViewTemplate.PARENT_PROCESS_INSTANCE_KEY)
              .build()
              .toQuery();

      // (parentPI IS NULL AND rootPI IS NOT NULL) (New hierarchy filter)
      final var newHierarchy =
          QueryBuilders.bool().mustNot(parentExists).must(rootExists).build().toQuery();

      if (retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY) {
        // (rootPI IS NULL) (Legacy)
        final var legacy = QueryBuilders.bool().mustNot(rootExists).build().toQuery();
        hierarchyQ =
            QueryBuilders.bool()
                .should(newHierarchy)
                .should(legacy)
                .minimumShouldMatch("1")
                .build()
                .toQuery();
      } else {
        // when IGNORE_LEGACY, only consider new hierarchy filter
        hierarchyQ = newHierarchy;
      }
    } else {
      hierarchyQ = null;
    }

    final var builder =
        QueryBuilders.bool()
            .filter(endDateQ.toQuery(), isProcessInstanceQ.toQuery(), partitionQ.toQuery());

    if (hierarchyQ != null) {
      builder.filter(hierarchyQ);
    }

    return builder.build().toQuery();
  }

  private static <T> TermsQuery buildIdTermsQuery(
      final String idFieldName, final List<T> idValues) {
    return QueryBuilders.terms()
        .field(idFieldName)
        .terms(
            terms -> terms.value(idValues.stream().map(OpensearchRepository::fieldValue).toList()))
        .build();
  }

  private static FieldValue fieldValue(final Object value) {
    // OS client does not have a generic FieldValue.of(Object)
    // so we'll do some basic translation here
    if (value instanceof final String s) {
      return FieldValue.of(s);
    } else if (value instanceof final Long l) {
      return FieldValue.of(l);
    } else if (value instanceof final Integer i) {
      return FieldValue.of(i);
    }
    throw new IllegalArgumentException("Unsupported type: " + value.getClass() + " " + value);
  }

  private <T> CompletionStage<T> clearScrollOnComplete(
      final String scrollId, final CompletionStage<T> scrollOperation) {
    return scrollOperation
        // we combine `handleAsync` and `thenComposeAsync` to emulate the behavior of a try/finally
        // so we always clear the scroll even if the future is already failed
        .handleAsync((result, error) -> clearScroll(scrollId, result, error), executor)
        .thenComposeAsync(Function.identity(), executor);
  }

  private <T> CompletableFuture<T> clearScroll(
      final String scrollId, final T result, final Throwable error) {
    final var request = new ClearScrollRequest.Builder().scrollId(scrollId).build();
    final CompletionStage<T> endResult =
        error != null
            ? CompletableFuture.failedFuture(error)
            : CompletableFuture.completedFuture(result);
    try {
      return client
          .clearScroll(request)
          .exceptionallyAsync(
              clearError -> {
                logger.warn(
                    """
                        Failed to clear scroll context; this could eventually lead to \
                        increased resource usage in OpenSearch""",
                    clearError);

                return null;
              },
              executor)
          .thenComposeAsync(ignored -> endResult, executor);
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private <TResult, TDocument> CompletionStage<Collection<TDocument>> scrollDocuments(
      final List<Hit<TResult>> hits,
      final String scrollId,
      final List<TDocument> accumulator,
      final Function<Hit<TResult>, TDocument> transformer,
      final Class<TResult> type) {
    if (hits.isEmpty()) {
      return CompletableFuture.completedFuture(accumulator);
    }

    for (final var hit : hits) {
      accumulator.add(transformer.apply(hit));
    }

    try {
      return client
          .scroll(r -> r.scrollId(scrollId).scroll(SCROLL_KEEP_ALIVE), type)
          .thenComposeAsync(
              r -> scrollDocuments(r.hits().hits(), r.scrollId(), accumulator, transformer, type),
              executor);
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  public Throwable collectBulkErrors(final List<BulkResponseItem> items) {
    final var message = collectBulkErrorsIntoMessage(items);
    return new ExporterException(message);
  }

  public String collectBulkErrorsIntoMessage(final List<BulkResponseItem> items) {
    final var collectedErrors = new ArrayList<String>();
    items.stream()
        .flatMap(item -> Optional.ofNullable(item.error()).stream())
        .collect(Collectors.groupingBy(ErrorCause::type))
        .forEach(
            (type, errors) ->
                collectedErrors.add(
                    String.format(
                        "Failed to update %d item(s) of bulk update [type: %s, reason: %s]",
                        errors.size(), type, errors.getFirst().reason())));

    return "Failed to flush bulk request: " + collectedErrors;
  }

  @Override
  public void close() throws Exception {
    client._transport().close();
  }
}

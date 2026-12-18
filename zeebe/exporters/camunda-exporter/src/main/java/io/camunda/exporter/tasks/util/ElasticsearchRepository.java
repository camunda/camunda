/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.util;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorCause;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQuery;
import co.elastic.clients.elasticsearch.core.ClearScrollRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest.Builder;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.transport.TransportException;
import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration.ProcessInstanceRetentionMode;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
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
import org.slf4j.Logger;

public class ElasticsearchRepository implements AutoCloseable {

  public static final Time SCROLL_KEEP_ALIVE = Time.of(t -> t.time("1m"));
  public static final int SCROLL_PAGE_SIZE = 100;
  private static final String CIRCUIT_BREAKER_ERROR_TYPE = "circuit_breaking_exception";
  private static final int CONTENT_TOO_LARGE_STATUS_CODE = 413;
  protected final ElasticsearchAsyncClient client;
  protected final Executor executor;
  protected final Logger logger;

  public ElasticsearchRepository(
      @WillCloseWhenClosed final ElasticsearchAsyncClient client,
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
                // scrollDocuments may fail, in which case we still want to clear the scroll anyway
                // we don't need to do this later on however, since at this point our async pipeline
                // is set up already to clear it
                return clearScroll(r.scrollId(), null, e);
              }
            },
            executor);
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
        keysBoolBuilder.should(s -> s.terms(buildIdTermsQuery(entry.getKey(), entry.getValue())));
      }
      keysBoolBuilder.minimumShouldMatch("1");
      boolBuilder.filter(keysBoolBuilder.build()._toQuery());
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
      boolBuilder.mustNot(f -> f.terms(buildIdTermsQuery(entry.getKey(), entry.getValue())));
    }

    return boolBuilder.build()._toQuery();
  }

  /**
   * Build a query to find process instances that have completed with an endDate older than the
   * provided endDateTimePoint (e.g. "now-1h")
   *
   * @param endDateTimePoint cutoff time
   * @param partitionId the partition we are looking at
   * @param retentionMode controls whether we use PI hierarchy or not when deciding which PIs we
   *     look for
   * @return an ES Query that can be used to find those process instances
   */
  protected static Query finishedProcessInstancesQuery(
      final String endDateTimePoint,
      final int partitionId,
      final ProcessInstanceRetentionMode retentionMode) {
    final var endDateQ =
        QueryBuilders.range(
            q -> q.date(d -> d.field(ListViewTemplate.END_DATE).lte(endDateTimePoint)));
    final var isProcessInstanceQ =
        QueryBuilders.term(
            q ->
                q.field(ListViewTemplate.JOIN_RELATION)
                    .value(ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION));
    final var partitionQ =
        QueryBuilders.term(q -> q.field(ListViewTemplate.PARTITION_ID).value(partitionId));

    final Query hierarchyQ;

    if (retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY
        || retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY_IGNORE_LEGACY) {
      final var rootExists =
          QueryBuilders.exists(e -> e.field(ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY));
      final var parentExists =
          QueryBuilders.exists(e -> e.field(ListViewTemplate.PARENT_PROCESS_INSTANCE_KEY));

      // (parentPI IS NULL AND rootPI IS NOT NULL) (New hierarchy filter)
      final var newHierarchy = QueryBuilders.bool(b -> b.mustNot(parentExists).must(rootExists));

      if (retentionMode == ProcessInstanceRetentionMode.PI_HIERARCHY) {
        // (rootPI IS NULL) (Legacy)
        final var legacyPiFilter = QueryBuilders.bool(b -> b.mustNot(rootExists));
        hierarchyQ =
            QueryBuilders.bool(
                b -> b.should(newHierarchy).should(legacyPiFilter).minimumShouldMatch("1"));
      } else {
        // when ignoring legacy, only use hierarchy filter
        hierarchyQ = newHierarchy;
      }
    } else {
      hierarchyQ = null;
    }

    return QueryBuilders.bool(
        q -> {
          q.filter(endDateQ, isProcessInstanceQ, partitionQ);
          if (hierarchyQ != null) {
            q.filter(hierarchyQ);
          }
          return q;
        });
  }

  private static <T> TermsQuery buildIdTermsQuery(
      final String idFieldName, final List<T> idValues) {
    return QueryBuilders.terms()
        .field(idFieldName)
        .terms(terms -> terms.value(idValues.stream().map(FieldValue::of).toList()))
        .build();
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

    return client
        .scroll(r -> r.scrollId(scrollId).scroll(SCROLL_KEEP_ALIVE), type)
        .thenComposeAsync(
            r -> scrollDocuments(r.hits().hits(), r.scrollId(), accumulator, transformer, type),
            executor);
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
    return client
        .clearScroll(request)
        .exceptionallyAsync(
            clearError -> {
              logger.warn(
                  """
                      Failed to clear scroll context; this could eventually lead to \
                      increased resource usage in Elastic""",
                  clearError);

              return null;
            },
            executor)
        .thenComposeAsync(ignored -> endResult, executor);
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

  /**
   * Recognizes a request refused for its size, so callers can write less instead of retrying it
   * unchanged. Only a refused request counts: a breaker tripping per item reflects the node's heap,
   * not this request, so it is back pressure to retry.
   */
  public Throwable translateBulkFailure(final Throwable error) {
    final var cause = FuturesUtil.unwrapCompletionException(error);

    if (cause instanceof final ElasticsearchException e
        && CIRCUIT_BREAKER_ERROR_TYPE.equals(e.error().type())) {
      return new BulkRequestTooLargeException(
          "Elasticsearch rejected the bulk request: " + e.error().reason(), cause);
    }

    if (cause instanceof final TransportException e
        && e.statusCode() == CONTENT_TOO_LARGE_STATUS_CODE) {
      return new BulkRequestTooLargeException(
          "Elasticsearch refused the bulk request as larger than http.max_content_length", cause);
    }

    return cause;
  }

  @Override
  public void close() throws Exception {
    client.close();
  }
}

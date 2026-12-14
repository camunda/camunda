/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.exporter.config.ExporterConfiguration.HistoryConfiguration.ProcessInstanceRetentionMode;
import io.camunda.exporter.metrics.CamundaExporterMetrics;
import io.camunda.exporter.tasks.util.AsyncDocumentPipeline.DocumentBatch;
import io.camunda.exporter.tasks.util.SearchAfter;
import io.camunda.search.schema.config.DeleterConfiguration;
import io.camunda.search.schema.config.RetentionConfiguration;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import io.camunda.webapps.schema.entities.listview.ProcessInstanceForListViewEntity;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.OperationType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpensearchDeletionRepositoryTest {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(OpensearchDeletionRepositoryTest.class);
  private static final int PARTITION_ID = 1;
  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final OpenSearchAsyncClient client = mock(OpenSearchAsyncClient.class);
  private final OpensearchDeletionRepository repository =
      new OpensearchDeletionRepository(
          new DeleterConfiguration(),
          new RetentionConfiguration(),
          ProcessInstanceRetentionMode.PI_HIERARCHY,
          PARTITION_ID,
          new ListViewTemplate("", false),
          client,
          Runnable::run,
          new CamundaExporterMetrics(new SimpleMeterRegistry()),
          LOGGER);

  @ParameterizedTest
  @ValueSource(ints = {409, 429, 500, 503})
  void shouldReportTransientItemFailuresAsRetryable(final int status) throws IOException {
    // given
    mockBulkResponse(200, status);

    // when
    final var result = repository.deleteDocBatch(batchOf(2));

    // then
    assertThat(result)
        .failsWithin(TIMEOUT)
        .withThrowableThat()
        .havingRootCause()
        .isInstanceOf(IncompleteDocumentDeletionException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 403, 404})
  void shouldReportPermanentItemFailuresAsNonRetryable(final int status) throws IOException {
    // given - a permanent failure alongside a transient one must still fail the batch for good
    mockBulkResponse(200, 429, status);

    // when
    final var result = repository.deleteDocBatch(batchOf(3));

    // then
    assertThat(result)
        .failsWithin(TIMEOUT)
        .withThrowableThat()
        .havingRootCause()
        .isInstanceOf(IllegalStateException.class)
        .withMessageContaining("type: error-" + status)
        .withMessageContaining("reason: reason-" + status);
  }

  @Test
  void shouldDisallowPartialResultsWhenSearchingProcessInstances() throws IOException {
    // given
    when(client.search(any(SearchRequest.class), eq(ProcessInstanceForListViewEntity.class)))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("stop")));

    // when
    repository.getProcessInstancesNextBatch();

    // then - a failed shard must fail the search rather than look like "nothing left to delete"
    final var captor = ArgumentCaptor.forClass(SearchRequest.class);
    verify(client).search(captor.capture(), eq(ProcessInstanceForListViewEntity.class));
    assertThat(captor.getValue().allowPartialSearchResults()).isFalse();
  }

  private void mockBulkResponse(final int... statuses) throws IOException {
    final var items =
        Arrays.stream(statuses)
            .mapToObj(
                status ->
                    BulkResponseItem.of(
                        i -> {
                          i.id("id-" + status)
                              .operationType(OperationType.Delete)
                              .index("index")
                              .status(status);
                          return status == 200
                              ? i.result("deleted")
                              : i.error(
                                  ErrorCause.of(
                                      e -> e.type("error-" + status).reason("reason-" + status)));
                        }))
            .toList();
    when(client.bulk(any(BulkRequest.class)))
        .thenReturn(
            CompletableFuture.completedFuture(
                BulkResponse.of(b -> b.took(1L).errors(true).items(items))));
  }

  private static DocumentBatch<DocToDelete, SearchAfter> batchOf(final int size) {
    final List<DocToDelete> docs =
        IntStream.range(0, size)
            .mapToObj(i -> new DocToDelete("id-" + i, null, "index", 1L, 1L))
            .toList();
    return DocumentBatch.from(docs, null);
  }
}

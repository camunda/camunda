/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorCause;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import co.elastic.clients.elasticsearch.indices.DeleteIndexRequest;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.db.schema.OptimizeIndexNameService;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class OptimizeElasticsearchClientTest {

  @Mock(answer = Answers.RETURNS_DEEP_STUBS, strictness = Mock.Strictness.LENIENT)
  private ElasticsearchClient elasticsearchClient;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS, strictness = Mock.Strictness.LENIENT)
  private ElasticsearchIndicesClient elasticsearchIndicesClient;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS, strictness = Mock.Strictness.LENIENT)
  private Rest5Client restClient;

  @Mock private OptimizeIndexNameService indexNameService;
  @Mock private ObjectMapper objectMapper;

  private OptimizeElasticsearchClient underTest;

  @Test
  public void indexDeleteIsRetriedOnPendingSnapshot() throws IOException, InterruptedException {
    // given
    underTest =
        spy(
            new OptimizeElasticsearchClient(
                restClient, objectMapper, elasticsearchClient, indexNameService));
    underTest.setSnapshotInProgressRetryDelaySeconds(1);
    when(underTest.esWithTransportOptions()).thenReturn(elasticsearchClient);
    when(elasticsearchClient.indices()).thenReturn(elasticsearchIndicesClient);
    given(elasticsearchClient.indices().delete(any(DeleteIndexRequest.class)))
        .willAnswer(
            invocation -> {
              throw new ElasticsearchException(
                  "snapshot_in_progress_exception",
                  ErrorResponse.of(e -> e.error(ErrorCause.of(c -> c.reason("test"))).status(400)));
            });

    // when the delete operation is executed
    final ScheduledExecutorService deleteIndexTask = Executors.newSingleThreadScheduledExecutor();
    deleteIndexTask.execute(() -> underTest.deleteIndexByRawIndexNames("index1"));

    // and hit the client which failed
    // wait for the first delete attempt instead of racing a fixed Mockito timeout against the
    // executor thread, so the verification cannot miss the call under CI load
    await()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () ->
                verify(elasticsearchClient.indices(), atLeastOnce())
                    .delete(any(DeleteIndexRequest.class)));
    // then the delete operation is not completed
    assertThat(deleteIndexTask.isTerminated()).isFalse();

    // then it is retried and completes eventually
    given(elasticsearchClient.indices().delete(any(DeleteIndexRequest.class))).willReturn(null);

    verify(elasticsearchClient.indices(), timeout(2000).atLeast(2))
        .delete(any(DeleteIndexRequest.class));

    // then the delete operation is completed
    deleteIndexTask.shutdown();
    assertThat(deleteIndexTask.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  public void shouldNameWhyBulkItemsFailedWhenSkippingDocumentsAtNestedLimit() throws IOException {
    // given
    underTest =
        spy(
            new OptimizeElasticsearchClient(
                restClient, objectMapper, elasticsearchClient, indexNameService));
    when(underTest.esWithTransportOptions()).thenReturn(elasticsearchClient);
    final var blocked =
        BulkResponseItem.of(
            item ->
                item.operationType(OperationType.Update)
                    .index("optimize-process-instance-a_v8")
                    .id("1")
                    .status(403)
                    .error(
                        e ->
                            e.type("cluster_block_exception")
                                .reason("index [optimize-process-instance-a_v8] blocked")));
    when(elasticsearchClient.bulk(any(BulkRequest.class)))
        .thenReturn(BulkResponse.of(b -> b.errors(true).took(1L).items(blocked)));
    final var bulkRequest =
        BulkRequest.of(
            b ->
                b.operations(
                    o ->
                        o.update(
                            u ->
                                u.index("optimize-process-instance-a_v8")
                                    .id("1")
                                    .action(a -> a.doc(Map.of())))));

    // when / then
    assertThatThrownBy(() -> underTest.doBulkRequest(bulkRequest, "process instances", true))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("cluster_block_exception");
  }

  @Test
  public void shouldParseSearchResponseLargerThanParssonDefaultLimit() throws IOException {
    // given a response of ~17M characters, above the 15M default limit of the Parsson JSON provider
    underTest =
        new OptimizeElasticsearchClient(
            restClient, objectMapper, elasticsearchClient, indexNameService);
    final var payload = "x".repeat(100_000);
    final var hits = new StringBuilder();
    for (var i = 0; i < 170; i++) {
      hits.append(i > 0 ? "," : "")
          .append("{\"_index\":\"i\",\"_id\":\"")
          .append(i)
          .append("\",\"_score\":1.0,\"_source\":{\"payload\":\"")
          .append(payload)
          .append("\"}}");
    }
    final var body =
        "{\"took\":1,\"timed_out\":false,\"_shards\":{\"total\":1,\"successful\":1,\"skipped\":0,"
            + "\"failed\":0},\"hits\":{\"total\":{\"value\":170,\"relation\":\"eq\"},"
            + "\"max_score\":1.0,\"hits\":["
            + hits
            + "]}}";
    final Response ok = mock(Response.class, Answers.RETURNS_DEEP_STUBS);
    when(ok.getStatusCode()).thenReturn(200);
    when(ok.getEntity()).thenReturn(new StringEntity(body, ContentType.APPLICATION_JSON));
    when(restClient.performRequest(any())).thenReturn(ok);
    final var searchRequest = SearchRequest.of(r -> r.index("some-index"));

    // when
    final var response = underTest.search(searchRequest);

    // then
    assertThat(response.hits().hits()).hasSize(170);
  }

  @Test
  public void shouldThrowElasticsearchExceptionWhenSearchGetsClientErrorStatus()
      throws IOException {
    // given a 4xx answer, which Rest5Client returns as a regular response instead of throwing
    underTest =
        new OptimizeElasticsearchClient(
            restClient, objectMapper, elasticsearchClient, indexNameService);
    final Response notFound = mock(Response.class, Answers.RETURNS_DEEP_STUBS);
    when(notFound.getStatusCode()).thenReturn(404);
    when(notFound.getEntity())
        .thenReturn(
            new StringEntity(
                "{\"error\":{\"type\":\"index_not_found_exception\",\"reason\":\"no such index\"},"
                    + "\"status\":404}",
                ContentType.APPLICATION_JSON));
    when(restClient.performRequest(any())).thenReturn(notFound);
    final var searchRequest = SearchRequest.of(r -> r.index("missing-index"));

    // when / then
    assertThatThrownBy(() -> underTest.search(searchRequest))
        .isInstanceOfSatisfying(
            ElasticsearchException.class,
            e -> assertThat(e.error().type()).isEqualTo("index_not_found_exception"));
  }
}

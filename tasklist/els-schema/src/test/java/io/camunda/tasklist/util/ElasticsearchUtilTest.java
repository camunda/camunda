/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.tasklist.exceptions.PersistenceException;
import io.camunda.tasklist.exceptions.TasklistRuntimeException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.action.DocWriteRequest;
import org.elasticsearch.action.DocWriteRequest.OpType;
import org.elasticsearch.action.DocWriteResponse.Result;
import org.elasticsearch.action.admin.indices.refresh.RefreshRequest;
import org.elasticsearch.action.admin.indices.refresh.RefreshResponse;
import org.elasticsearch.action.bulk.BulkItemResponse;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.bulk.BulkResponse;
import org.elasticsearch.action.delete.DeleteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.ClearScrollRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.search.SearchScrollRequest;
import org.elasticsearch.action.support.WriteRequest.RefreshPolicy;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.action.update.UpdateResponse;
import org.elasticsearch.client.IndicesClient;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.index.shard.ShardId;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.SearchHits;
import org.elasticsearch.xcontent.XContentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ElasticsearchUtilTest {

  @Captor private ArgumentCaptor<BulkRequest> bulkRequestCaptor;

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void testProcessBulkRequestRequestNotDividedWhenSizeIsLessThanOrEqualToMaxSize(
      final boolean exactSize) throws Exception {
    // given
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final BulkResponse bulkResponse = mock(BulkResponse.class);
    when(bulkResponse.getItems()).thenReturn(new org.elasticsearch.action.bulk.BulkItemResponse[0]);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(bulkResponse);

    final BulkRequest bulkRequest = new BulkRequest();
    bulkRequest.add(
        new IndexRequest("test-index").id("1").source("{\"field\":\"value\"}", XContentType.JSON));

    final long maxBulkRequestSize =
        exactSize ? bulkRequest.estimatedSizeInBytes() : 1024 * 1024 * 90; // exact or 90 MB

    // when
    ElasticsearchUtil.processBulkRequest(
        esClient, bulkRequest, RefreshPolicy.NONE, maxBulkRequestSize);

    // then
    verify(esClient, times(1)).bulk(bulkRequestCaptor.capture(), eq(RequestOptions.DEFAULT));
    assertThat(bulkRequestCaptor.getAllValues()).hasSize(1);
    final BulkRequest capturedRequest = bulkRequestCaptor.getValue();
    assertThat(capturedRequest.requests()).hasSize(1);
  }

  @Test
  void testProcessBulkRequestRequestIsDividedWhenSizeIsGreaterThanMaxSize() throws Exception {
    // given
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final BulkResponse bulkResponse = mock(BulkResponse.class);
    when(bulkResponse.getItems()).thenReturn(new org.elasticsearch.action.bulk.BulkItemResponse[0]);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(bulkResponse);

    final BulkRequest bulkRequest = new BulkRequest();
    // Add multiple requests to exceed the max size
    for (int i = 0; i < 10; i++) {
      bulkRequest.add(
          new IndexRequest("test-index")
              .id(String.valueOf(i))
              .source("{\"field\":\"value" + i + "\"}", XContentType.JSON));
    }

    // Set max size to be small enough to force division
    final long maxBulkRequestSize = bulkRequest.estimatedSizeInBytes() / 3;

    // when
    ElasticsearchUtil.processBulkRequest(
        esClient, bulkRequest, RefreshPolicy.NONE, maxBulkRequestSize);

    // then - should be called multiple times (at least 2)
    verify(esClient, atLeast(2)).bulk(bulkRequestCaptor.capture(), eq(RequestOptions.DEFAULT));
    assertThat(bulkRequestCaptor.getAllValues()).hasSizeGreaterThanOrEqualTo(2);

    // Verify all requests were processed
    int totalRequestsProcessed = 0;
    for (final BulkRequest capturedRequest : bulkRequestCaptor.getAllValues()) {
      totalRequestsProcessed += capturedRequest.requests().size();
    }
    assertThat(totalRequestsProcessed).isEqualTo(10);
  }

  @Test
  void testProcessBulkRequestThrowsExceptionWhenSingleRequestExceedsMaxSize() throws Exception {
    // given
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);

    final BulkRequest bulkRequest = new BulkRequest();
    // Create a large document
    final StringBuilder largeContent = new StringBuilder("{\"field\":\"");
    for (int i = 0; i < 100000; i++) {
      largeContent.append("x");
    }
    largeContent.append("\"}");

    bulkRequest.add(
        new IndexRequest("test-index").id("1").source(largeContent.toString(), XContentType.JSON));

    // Set max size to be smaller than the single request
    final long maxBulkRequestSize = 1024; // 1 KB

    // when/then
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.processBulkRequest(
                    esClient, bulkRequest, RefreshPolicy.NONE, maxBulkRequestSize))
        .isInstanceOf(PersistenceException.class)
        .hasMessageContaining("greater than max allowed");
  }

  @Test
  void shouldClearScrollWhenProcessorThrowsInScrollWith() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final SearchResponse searchResponse = mock(SearchResponse.class);
    final SearchHit hit = mock(SearchHit.class);
    final SearchHits hits =
        new SearchHits(new SearchHit[] {hit}, new TotalHits(1, TotalHits.Relation.EQUAL_TO), 1.0f);
    when(searchResponse.getHits()).thenReturn(hits);
    when(searchResponse.getScrollId()).thenReturn("scroll-id-1");
    when(esClient.search(any(SearchRequest.class), any())).thenReturn(searchResponse);

    final SearchRequest request = new SearchRequest("some-alias");
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.scrollWith(
                    request,
                    esClient,
                    h -> {
                      throw new RuntimeException("processor failure");
                    },
                    null,
                    null))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("processor failure");

    final ArgumentCaptor<ClearScrollRequest> clearCaptor =
        ArgumentCaptor.forClass(ClearScrollRequest.class);
    verify(esClient).clearScroll(clearCaptor.capture(), any());
    assertThat(clearCaptor.getValue().getScrollIds()).containsExactly("scroll-id-1");
  }

  @Test
  void shouldClearScrollWhenScrollCallThrowsInScrollWith() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final SearchResponse searchResponse = mock(SearchResponse.class);
    final SearchHit hit = mock(SearchHit.class);
    final SearchHits hits =
        new SearchHits(new SearchHit[] {hit}, new TotalHits(1, TotalHits.Relation.EQUAL_TO), 1.0f);
    when(searchResponse.getHits()).thenReturn(hits);
    when(searchResponse.getScrollId()).thenReturn("scroll-id-2");
    when(esClient.search(any(SearchRequest.class), any())).thenReturn(searchResponse);
    when(esClient.scroll(any(SearchScrollRequest.class), any()))
        .thenThrow(new IOException("network boom"));

    final SearchRequest request = new SearchRequest("some-alias");
    assertThatThrownBy(() -> ElasticsearchUtil.scrollWith(request, esClient, h -> {}, null, null))
        .isInstanceOf(IOException.class)
        .hasMessage("network boom");

    final ArgumentCaptor<ClearScrollRequest> clearCaptor =
        ArgumentCaptor.forClass(ClearScrollRequest.class);
    verify(esClient).clearScroll(clearCaptor.capture(), any());
    assertThat(clearCaptor.getValue().getScrollIds()).containsExactly("scroll-id-2");
  }

  @Test
  void shouldThrowWhenRefreshMatchesNoIndices() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final IndicesClient indicesClient = mock(IndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    when(refreshResponse.getTotalShards()).thenReturn(0);
    when(esClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(refreshResponse);

    assertThatThrownBy(
            () -> ElasticsearchUtil.refreshIndicesFor(esClient, "zeebe-record*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class)
        .hasMessageContaining("zeebe-record*process-instance*");
  }

  @Test
  void shouldThrowWhenRefreshHasFailedShards() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final IndicesClient indicesClient = mock(IndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    when(refreshResponse.getTotalShards()).thenReturn(3);
    when(refreshResponse.getFailedShards()).thenReturn(1);
    when(esClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(refreshResponse);

    assertThatThrownBy(
            () -> ElasticsearchUtil.refreshIndicesFor(esClient, "my-zeebe*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class)
        .hasMessageContaining("my-zeebe*process-instance*");
  }

  @Test
  void shouldThrowWhenRefreshRequestFails() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final IndicesClient indicesClient = mock(IndicesClient.class);
    when(esClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class), eq(RequestOptions.DEFAULT)))
        .thenThrow(new IOException("cluster unreachable"));

    assertThatThrownBy(
            () -> ElasticsearchUtil.refreshIndicesFor(esClient, "my-zeebe*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class);
  }

  @Test
  void shouldNotThrowWhenRefreshMatchesHealthyIndices() throws Exception {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final IndicesClient indicesClient = mock(IndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    when(refreshResponse.getTotalShards()).thenReturn(3);
    when(refreshResponse.getFailedShards()).thenReturn(0);
    when(esClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(refreshResponse);

    assertThatCode(
            () -> ElasticsearchUtil.refreshIndicesFor(esClient, "my-zeebe*process-instance*"))
        .doesNotThrowAnyException();
  }

  @Test
  void testProcessBulkRequestHandlesIOException() throws Exception {
    // given
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenThrow(new IOException("Connection error"));

    final BulkRequest bulkRequest = new BulkRequest();
    bulkRequest.add(
        new IndexRequest("test-index").id("1").source("{\"field\":\"value\"}", XContentType.JSON));

    final long maxBulkRequestSize = 1024 * 1024 * 90; // 90 MB

    // when/then
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.processBulkRequest(
                    esClient, bulkRequest, RefreshPolicy.NONE, maxBulkRequestSize))
        .isInstanceOf(PersistenceException.class)
        .hasMessageContaining("Error when processing bulk request against Elasticsearch");
  }

  @Test
  void shouldSkipMissingDocumentOfRuntimeTaskIndex() throws Exception {
    // given a prefix that itself contains "-task-"
    final RestHighLevelClient esClient = givenBulkFailsWithDocumentMissing("acme-task-task-8.5.0_");

    // when / then
    assertThatCode(
            () ->
                ElasticsearchUtil.processBulkRequest(esClient, bulkUpdate("acme-task-task-8.5.0_")))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {"acme-task-task-variable-8.3.0_", "acme-task-task-8.5.0_2026-12-10"})
  void shouldFailOnMissingDocumentOfOtherIndex(final String index) throws Exception {
    // given
    final RestHighLevelClient esClient = givenBulkFailsWithDocumentMissing(index);

    // when / then
    assertThatThrownBy(() -> ElasticsearchUtil.processBulkRequest(esClient, bulkUpdate(index)))
        .isInstanceOf(PersistenceException.class);
  }

  @Test
  void shouldDeleteVariablesOfSkippedTask() throws Exception {
    // given task 1 was removed; its completion variable and one of task 12 were written
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    final var cause =
        new ElasticsearchException(
            "Elasticsearch exception [type=document_missing_exception, reason=[1]: document missing]");
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(
            new BulkResponse(
                new BulkItemResponse[] {
                  BulkItemResponse.failure(
                      0,
                      OpType.UPDATE,
                      new BulkItemResponse.Failure(
                          "acme-task-task-8.5.0_", "_doc", "1", cause, RestStatus.NOT_FOUND)),
                  variableWritten(1, "1-a"),
                  variableWritten(2, "12-a")
                },
                1))
        .thenReturn(new BulkResponse(new BulkItemResponse[0], 1));

    // when
    ElasticsearchUtil.processBulkRequest(
        esClient,
        bulkUpdate("acme-task-task-8.5.0_").add(variableUpsert("1-a")).add(variableUpsert("12-a")));

    // then
    final ArgumentCaptor<BulkRequest> requests = ArgumentCaptor.forClass(BulkRequest.class);
    verify(esClient, times(2)).bulk(requests.capture(), eq(RequestOptions.DEFAULT));
    assertThat(requests.getAllValues().get(1).requests())
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request).isInstanceOf(DeleteRequest.class);
              assertThat(request.index()).isEqualTo("acme-task-task-variable-8.3.0_");
              assertThat(request.id()).isEqualTo("1-a");
            });
  }

  @Test
  void shouldKeepVariablesOfTaskRestoredLaterInBulk() throws Exception {
    // given task 1 is missing for ASSIGNED, then MIGRATED restores it and COMPLETED writes a
    // variable
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenAnswer(invocation -> respondAsIfTaskMissing(invocation.getArgument(0)));

    // when
    ElasticsearchUtil.processBulkRequest(esClient, assignMigrateComplete());

    // then
    verify(esClient, times(1)).bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT));
  }

  @Test
  void shouldKeepVariablesOfTaskRestoredInLaterSplitRequest() throws Exception {
    // given the same records, each sent in its own request because of the size limit
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenAnswer(invocation -> respondAsIfTaskMissing(invocation.getArgument(0)));
    final BulkRequest bulkRequest = assignMigrateComplete();
    final long maxBulkRequestSize =
        bulkRequest.requests().stream().mapToLong(DocWriteRequest::ramBytesUsed).max().orElseThrow()
            + 1;

    // when
    ElasticsearchUtil.processBulkRequest(
        esClient, bulkRequest, RefreshPolicy.NONE, maxBulkRequestSize);

    // then
    final ArgumentCaptor<BulkRequest> requests = ArgumentCaptor.forClass(BulkRequest.class);
    verify(esClient, times(3)).bulk(requests.capture(), eq(RequestOptions.DEFAULT));
    assertThat(requests.getAllValues())
        .flatMap(BulkRequest::requests)
        .noneMatch(DeleteRequest.class::isInstance);
  }

  // similar-sized requests, so a size limit just above the largest fits only one per request
  private static BulkRequest assignMigrateComplete() {
    final Map<String, Object> padded = Map.of("name", "x".repeat(1000));
    return new BulkRequest()
        .add(new UpdateRequest("acme-task-task-8.5.0_", "1").doc(padded))
        .add(new UpdateRequest("acme-task-task-8.5.0_", "1").doc(padded).upsert(padded))
        .add(new UpdateRequest("acme-task-task-variable-8.3.0_", "1-a").doc(padded).upsert(padded));
  }

  // a plain update of the runtime task fails as missing, every other write succeeds
  private static BulkResponse respondAsIfTaskMissing(final BulkRequest bulkRequest) {
    final List<DocWriteRequest<?>> requests = bulkRequest.requests();
    final BulkItemResponse[] items = new BulkItemResponse[requests.size()];
    for (int i = 0; i < requests.size(); i++) {
      final DocWriteRequest<?> request = requests.get(i);
      if (request instanceof final UpdateRequest update
          && update.upsertRequest() == null
          && request.index().equals("acme-task-task-8.5.0_")) {
        final var cause =
            new ElasticsearchException(
                "Elasticsearch exception [type=document_missing_exception, reason=[1]: document missing]");
        items[i] =
            BulkItemResponse.failure(
                i,
                OpType.UPDATE,
                new BulkItemResponse.Failure(
                    request.index(), "_doc", request.id(), cause, RestStatus.NOT_FOUND));
      } else {
        items[i] =
            BulkItemResponse.success(
                i,
                OpType.UPDATE,
                new UpdateResponse(
                    new ShardId(request.index(), "uuid", 0),
                    "_doc",
                    request.id(),
                    1,
                    1,
                    1,
                    Result.UPDATED));
      }
    }
    return new BulkResponse(items, 1);
  }

  private static BulkItemResponse variableWritten(final int itemId, final String id) {
    return BulkItemResponse.success(
        itemId,
        OpType.UPDATE,
        new UpdateResponse(
            new ShardId("acme-task-task-variable-8.3.0_", "uuid", 0),
            "_doc",
            id,
            1,
            1,
            1,
            Result.CREATED));
  }

  private static UpdateRequest variableUpsert(final String id) {
    return new UpdateRequest("acme-task-task-variable-8.3.0_", id)
        .doc(Map.of("value", "true"))
        .upsert(Map.of("value", "true"));
  }

  private static BulkRequest bulkUpdate(final String index) {
    return new BulkRequest().add(new UpdateRequest(index, "1").doc(Map.of("state", "COMPLETED")));
  }

  private static RestHighLevelClient givenBulkFailsWithDocumentMissing(final String index)
      throws IOException {
    final RestHighLevelClient esClient = mock(RestHighLevelClient.class);
    // shaped like a parsed server response, which carries the error type in the message
    final var cause =
        new ElasticsearchException(
            "Elasticsearch exception [type=document_missing_exception, reason=[1]: document missing]");
    final var failure =
        new BulkItemResponse.Failure(index, "_doc", "1", cause, RestStatus.NOT_FOUND);
    when(esClient.bulk(any(BulkRequest.class), eq(RequestOptions.DEFAULT)))
        .thenReturn(
            new BulkResponse(
                new BulkItemResponse[] {BulkItemResponse.failure(0, OpType.UPDATE, failure)}, 1));
    return esClient;
  }
}

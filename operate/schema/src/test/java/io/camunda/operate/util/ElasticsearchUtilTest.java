/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.operate.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.operate.exceptions.PersistenceException;
import io.camunda.operate.schema.templates.TemplateDescriptor;
import io.camunda.operate.util.ElasticsearchUtil.QueryType;
import java.io.IOException;
import java.util.Map;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.action.DocWriteRequest.OpType;
import org.elasticsearch.action.bulk.BulkItemResponse;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.bulk.BulkResponse;
import org.elasticsearch.action.get.GetRequest;
import org.elasticsearch.action.get.GetResponse;
import org.elasticsearch.action.search.ClearScrollRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.search.SearchScrollRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.SearchHits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ElasticsearchUtilTest {
  private static final String INDEX_NAME = "list-view-index";
  private static final String ALIAS_NAME = "list-view-alias";
  private static final String DOC_ID = "123";

  @Mock private TemplateDescriptor templateDescr;
  @Mock private RestHighLevelClient esClient;

  @Mock private GetResponse getResponse;
  @Captor private ArgumentCaptor<GetRequest> getRequestCaptor;
  @Mock private SearchResponse searchResponse;
  @Mock private SearchHit searchHit;
  @Captor private ArgumentCaptor<SearchRequest> searchRequestCaptor;

  @BeforeEach
  void setup() throws IOException {
    lenient().when(templateDescr.getFullQualifiedName()).thenReturn(INDEX_NAME);
    lenient().when(templateDescr.getAlias()).thenReturn(ALIAS_NAME);
    lenient().when(esClient.get(any(), any())).thenReturn(getResponse);
  }

  @Test
  void shouldReturnSourceWhenCallingGetByIdAndGetResultExists() throws IOException {
    when(getResponse.isExists()).thenReturn(true);
    when(getResponse.getSourceAsMap()).thenReturn(Map.of("treePath", "/a/b/c"));

    assertThat(
            ElasticsearchUtil.getByIdOrSearchArchives(
                esClient, templateDescr, DOC_ID, QueryType.ONLY_RUNTIME, "treePath"))
        .isEqualTo(Map.of("treePath", "/a/b/c"));

    verifyGetRequest();
    verifyNoMoreInteractions(esClient);
  }

  @Test
  void shouldUseCorrectRoutingWhenCallingGetById() throws IOException {
    assertThat(
            ElasticsearchUtil.getByIdOrSearchArchives(
                esClient, templateDescr, DOC_ID, "routing", QueryType.ONLY_RUNTIME, "treePath"))
        .isNull();

    verifyGetRequest("routing");
    verifyNoMoreInteractions(esClient);
  }

  @Test
  void shouldReturnNullWhenCallingGetByIdAndGetResultDoesNotExists() throws IOException {
    assertThat(
            ElasticsearchUtil.getByIdOrSearchArchives(
                esClient, templateDescr, DOC_ID, QueryType.ONLY_RUNTIME, "treePath"))
        .isNull();

    verifyGetRequest();
    verifyNoMoreInteractions(esClient);
  }

  @Test
  void shouldFallbackOnSearchWhenCallingGetByIdAndGetRequestFindsNothingAndReadingArchive()
      throws IOException {

    givenSearchReturns(searchHit);
    when(searchHit.getSourceAsMap()).thenReturn(Map.of("treePath", "/search/a/b/c"));

    assertThat(
            ElasticsearchUtil.getByIdOrSearchArchives(
                esClient, templateDescr, DOC_ID, QueryType.ALL, "treePath"))
        .isEqualTo(Map.of("treePath", "/search/a/b/c"));

    verifyGetRequest();
    verifySearchRequest();
  }

  @Test
  void shouldReturnNullWhenCallingGetByIdAndSearchFallbackAlsoReturnsNothing() throws IOException {
    givenSearchReturns();

    assertThat(
            ElasticsearchUtil.getByIdOrSearchArchives(
                esClient, templateDescr, DOC_ID, QueryType.ALL, "treePath"))
        .isNull();

    verifyGetRequest();
    verifySearchRequest();
  }

  private void verifyGetRequest() throws IOException {
    verifyGetRequest(DOC_ID);
  }

  private void verifyGetRequest(final String routing) throws IOException {
    verify(esClient).get(getRequestCaptor.capture(), any());

    final GetRequest getRequest = getRequestCaptor.getValue();
    assertThat(getRequest.index()).isEqualTo(INDEX_NAME);
    assertThat(getRequest.id()).isEqualTo(DOC_ID);
    assertThat(getRequest.routing()).isEqualTo(routing);
  }

  private void verifySearchRequest() throws IOException {
    verify(esClient).search(searchRequestCaptor.capture(), any());

    final SearchRequest searchRequest = searchRequestCaptor.getValue();
    assertThat(searchRequest.indices()).isEqualTo(new String[] {ALIAS_NAME});
    assertThat(searchRequest.source().toString())
        .isEqualTo(
            """
            {"query":{"ids":{"values":["123"],"boost":1.0}},"_source":{"includes":["treePath"],"excludes":[]}}""");
  }

  @Test
  void shouldClearScrollWhenProcessorThrowsInScrollWith() throws IOException {
    final SearchHits nonEmptyHits =
        new SearchHits(
            new SearchHit[] {searchHit}, new TotalHits(1, TotalHits.Relation.EQUAL_TO), 1.0f);
    when(searchResponse.getHits()).thenReturn(nonEmptyHits);
    when(searchResponse.getScrollId()).thenReturn("scroll-id-1");
    when(esClient.search(any(SearchRequest.class), any())).thenReturn(searchResponse);

    final SearchRequest request = new SearchRequest(ALIAS_NAME);
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.scrollWith(
                    request,
                    esClient,
                    hits -> {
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
  void shouldClearScrollWhenScrollCallThrowsInScroll() throws IOException {
    final SearchHits nonEmptyHits =
        new SearchHits(
            new SearchHit[] {searchHit}, new TotalHits(1, TotalHits.Relation.EQUAL_TO), 1.0f);
    when(searchResponse.getHits()).thenReturn(nonEmptyHits);
    when(searchResponse.getScrollId()).thenReturn("scroll-id-2");
    when(searchHit.getSourceAsString()).thenReturn("{}");
    when(esClient.search(any(SearchRequest.class), any())).thenReturn(searchResponse);
    when(esClient.scroll(any(SearchScrollRequest.class), any()))
        .thenThrow(new IOException("network boom"));

    final SearchRequest request = new SearchRequest(ALIAS_NAME);
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.scroll(
                    request, Object.class, new ObjectMapper(), esClient, null, null))
        .isInstanceOf(IOException.class)
        .hasMessage("network boom");

    final ArgumentCaptor<ClearScrollRequest> clearCaptor =
        ArgumentCaptor.forClass(ClearScrollRequest.class);
    verify(esClient).clearScroll(clearCaptor.capture(), any());
    assertThat(clearCaptor.getValue().getScrollIds()).containsExactly("scroll-id-2");
  }

  @Test
  void shouldIgnoreMissingProcessDocument() throws IOException {
    // given
    givenBulkFailsWithDocumentMissing("acme-process-process-8.3.0_");

    // when / then
    assertThatCode(
            () ->
                ElasticsearchUtil.processBulkRequest(
                    esClient, bulkUpdate("acme-process-process-8.3.0_"), Long.MAX_VALUE))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldFailOnMissingDocumentOfOtherIndexWhenPrefixContainsProcess() throws IOException {
    // given
    givenBulkFailsWithDocumentMissing("acme-process-list-view-8.3.0_");

    // when / then
    assertThatThrownBy(
            () ->
                ElasticsearchUtil.processBulkRequest(
                    esClient, bulkUpdate("acme-process-list-view-8.3.0_"), Long.MAX_VALUE))
        .isInstanceOf(PersistenceException.class);
  }

  private BulkRequest bulkUpdate(final String index) {
    return new BulkRequest().add(new UpdateRequest(index, DOC_ID).doc(Map.of("state", "DRAINING")));
  }

  private void givenBulkFailsWithDocumentMissing(final String index) throws IOException {
    // shaped like a parsed server response, which carries the error type in the message
    final var cause =
        new ElasticsearchException(
            "Elasticsearch exception [type=document_missing_exception, reason=[123]: document missing]");
    final var failure =
        new BulkItemResponse.Failure(index, "_doc", DOC_ID, cause, RestStatus.NOT_FOUND);
    when(esClient.bulk(any(BulkRequest.class), any()))
        .thenReturn(
            new BulkResponse(
                new BulkItemResponse[] {BulkItemResponse.failure(0, OpType.UPDATE, failure)}, 1));
  }

  private void givenSearchReturns(final SearchHit... hits) throws IOException {
    when(esClient.search(any(), any())).thenReturn(searchResponse);
    when(searchResponse.getHits())
        .thenReturn(
            new SearchHits(hits, new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), 1.0f));
  }
}

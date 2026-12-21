/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.es.transformers.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatExceptionOfType;

import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.WriteResponseBase;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import co.elastic.clients.elasticsearch.core.IndexResponse;
import io.camunda.search.clients.core.SearchIndexRequest;
import io.camunda.search.clients.core.SearchWriteResponse;
import io.camunda.search.clients.transformers.SearchTransfomer;
import io.camunda.search.es.transformers.ElasticsearchTransformers;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

public class SearchIndexRequestTransformerTest {

  private final ElasticsearchTransformers transformers = new ElasticsearchTransformers();
  private SearchTransfomer<SearchIndexRequest<TestDocument>, IndexRequest<TestDocument>>
      requestTransformer;
  private SearchTransfomer<WriteResponseBase, SearchWriteResponse> responseTransformer;

  @BeforeEach
  public void before() throws IOException {
    requestTransformer = transformers.getTransformer(SearchIndexRequest.class);
    responseTransformer = transformers.getTransformer(SearchWriteResponse.class);
  }

  @Test
  public void shouldCreateIndexRequest() {
    // given
    final var doc = new TestDocument("test");
    final SearchIndexRequest<TestDocument> searchIndexRequest =
        SearchIndexRequest.<TestDocument>of(
            b -> b.id("foo").index("bar").routing("foobar").document(doc));

    // when
    final var result = requestTransformer.apply(searchIndexRequest);

    // then
    assertThat(result).isNotNull();
    assertThat(result.id()).isEqualTo("foo");
    assertThat(result.index()).isEqualTo("bar");
    assertThat(result.routing()).singleElement().isEqualTo("foobar");
    assertThat(result.document()).isEqualTo(doc);
  }

  @ParameterizedTest
  @NullAndEmptySource
  public void shouldNotSendRoutingWhenNoneIsGiven(final String routing) {
    // given
    final SearchIndexRequest<TestDocument> searchIndexRequest =
        SearchIndexRequest.<TestDocument>of(
            b -> b.id("foo").index("bar").routing(routing).document(new TestDocument("test")));

    // when
    final var result = requestTransformer.apply(searchIndexRequest);

    // then
    assertThat(result.routing()).isEmpty();
  }

  @Test
  public void shouldCreateIndexResponse() {
    // given
    final IndexResponse indexResponse =
        IndexResponse.of(
            b ->
                b.id("foo")
                    .index("bar")
                    .result(Result.Created)
                    .primaryTerm(1L)
                    .seqNo(1L)
                    .version(1L)
                    .shards(s -> s.total(1).successful(1).failed(0)));

    // when
    final var result = responseTransformer.apply(indexResponse);

    // then
    assertThat(result).isNotNull();
    assertThat(result.id()).isEqualTo("foo");
    assertThat(result.index()).isEqualTo("bar");
    assertThat(result.result()).isEqualTo(SearchWriteResponse.Result.CREATED);
  }

  @Test
  public void shouldFailToBuildIndexRequestWhenIndexNotPresent() {
    assertThatExceptionOfType(NullPointerException.class)
        .isThrownBy(
            () -> SearchIndexRequest.<TestDocument>of(b -> b.document(new TestDocument("test"))));
  }

  @Test
  public void shouldFailToBuildIndexRequestWhenDocumentNotPresent() {
    assertThatExceptionOfType(NullPointerException.class)
        .isThrownBy(() -> SearchIndexRequest.<TestDocument>of(b -> b.index("bar")));
  }

  record TestDocument(String id) {}
}

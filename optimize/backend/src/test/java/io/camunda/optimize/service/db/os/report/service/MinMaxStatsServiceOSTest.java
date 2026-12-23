/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.report.MinMaxStatDto;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch._types.Script;
import org.opensearch.client.opensearch._types.aggregations.Aggregate;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;

class MinMaxStatsServiceOSTest {

  private static final String[] INDICES = {"some-index"};
  private static final Query MATCH_ALL = Query.of(q -> q.matchAll(m -> m));
  // OpenSearch returns stats aggregations without min/max when nothing matched
  private static final Aggregate EMPTY_STATS = Aggregate.of(a -> a.stats(s -> s.count(0).sum(0.0)));

  private final OptimizeOpenSearchClient osClient = mock(OptimizeOpenSearchClient.class);
  private final MinMaxStatsServiceOS underTest = new MinMaxStatsServiceOS(osClient);

  @BeforeEach
  void setUp() {
    when(osClient.applyIndexPrefixes(any(String[].class))).thenReturn(List.of(INDICES));
  }

  @Test
  void shouldReturnEmptyStatsForScriptedFieldWhenNoDocumentMatches() throws IOException {
    // given
    returnStats(EMPTY_STATS, EMPTY_STATS);
    final Script script = Script.of(s -> s.inline(i -> i.source("1")));

    // when
    final MinMaxStatDto result = underTest.getScriptedMinMaxStats(MATCH_ALL, INDICES, null, script);

    // then
    assertThat(result.isEmpty()).isTrue();
  }

  @Test
  void shouldReturnEmptyStatsForSingleFieldWhenNoDocumentMatches() throws IOException {
    // given
    returnStats(EMPTY_STATS, EMPTY_STATS);

    // when
    final MinMaxStatDto result =
        underTest.getSingleFieldMinMaxStats(MATCH_ALL, INDICES, "someField", null, null);

    // then
    assertThat(result.isEmpty()).isTrue();
  }

  @Test
  void shouldUseNonEmptyFieldStatsWhenOnlyOneOfTwoFieldsHasData() throws IOException {
    // given
    returnStats(
        Aggregate.of(a -> a.stats(s -> s.count(2).min(5.0).max(10.0).avg(7.5).sum(15.0))),
        EMPTY_STATS);

    // when
    final MinMaxStatDto result =
        underTest.getSingleFieldMinMaxStats(MATCH_ALL, INDICES, "someField", null, null);

    // then
    assertThat(result.getMin()).isEqualTo(5.0);
    assertThat(result.getMax()).isEqualTo(10.0);
  }

  @SuppressWarnings("unchecked")
  private void returnStats(final Aggregate firstField, final Aggregate secondField)
      throws IOException {
    final SearchResponse<Object> response = mock(SearchResponse.class);
    when(response.aggregations())
        .thenReturn(Map.of("statsAggField1", firstField, "statsAggField2", secondField));
    when(osClient.searchUnsafe(any(SearchRequest.class), eq(Object.class))).thenReturn(response);
  }
}

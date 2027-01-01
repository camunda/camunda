/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReaderFields;
import io.camunda.optimize.service.db.schema.OptimizeIndexNameService;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class AgentRunEnrichmentReaderESTest {

  private final OptimizeElasticsearchClient esClient = mock(OptimizeElasticsearchClient.class);
  private AgentRunEnrichmentReaderES reader;

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(
        esClient, "indexNameService", new OptimizeIndexNameService("optimize"));
    reader = new AgentRunEnrichmentReaderES(esClient);
  }

  @Test
  void shouldNotAcceptPartialResultsForThePendingRuns() throws IOException {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(false);
    when(esClient.search(any(SearchRequest.class), eq(AgentRunDto.class))).thenReturn(response);

    // when
    reader.getPendingRuns(null, 10);

    // then
    assertThat(searchRequest(AgentRunDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingThePendingRunsTimesOut() throws IOException {
    // given a timed-out search, whose short page would end the scan as if it read every run
    final SearchResponse<AgentRunDto> response = searchResponse(true);
    when(esClient.search(any(SearchRequest.class), eq(AgentRunDto.class))).thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getPendingRuns(null, 10))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  void shouldNotAcceptPartialResultsForTheRunsOfProcessInstances() throws IOException {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(false);
    when(esClient.search(any(SearchRequest.class), eq(AgentRunDto.class))).thenReturn(response);

    // when
    reader.getRunsOfProcessInstances(Set.of("500"));

    // then
    assertThat(searchRequest(AgentRunDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingTheRunsOfProcessInstancesTimesOut() throws IOException {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(true);
    when(esClient.search(any(SearchRequest.class), eq(AgentRunDto.class))).thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getRunsOfProcessInstances(Set.of("500")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  void shouldNotAcceptPartialResultsForTheTopLevelProcessInstances() throws IOException {
    // given
    final SearchResponse<ProcessInstanceDto> response = searchResponse(false);
    when(esClient.search(any(SearchRequest.class), eq(ProcessInstanceDto.class)))
        .thenReturn(response);

    // when
    reader.getProcessDefinitionKeys(Set.of("100"));

    // then
    assertThat(searchRequest(ProcessInstanceDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingTheTopLevelProcessInstancesTimesOut() throws IOException {
    // given
    final SearchResponse<ProcessInstanceDto> response = searchResponse(true);
    when(esClient.search(any(SearchRequest.class), eq(ProcessInstanceDto.class)))
        .thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getProcessDefinitionKeys(Set.of("100")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  void shouldReadTheTimestampsTheEnrichmentUses() throws IOException {
    // given
    final MgetResponse<ProcessInstanceDto> response = mgetResponse(List.of());
    when(esClient.mget(any(MgetRequest.class), eq(ProcessInstanceDto.class))).thenReturn(response);

    // when
    reader.getProcessInstances(Map.of("500", "orderSupport"));

    // then
    final ArgumentCaptor<MgetRequest> request = ArgumentCaptor.forClass(MgetRequest.class);
    verify(esClient).mget(request.capture(), eq(ProcessInstanceDto.class));
    assertThat(request.getValue().docs().get(0).source().filter().includes())
        .containsAll(AgentRunEnrichmentReaderFields.PROCESS_INSTANCE_FIELDS)
        .contains(
            "flowNodeInstances.startDate",
            "flowNodeInstances.endDate",
            "incidents.id",
            "incidents.endTime");
  }

  @Test
  void shouldTreatAProcessWithoutIndexAsNotStoredYet() throws IOException {
    // given
    final MgetResponse<ProcessInstanceDto> response =
        mgetResponse(List.of(failedItem(AgentRunEnrichmentReaderFields.INDEX_NOT_FOUND)));
    when(esClient.mget(any(MgetRequest.class), eq(ProcessInstanceDto.class))).thenReturn(response);

    // when / then
    assertThat(reader.getProcessInstances(Map.of("500", "orderSupport"))).isEmpty();
  }

  @Test
  void shouldFailOnAnyOtherFailedProcessInstanceRead() throws IOException {
    // given an unavailable shard, which must not look like a missing process instance
    final MgetResponse<ProcessInstanceDto> response =
        mgetResponse(List.of(failedItem("no_shard_available_action_exception")));
    when(esClient.mget(any(MgetRequest.class), eq(ProcessInstanceDto.class))).thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getProcessInstances(Map.of("500", "orderSupport")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("Could not read process instance [500]");
  }

  private <T> SearchRequest searchRequest(final Class<T> type) throws IOException {
    final ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
    verify(esClient).search(request.capture(), eq(type));
    return request.getValue();
  }

  @SuppressWarnings("unchecked")
  private static <T> SearchResponse<T> searchResponse(final boolean timedOut) {
    final SearchResponse<T> response = mock(SearchResponse.class, RETURNS_DEEP_STUBS);
    when(response.timedOut()).thenReturn(timedOut);
    when(response.hits().hits()).thenReturn(List.of());
    return response;
  }

  @SuppressWarnings("unchecked")
  private static MgetResponse<ProcessInstanceDto> mgetResponse(
      final List<MultiGetResponseItem<ProcessInstanceDto>> items) {
    final MgetResponse<ProcessInstanceDto> response = mock(MgetResponse.class);
    when(response.docs()).thenReturn(items);
    return response;
  }

  @SuppressWarnings("unchecked")
  private static MultiGetResponseItem<ProcessInstanceDto> failedItem(final String errorType) {
    final MultiGetResponseItem<ProcessInstanceDto> item =
        mock(MultiGetResponseItem.class, RETURNS_DEEP_STUBS);
    when(item.isFailure()).thenReturn(true);
    when(item.failure().id()).thenReturn("500");
    when(item.failure().error().type()).thenReturn(errorType);
    when(item.failure().error().reason()).thenReturn("failed");
    return item;
  }
}

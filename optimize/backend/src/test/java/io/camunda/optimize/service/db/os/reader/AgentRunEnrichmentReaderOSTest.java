/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReaderFields;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.core.MgetResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.mget.MultiGetOperation;
import org.opensearch.client.opensearch.core.mget.MultiGetResponseItem;

class AgentRunEnrichmentReaderOSTest {

  private final OptimizeOpenSearchClient osClient = mock(OptimizeOpenSearchClient.class);
  private AgentRunEnrichmentReaderOS reader;

  @BeforeEach
  void setUp() {
    when(osClient.applyIndexPrefixes(any(String[].class)))
        .thenReturn(List.of("optimize-process-instance-orderSupport"));
    reader = new AgentRunEnrichmentReaderOS(osClient);
  }

  @Test
  void shouldNotAcceptPartialResultsForThePendingRuns() {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(false);
    when(osClient.search(any(SearchRequest.Builder.class), eq(AgentRunDto.class), anyString()))
        .thenReturn(response);

    // when
    reader.getPendingRuns(null, 10);

    // then
    assertThat(searchRequest(AgentRunDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingThePendingRunsTimesOut() {
    // given a timed-out search, whose short page would end the scan as if it read every run
    final SearchResponse<AgentRunDto> response = searchResponse(true);
    when(osClient.search(any(SearchRequest.Builder.class), eq(AgentRunDto.class), anyString()))
        .thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getPendingRuns(null, 10))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  void shouldNotAcceptPartialResultsForTheRunsOfProcessInstances() {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(false);
    when(osClient.search(any(SearchRequest.Builder.class), eq(AgentRunDto.class), anyString()))
        .thenReturn(response);

    // when
    reader.getRunsOfProcessInstances(Set.of("500"));

    // then
    assertThat(searchRequest(AgentRunDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingTheRunsOfProcessInstancesTimesOut() {
    // given
    final SearchResponse<AgentRunDto> response = searchResponse(true);
    when(osClient.search(any(SearchRequest.Builder.class), eq(AgentRunDto.class), anyString()))
        .thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getRunsOfProcessInstances(Set.of("500")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  void shouldNotAcceptPartialResultsForTheTopLevelProcessInstances() {
    // given
    final SearchResponse<ProcessInstanceDto> response = searchResponse(false);
    when(osClient.search(
            any(SearchRequest.Builder.class), eq(ProcessInstanceDto.class), anyString()))
        .thenReturn(response);

    // when
    reader.getProcessDefinitionKeys(Set.of("100"));

    // then
    assertThat(searchRequest(ProcessInstanceDto.class).allowPartialSearchResults()).isFalse();
  }

  @Test
  void shouldFailWhenReadingTheTopLevelProcessInstancesTimesOut() {
    // given
    final SearchResponse<ProcessInstanceDto> response = searchResponse(true);
    when(osClient.search(
            any(SearchRequest.Builder.class), eq(ProcessInstanceDto.class), anyString()))
        .thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getProcessDefinitionKeys(Set.of("100")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out");
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldReadTheTimestampsTheEnrichmentUses() {
    // given
    final MgetResponse<ProcessInstanceDto> response = mgetResponse(List.of());
    when(osClient.mget(eq(ProcessInstanceDto.class), anyString(), anyList())).thenReturn(response);

    // when
    reader.getProcessInstances(Map.of("500", "orderSupport"));

    // then
    final ArgumentCaptor<List<MultiGetOperation>> operations = ArgumentCaptor.forClass(List.class);
    verify(osClient).mget(eq(ProcessInstanceDto.class), anyString(), operations.capture());
    assertThat(operations.getValue().get(0).source().filter().includes())
        .containsAll(AgentRunEnrichmentReaderFields.PROCESS_INSTANCE_FIELDS)
        .contains(
            "flowNodeInstances.startDate",
            "flowNodeInstances.endDate",
            "incidents.id",
            "incidents.endTime");
  }

  @Test
  void shouldTreatAProcessWithoutIndexAsNotStoredYet() {
    // given
    final MgetResponse<ProcessInstanceDto> response =
        mgetResponse(List.of(failedItem(AgentRunEnrichmentReaderFields.INDEX_NOT_FOUND)));
    when(osClient.mget(eq(ProcessInstanceDto.class), anyString(), anyList())).thenReturn(response);

    // when / then
    assertThat(reader.getProcessInstances(Map.of("500", "orderSupport"))).isEmpty();
  }

  @Test
  void shouldFailOnAnyOtherFailedProcessInstanceRead() {
    // given an unavailable shard, which must not look like a missing process instance
    final MgetResponse<ProcessInstanceDto> response =
        mgetResponse(List.of(failedItem("no_shard_available_action_exception")));
    when(osClient.mget(eq(ProcessInstanceDto.class), anyString(), anyList())).thenReturn(response);

    // when / then
    assertThatThrownBy(() -> reader.getProcessInstances(Map.of("500", "orderSupport")))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("Could not read process instance [500]");
  }

  private <T> SearchRequest searchRequest(final Class<T> type) {
    final ArgumentCaptor<SearchRequest.Builder> request =
        ArgumentCaptor.forClass(SearchRequest.Builder.class);
    verify(osClient).search(request.capture(), eq(type), anyString());
    return request.getValue().build();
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

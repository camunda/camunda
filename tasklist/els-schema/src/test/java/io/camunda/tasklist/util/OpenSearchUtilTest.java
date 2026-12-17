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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.tasklist.entities.UserEntity;
import io.camunda.tasklist.exceptions.PersistenceException;
import io.camunda.tasklist.exceptions.TasklistRuntimeException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch._types.ShardFailure;
import org.opensearch.client.opensearch._types.ShardStatistics;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.ClearScrollRequest;
import org.opensearch.client.opensearch.core.ScrollRequest;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.OperationType;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.opensearch.core.search.HitsMetadata;
import org.opensearch.client.opensearch.indices.OpenSearchIndicesClient;
import org.opensearch.client.opensearch.indices.RefreshRequest;
import org.opensearch.client.opensearch.indices.RefreshResponse;

class OpenSearchUtilTest {

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void shouldClearScrollWhenScrollCallThrowsInScroll() throws Exception {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final SearchResponse<UserEntity> searchResponse = mock(SearchResponse.class);
    final HitsMetadata<UserEntity> hitsMetadata = mock(HitsMetadata.class);
    final Hit<UserEntity> hit = mock(Hit.class);
    when(hit.source()).thenReturn(new UserEntity());
    when(hitsMetadata.hits()).thenReturn(List.of(hit));
    when(searchResponse.hits()).thenReturn(hitsMetadata);
    when(searchResponse.scrollId()).thenReturn("scroll-id-os");
    when(osClient.search(any(SearchRequest.class), any(Class.class))).thenReturn(searchResponse);
    when(osClient.scroll(any(ScrollRequest.class), any(Class.class)))
        .thenThrow(new IOException("network boom"));

    final SearchRequest.Builder request = new SearchRequest.Builder().index("some-alias");
    assertThatThrownBy(() -> OpenSearchUtil.scroll(request, UserEntity.class, osClient))
        .isInstanceOf(IOException.class)
        .hasMessage("network boom");

    final ArgumentCaptor<ClearScrollRequest> clearCaptor =
        ArgumentCaptor.forClass(ClearScrollRequest.class);
    verify(osClient).clearScroll(clearCaptor.capture());
    assertThat(clearCaptor.getValue().scrollId()).contains("scroll-id-os");
  }

  @Test
  void shouldThrowWhenRefreshMatchesNoIndices() throws Exception {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final OpenSearchIndicesClient indicesClient = mock(OpenSearchIndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    final ShardStatistics shards = mock(ShardStatistics.class);
    when(shards.total()).thenReturn(0);
    when(refreshResponse.shards()).thenReturn(shards);
    when(osClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class))).thenReturn(refreshResponse);

    assertThatThrownBy(
            () -> OpenSearchUtil.refreshIndicesFor(osClient, "zeebe-record*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class)
        .hasMessageContaining("zeebe-record*process-instance*");
  }

  @Test
  void shouldThrowWhenRefreshHasShardFailures() throws Exception {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final OpenSearchIndicesClient indicesClient = mock(OpenSearchIndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    final ShardStatistics shards = mock(ShardStatistics.class);
    when(shards.total()).thenReturn(3);
    when(shards.failures()).thenReturn(List.of(mock(ShardFailure.class)));
    when(refreshResponse.shards()).thenReturn(shards);
    when(osClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class))).thenReturn(refreshResponse);

    assertThatThrownBy(
            () -> OpenSearchUtil.refreshIndicesFor(osClient, "my-zeebe-os*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class)
        .hasMessageContaining("my-zeebe-os*process-instance*");
  }

  @Test
  void shouldThrowWhenRefreshRequestFails() throws Exception {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final OpenSearchIndicesClient indicesClient = mock(OpenSearchIndicesClient.class);
    when(osClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class)))
        .thenThrow(new IOException("cluster unreachable"));

    assertThatThrownBy(
            () -> OpenSearchUtil.refreshIndicesFor(osClient, "my-zeebe-os*process-instance*"))
        .isInstanceOf(TasklistRuntimeException.class);
  }

  @Test
  void shouldNotThrowWhenRefreshMatchesHealthyIndices() throws Exception {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final OpenSearchIndicesClient indicesClient = mock(OpenSearchIndicesClient.class);
    final RefreshResponse refreshResponse = mock(RefreshResponse.class);
    final ShardStatistics shards = mock(ShardStatistics.class);
    when(shards.total()).thenReturn(3);
    when(shards.failures()).thenReturn(List.of());
    when(refreshResponse.shards()).thenReturn(shards);
    when(osClient.indices()).thenReturn(indicesClient);
    when(indicesClient.refresh(any(RefreshRequest.class))).thenReturn(refreshResponse);

    assertThatCode(
            () -> OpenSearchUtil.refreshIndicesFor(osClient, "my-zeebe-os*process-instance*"))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldSkipMissingDocumentOfRuntimeTaskIndex() throws Exception {
    // given a prefix that itself contains "-task-"
    final OpenSearchClient osClient = givenBulkFailsWithDocumentMissing("acme-task-task-8.5.0_");

    // when / then
    assertThatCode(
            () -> OpenSearchUtil.processBulkRequest(osClient, bulkUpdate("acme-task-task-8.5.0_")))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(strings = {"acme-task-task-variable-8.3.0_", "acme-task-task-8.5.0_2026-12-10"})
  void shouldFailOnMissingDocumentOfOtherIndex(final String index) throws Exception {
    // given
    final OpenSearchClient osClient = givenBulkFailsWithDocumentMissing(index);

    // when / then
    assertThatThrownBy(() -> OpenSearchUtil.processBulkRequest(osClient, bulkUpdate(index)))
        .isInstanceOf(PersistenceException.class);
  }

  @Test
  void shouldDeleteVariablesOfSkippedTask() throws Exception {
    // given task 1 was removed; its completion variable and one of task 12 were written
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final BulkResponseItem skippedTask =
        BulkResponseItem.of(
            i ->
                i.operationType(OperationType.Update)
                    .index("acme-task-task-8.5.0_")
                    .id("1")
                    .status(404)
                    .error(
                        ErrorCause.of(
                            e ->
                                e.type("document_missing_exception")
                                    .reason("[1]: document missing"))));
    when(osClient.bulk(any(BulkRequest.class)))
        .thenReturn(
            BulkResponse.of(
                r ->
                    r.errors(true)
                        .took(1)
                        .items(skippedTask, variableWritten("1-a"), variableWritten("12-a"))))
        .thenReturn(BulkResponse.of(r -> r.errors(false).took(1).items(List.of())));

    // when
    OpenSearchUtil.processBulkRequest(
        osClient,
        BulkRequest.of(
            b ->
                b.operations(
                    List.of(
                        BulkOperation.of(
                            op ->
                                op.update(
                                    u ->
                                        u.index("acme-task-task-8.5.0_")
                                            .id("1")
                                            .document(Map.of("state", "COMPLETED")))),
                        variableUpsert("1-a"),
                        variableUpsert("12-a")))));

    // then
    final ArgumentCaptor<BulkRequest> requests = ArgumentCaptor.forClass(BulkRequest.class);
    verify(osClient, times(2)).bulk(requests.capture());
    assertThat(requests.getAllValues().get(1).operations())
        .singleElement()
        .satisfies(
            operation -> {
              assertThat(operation.isDelete()).isTrue();
              assertThat(operation.delete().index()).isEqualTo("acme-task-task-variable-8.3.0_");
              assertThat(operation.delete().id()).isEqualTo("1-a");
            });
  }

  @Test
  void shouldKeepVariablesOfTaskRestoredLaterInBulk() throws Exception {
    // given task 1 is missing for ASSIGNED, then MIGRATED restores it and COMPLETED writes a
    // variable
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final BulkResponseItem missingTask =
        BulkResponseItem.of(
            i ->
                i.operationType(OperationType.Update)
                    .index("acme-task-task-8.5.0_")
                    .id("1")
                    .status(404)
                    .error(
                        ErrorCause.of(
                            e ->
                                e.type("document_missing_exception")
                                    .reason("[1]: document missing"))));
    final BulkResponseItem restoredTask =
        BulkResponseItem.of(
            i ->
                i.operationType(OperationType.Update)
                    .index("acme-task-task-8.5.0_")
                    .id("1")
                    .status(201));
    when(osClient.bulk(any(BulkRequest.class)))
        .thenReturn(
            BulkResponse.of(
                r ->
                    r.errors(true)
                        .took(1)
                        .items(missingTask, restoredTask, variableWritten("1-a"))));

    // when
    OpenSearchUtil.processBulkRequest(
        osClient,
        BulkRequest.of(
            b ->
                b.operations(
                    List.of(
                        BulkOperation.of(
                            op ->
                                op.update(
                                    u ->
                                        u.index("acme-task-task-8.5.0_")
                                            .id("1")
                                            .document(Map.of("assignee", "demo")))),
                        BulkOperation.of(
                            op ->
                                op.update(
                                    u ->
                                        u.index("acme-task-task-8.5.0_")
                                            .id("1")
                                            .document(Map.of("processDefinitionId", "2"))
                                            .upsert(Map.of("processDefinitionId", "2")))),
                        variableUpsert("1-a")))));

    // then
    verify(osClient, times(1)).bulk(any(BulkRequest.class));
  }

  private static BulkResponseItem variableWritten(final String id) {
    return BulkResponseItem.of(
        i ->
            i.operationType(OperationType.Update)
                .index("acme-task-task-variable-8.3.0_")
                .id(id)
                .status(201));
  }

  private static BulkOperation variableUpsert(final String id) {
    return BulkOperation.of(
        op ->
            op.update(
                u ->
                    u.index("acme-task-task-variable-8.3.0_")
                        .id(id)
                        .document(Map.of("value", "true"))
                        .upsert(Map.of("value", "true"))));
  }

  private static BulkRequest bulkUpdate(final String index) {
    return BulkRequest.of(
        b ->
            b.operations(
                op ->
                    op.update(u -> u.index(index).id("1").document(Map.of("state", "COMPLETED")))));
  }

  private static OpenSearchClient givenBulkFailsWithDocumentMissing(final String index)
      throws IOException {
    final OpenSearchClient osClient = mock(OpenSearchClient.class);
    final BulkResponseItem item =
        BulkResponseItem.of(
            i ->
                i.operationType(OperationType.Update)
                    .index(index)
                    .id("1")
                    .status(404)
                    .error(
                        ErrorCause.of(
                            e ->
                                e.type("document_missing_exception")
                                    .reason("[1]: document missing"))));
    when(osClient.bulk(any(BulkRequest.class)))
        .thenReturn(BulkResponse.of(r -> r.errors(true).took(1).items(item)));
    return osClient;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.writer;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch._types.BulkByPaginatedSearchFailure;
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentRemoval;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriterScripts;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class AgentRunEnrichmentWriterESTest {

  private static final List<String> PROCESS_INSTANCES = List.of("500");

  private final OptimizeElasticsearchClient esClient = mock(OptimizeElasticsearchClient.class);
  private AgentRunEnrichmentWriterES writer;

  @BeforeEach
  void setUp() {
    writer =
        new AgentRunEnrichmentWriterES(
            esClient, new AgentRunEnrichmentWriterScripts(new ObjectMapper()));
  }

  @Test
  void shouldRefreshAndRepeatARemovalThatHitAVersionConflict() throws IOException {
    // given a run written since the last refresh, so the first removal conflicts
    when(esClient.updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList()))
        .thenReturn(response(1L, List.of(), false))
        .thenReturn(response(0L, List.of(), false));

    // when
    writer.removeEnrichment(PROCESS_INSTANCES);

    // then
    final InOrder order = inOrder(esClient);
    order.verify(esClient).updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList());
    order.verify(esClient).refresh(AGENT_INSTANCE_INDEX_NAME);
    order.verify(esClient).updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList());
  }

  @Test
  void shouldNotRefreshAfterARemovalThatReachedEveryRun() throws IOException {
    // given
    when(esClient.updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList()))
        .thenReturn(response(0L, List.of(), false));

    // when
    assertThatNoException().isThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES));

    // then
    verify(esClient, never()).refresh(any(String.class));
  }

  @Test
  void shouldFailWhenEveryRemovalHasAFailedRun() throws IOException {
    // given
    final BulkByPaginatedSearchFailure rejected =
        BulkByPaginatedSearchFailure.of(
            f ->
                f.bulk(
                    b ->
                        b.id("700")
                            .index("agent-instance")
                            .cause(c -> c.type("es_rejected_execution_exception").reason("full"))
                            .status(429)));
    when(esClient.updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList()))
        .thenReturn(response(0L, List.of(rejected), false));

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("700: full");
    verify(esClient, times(AgentRunEnrichmentRemoval.MAX_ATTEMPTS))
        .updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList());
    verify(esClient, times(AgentRunEnrichmentRemoval.MAX_ATTEMPTS - 1))
        .refresh(AGENT_INSTANCE_INDEX_NAME);
  }

  @Test
  void shouldFailWhenEveryRemovalHasAFailedShard() throws IOException {
    // given
    final BulkByPaginatedSearchFailure unavailableShard =
        BulkByPaginatedSearchFailure.of(
            f ->
                f.search(
                    s ->
                        s.shard(2)
                            .index("agent-instance")
                            .reason(r -> r.type("no_shard_available").reason("unavailable"))));
    when(esClient.updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList()))
        .thenReturn(response(0L, List.of(unavailableShard), false));

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("shard 2 of agent-instance: unavailable");
  }

  @Test
  void shouldFailWhenEveryRemovalTimesOut() throws IOException {
    // given
    when(esClient.updateByQuery(any(UpdateByQueryRequest.Builder.class), anyList()))
        .thenReturn(response(0L, List.of(), true));

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out: true");
  }

  private static UpdateByQueryResponse response(
      final long versionConflicts,
      final List<BulkByPaginatedSearchFailure> failures,
      final boolean timedOut) {
    return UpdateByQueryResponse.of(
        b -> b.versionConflicts(versionConflicts).failures(failures).timedOut(timedOut));
  }
}

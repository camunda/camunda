/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.writer;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentRemoval;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriterScripts;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.opensearch.client.opensearch._types.BulkByScrollFailure;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch.core.UpdateByQueryRequest;
import org.opensearch.client.opensearch.core.UpdateByQueryResponse;

class AgentRunEnrichmentWriterOSTest {

  private static final List<String> PROCESS_INSTANCES = List.of("500");

  private final OptimizeOpenSearchClient osClient = mock(OptimizeOpenSearchClient.class);
  private AgentRunEnrichmentWriterOS writer;

  @BeforeEach
  void setUp() {
    when(osClient.applyIndexPrefixes(any(String[].class))).thenReturn(List.of("agent-instance"));
    writer =
        new AgentRunEnrichmentWriterOS(
            osClient, new AgentRunEnrichmentWriterScripts(new ObjectMapper()));
  }

  @Test
  void shouldRefreshAndRepeatARemovalThatHitAVersionConflict() throws IOException {
    // given a run written since the last refresh, so the first removal conflicts
    final UpdateByQueryResponse conflict = response(1L, List.of(), false);
    final UpdateByQueryResponse complete = response(0L, List.of(), false);
    when(osClient.submitUpdateTask(any(UpdateByQueryRequest.class)))
        .thenReturn(conflict)
        .thenReturn(complete);

    // when
    writer.removeEnrichment(PROCESS_INSTANCES);

    // then
    final InOrder order = inOrder(osClient);
    order.verify(osClient).submitUpdateTask(any(UpdateByQueryRequest.class));
    order.verify(osClient).refresh(AGENT_INSTANCE_INDEX_NAME);
    order.verify(osClient).submitUpdateTask(any(UpdateByQueryRequest.class));
  }

  @Test
  void shouldNotRefreshAfterARemovalThatReachedEveryRun() throws IOException {
    // given
    final UpdateByQueryResponse complete = response(0L, List.of(), false);
    when(osClient.submitUpdateTask(any(UpdateByQueryRequest.class))).thenReturn(complete);

    // when
    assertThatNoException().isThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES));

    // then
    verify(osClient, never()).refresh(any(String.class));
  }

  @Test
  void shouldFailWhenEveryRemovalHasAFailedRun() throws IOException {
    // given
    final BulkByScrollFailure rejected = mock(BulkByScrollFailure.class);
    when(rejected.id()).thenReturn("700");
    final ErrorCause full =
        ErrorCause.of(c -> c.type("rejected_execution_exception").reason("full"));
    when(rejected.cause()).thenReturn(full);
    final UpdateByQueryResponse failed = response(0L, List.of(rejected), false);
    when(osClient.submitUpdateTask(any(UpdateByQueryRequest.class))).thenReturn(failed);

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("700: full");
    verify(osClient, times(AgentRunEnrichmentRemoval.MAX_ATTEMPTS))
        .submitUpdateTask(any(UpdateByQueryRequest.class));
    verify(osClient, times(AgentRunEnrichmentRemoval.MAX_ATTEMPTS - 1))
        .refresh(AGENT_INSTANCE_INDEX_NAME);
  }

  @Test
  void shouldFailWhenEveryRemovalHasAFailedShard() throws IOException {
    // given
    final BulkByScrollFailure unavailableShard = mock(BulkByScrollFailure.class);
    when(unavailableShard.shard()).thenReturn(2);
    when(unavailableShard.index()).thenReturn("agent-instance");
    final ErrorCause unavailable =
        ErrorCause.of(c -> c.type("no_shard_available").reason("unavailable"));
    when(unavailableShard.reason()).thenReturn(unavailable);
    final UpdateByQueryResponse failed = response(0L, List.of(unavailableShard), false);
    when(osClient.submitUpdateTask(any(UpdateByQueryRequest.class))).thenReturn(failed);

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("shard 2 of agent-instance: unavailable");
  }

  @Test
  void shouldFailWhenEveryRemovalTimesOut() throws IOException {
    // given
    final UpdateByQueryResponse timedOut = response(0L, List.of(), true);
    when(osClient.submitUpdateTask(any(UpdateByQueryRequest.class))).thenReturn(timedOut);

    // when / then
    assertThatThrownBy(() -> writer.removeEnrichment(PROCESS_INSTANCES))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("timed out: true");
  }

  private static UpdateByQueryResponse response(
      final long versionConflicts,
      final List<BulkByScrollFailure> failures,
      final boolean timedOut) {
    final UpdateByQueryResponse response = mock(UpdateByQueryResponse.class);
    when(response.versionConflicts()).thenReturn(versionConflicts);
    when(response.failures()).thenReturn(failures);
    when(response.timedOut()).thenReturn(timedOut);
    return response;
  }
}

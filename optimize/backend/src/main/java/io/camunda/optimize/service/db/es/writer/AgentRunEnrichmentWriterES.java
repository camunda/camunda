/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.writer;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;

import co.elastic.clients.elasticsearch._types.BulkByPaginatedSearchFailure;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Script;
import co.elastic.clients.elasticsearch._types.ShardFailure;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentRemoval;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriterScripts;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
public class AgentRunEnrichmentWriterES implements AgentRunEnrichmentWriter {

  private static final int VERSION_CONFLICT = 409;

  private final OptimizeElasticsearchClient esClient;
  private final AgentRunEnrichmentWriterScripts scripts;

  public AgentRunEnrichmentWriterES(
      final OptimizeElasticsearchClient esClient, final AgentRunEnrichmentWriterScripts scripts) {
    this.esClient = esClient;
    this.scripts = scripts;
  }

  @Override
  public UpdateResult updateRuns(final List<RunUpdate> updates) {
    if (updates.isEmpty()) {
      return new UpdateResult(List.of(), Map.of());
    }
    final String index =
        DatabaseClient.convertToPrefixedAliasName(AGENT_INSTANCE_INDEX_NAME, esClient);
    final List<BulkOperation> operations =
        updates.stream()
            .map(
                update -> {
                  final Map<String, Object> doc = scripts.toDocument(update.fields());
                  return BulkOperation.of(
                      o ->
                          o.update(
                              u ->
                                  u.index(index)
                                      .id(update.agentInstanceId())
                                      .ifSeqNo(update.seqNo())
                                      .ifPrimaryTerm(update.primaryTerm())
                                      .action(a -> a.doc(doc))));
                })
            .toList();
    final BulkResponse response;
    try {
      response = esClient.bulk(BulkRequest.of(r -> r.operations(operations)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not write the enrichment of agent runs", e);
    }
    final List<String> conflicts = new ArrayList<>();
    final Map<String, String> failureById = new LinkedHashMap<>();
    for (final BulkResponseItem item : response.items()) {
      if (item.error() == null) {
        continue;
      }
      if (item.status() == VERSION_CONFLICT) {
        conflicts.add(item.id());
      } else {
        failureById.put(item.id(), item.error().reason());
      }
    }
    return new UpdateResult(conflicts, failureById);
  }

  @Override
  public void removeEnrichment(final Collection<String> processInstanceIds) {
    if (processInstanceIds.isEmpty()) {
      return;
    }
    final Query query =
        Query.of(
            q ->
                q.bool(
                    b ->
                        b.filter(
                                f ->
                                    f.terms(
                                        t ->
                                            t.field(AgentRunIndex.PROCESS_INSTANCE_ID)
                                                .terms(
                                                    tv ->
                                                        tv.value(
                                                            processInstanceIds.stream()
                                                                .map(FieldValue::of)
                                                                .toList()))))
                            .filter(f -> f.exists(e -> e.field(AgentRunIndex.END_DATE)))));
    AgentRunEnrichmentRemoval.removeWithRetries(
        () -> attempt(query), () -> esClient.refresh(AGENT_INSTANCE_INDEX_NAME));
  }

  private AgentRunEnrichmentRemoval.Attempt attempt(final Query query) {
    // A builder of the Elasticsearch client builds only once, so each attempt makes its own.
    final UpdateByQueryRequest.Builder request =
        new UpdateByQueryRequest.Builder()
            .query(query)
            .refresh(true)
            .conflicts(Conflicts.Proceed)
            .script(
                Script.of(
                    s ->
                        s.source(
                            src ->
                                src.scriptString(
                                    AgentRunEnrichmentWriterScripts.REMOVE_ENRICHED_AT))));
    final UpdateByQueryResponse response;
    try {
      response = esClient.updateByQuery(request, List.of(AGENT_INSTANCE_INDEX_NAME));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not remove the enrichment of the agent runs of process instances", e);
    }
    return new AgentRunEnrichmentRemoval.Attempt(
        response.versionConflicts() == null ? 0 : response.versionConflicts(),
        response.failures().stream().map(AgentRunEnrichmentWriterES::describe).toList(),
        Boolean.TRUE.equals(response.timedOut()));
  }

  /** A failure is either a run that could not be written or a shard that could not be read. */
  private static String describe(final BulkByPaginatedSearchFailure failure) {
    if (failure.isBulk()) {
      return failure.bulk().id() + ": " + failure.bulk().cause().reason();
    }
    if (failure.isSearch()) {
      final ShardFailure shardFailure = failure.search();
      return "shard "
          + shardFailure.shard()
          + " of "
          + shardFailure.index()
          + ": "
          + shardFailure.reason().reason();
    }
    return String.valueOf(failure);
  }
}

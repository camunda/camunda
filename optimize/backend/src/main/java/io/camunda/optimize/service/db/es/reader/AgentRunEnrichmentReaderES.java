/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.reader;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.PROCESS_INSTANCE_MULTI_ALIAS;
import static io.camunda.optimize.service.util.InstanceIndexUtil.getProcessInstanceIndexAliasName;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.mget.MultiGetOperation;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReaderFields;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.schema.index.ProcessInstanceIndex;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
public class AgentRunEnrichmentReaderES implements AgentRunEnrichmentReader {

  private final OptimizeElasticsearchClient esClient;

  public AgentRunEnrichmentReaderES(final OptimizeElasticsearchClient esClient) {
    this.esClient = esClient;
  }

  @Override
  public List<PendingRun> getPendingRuns(final String afterAgentInstanceId, final int size) {
    final SearchRequest request =
        OptimizeSearchRequestBuilderES.of(
            b -> {
              b.optimizeIndex(esClient, AGENT_INSTANCE_INDEX_NAME)
                  .query(
                      q ->
                          q.bool(
                              bq ->
                                  bq.filter(f -> f.exists(e -> e.field(AgentRunIndex.END_DATE)))
                                      .mustNot(
                                          m -> m.exists(e -> e.field(AgentRunIndex.ENRICHED_AT)))))
                  .sort(
                      s ->
                          s.field(
                              f -> f.field(AgentRunIndex.AGENT_INSTANCE_ID).order(SortOrder.Asc)))
                  .seqNoPrimaryTerm(true)
                  .size(size)
                  .allowPartialSearchResults(false);
              if (afterAgentInstanceId != null) {
                b.searchAfter(FieldValue.of(afterAgentInstanceId));
              }
              return b;
            });
    try {
      final SearchResponse<AgentRunDto> response = esClient.search(request, AgentRunDto.class);
      failIfTimedOut(response, "the agent runs to enrich");
      return response.hits().hits().stream()
          .filter(hit -> hit.source() != null)
          .map(hit -> new PendingRun(hit.source(), hit.seqNo(), hit.primaryTerm()))
          .toList();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read the agent runs to enrich", e);
    }
  }

  @Override
  public List<AgentRunDto> getRunsOfProcessInstances(final Collection<String> processInstanceIds) {
    if (processInstanceIds.isEmpty()) {
      return List.of();
    }
    final List<AgentRunDto> runs = new ArrayList<>();
    String after = null;
    List<Hit<AgentRunDto>> hits;
    do {
      final String searchAfter = after;
      final SearchRequest request =
          OptimizeSearchRequestBuilderES.of(
              b -> {
                b.optimizeIndex(esClient, AGENT_INSTANCE_INDEX_NAME)
                    .query(terms(AgentRunIndex.PROCESS_INSTANCE_ID, processInstanceIds))
                    .sort(
                        s ->
                            s.field(
                                f -> f.field(AgentRunIndex.AGENT_INSTANCE_ID).order(SortOrder.Asc)))
                    .size(AgentRunEnrichmentReaderFields.RUNS_OF_PROCESS_INSTANCES_PAGE_SIZE)
                    .allowPartialSearchResults(false);
                if (searchAfter != null) {
                  b.searchAfter(FieldValue.of(searchAfter));
                }
                return b;
              });
      try {
        final SearchResponse<AgentRunDto> response = esClient.search(request, AgentRunDto.class);
        failIfTimedOut(response, "the agent runs of process instances");
        hits = response.hits().hits();
      } catch (final IOException e) {
        throw new OptimizeRuntimeException("Could not read the agent runs of process instances", e);
      }
      hits.stream().map(Hit::source).filter(Objects::nonNull).forEach(runs::add);
      if (!hits.isEmpty()) {
        after = hits.get(hits.size() - 1).id();
      }
    } while (hits.size() == AgentRunEnrichmentReaderFields.RUNS_OF_PROCESS_INSTANCES_PAGE_SIZE);
    return runs;
  }

  @Override
  public Map<String, ProcessInstanceDto> getProcessInstances(
      final Map<String, String> processDefinitionKeyByProcessInstanceId) {
    if (processDefinitionKeyByProcessInstanceId.isEmpty()) {
      return Map.of();
    }
    final List<MultiGetOperation> docs =
        processDefinitionKeyByProcessInstanceId.entrySet().stream()
            .map(
                entry ->
                    MultiGetOperation.of(
                        m ->
                            m.index(
                                    DatabaseClient.convertToPrefixedAliasName(
                                        getProcessInstanceIndexAliasName(entry.getValue()),
                                        esClient))
                                .id(entry.getKey())
                                .source(
                                    s ->
                                        s.filter(
                                            f ->
                                                f.includes(
                                                    AgentRunEnrichmentReaderFields
                                                        .PROCESS_INSTANCE_FIELDS)))))
            .toList();
    try {
      final var response =
          esClient.mget(MgetRequest.of(r -> r.docs(docs)), ProcessInstanceDto.class);
      final Map<String, ProcessInstanceDto> found = new HashMap<>();
      for (final MultiGetResponseItem<ProcessInstanceDto> item : response.docs()) {
        if (item.isFailure()) {
          // A missing index means no instance of this process is stored yet. Any other failure,
          // such as an unavailable shard, must not look like a missing process instance.
          if (AgentRunEnrichmentReaderFields.INDEX_NOT_FOUND.equals(
              item.failure().error().type())) {
            continue;
          }
          throw new OptimizeRuntimeException(
              "Could not read process instance ["
                  + item.failure().id()
                  + "] of an agent run: "
                  + item.failure().error().reason());
        }
        if (item.result().found() && item.result().source() != null) {
          found.put(item.result().id(), item.result().source());
        }
      }
      return found;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read the process instances of agent runs", e);
    }
  }

  @Override
  public Map<String, String> getProcessDefinitionKeys(final Collection<String> processInstanceIds) {
    if (processInstanceIds.isEmpty()) {
      return Map.of();
    }
    final SearchRequest request =
        OptimizeSearchRequestBuilderES.of(
            b ->
                b.optimizeIndex(esClient, PROCESS_INSTANCE_MULTI_ALIAS)
                    .query(terms(ProcessInstanceIndex.PROCESS_INSTANCE_ID, processInstanceIds))
                    .source(
                        s ->
                            s.filter(
                                f ->
                                    f.includes(
                                        ProcessInstanceIndex.PROCESS_INSTANCE_ID,
                                        ProcessInstanceIndex.PROCESS_DEFINITION_KEY)))
                    .size(processInstanceIds.size())
                    .allowPartialSearchResults(false));
    try {
      final Map<String, String> keys = new HashMap<>();
      final SearchResponse<ProcessInstanceDto> response =
          esClient.search(request, ProcessInstanceDto.class);
      failIfTimedOut(response, "the top-level process instances");
      response.hits().hits().stream()
          .map(Hit::source)
          .filter(Objects::nonNull)
          .forEach(
              instance ->
                  keys.put(instance.getProcessInstanceId(), instance.getProcessDefinitionKey()));
      return keys;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read the top-level process instances", e);
    }
  }

  /**
   * A search that timed out can return the hits of some shards only. The job would take them for
   * all hits, so the read fails and the next interval reads again. Shard failures already fail the
   * search, since it does not allow partial results.
   */
  private static void failIfTimedOut(final SearchResponse<?> response, final String what) {
    if (response.timedOut()) {
      throw new OptimizeRuntimeException("Reading " + what + " timed out");
    }
  }

  private static Query terms(final String field, final Collection<String> values) {
    return Query.of(
        q ->
            q.terms(
                t ->
                    t.field(field)
                        .terms(tv -> tv.value(values.stream().map(FieldValue::of).toList()))));
  }
}

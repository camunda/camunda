/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.reader;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.PROCESS_INSTANCE_MULTI_ALIAS;
import static io.camunda.optimize.service.util.InstanceIndexUtil.getProcessInstanceIndexAliasName;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.client.dsl.QueryDSL;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReaderFields;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.schema.index.ProcessInstanceIndex;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.condition.OpenSearchCondition;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.SortOptions;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.mget.MultiGetOperation;
import org.opensearch.client.opensearch.core.mget.MultiGetResponseItem;
import org.opensearch.client.opensearch.core.search.Hit;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(OpenSearchCondition.class)
public class AgentRunEnrichmentReaderOS implements AgentRunEnrichmentReader {

  private final OptimizeOpenSearchClient osClient;

  public AgentRunEnrichmentReaderOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public List<PendingRun> getPendingRuns(final String afterAgentInstanceId, final int size) {
    final SearchRequest.Builder request =
        new SearchRequest.Builder()
            .index(AGENT_INSTANCE_INDEX_NAME)
            .query(
                QueryDSL.and(
                    QueryDSL.exists(AgentRunIndex.END_DATE),
                    QueryDSL.not(QueryDSL.exists(AgentRunIndex.ENRICHED_AT))))
            .sort(
                new SortOptions.Builder()
                    .field(f -> f.field(AgentRunIndex.AGENT_INSTANCE_ID).order(SortOrder.Asc))
                    .build())
            .seqNoPrimaryTerm(true)
            .size(size)
            .allowPartialSearchResults(false);
    if (afterAgentInstanceId != null) {
      request.searchAfter(FieldValue.of(afterAgentInstanceId));
    }
    final SearchResponse<AgentRunDto> response =
        osClient.search(request, AgentRunDto.class, "Could not read the agent runs to enrich");
    failIfTimedOut(response, "the agent runs to enrich");
    return response.hits().hits().stream()
        .filter(hit -> hit.source() != null)
        .map(hit -> new PendingRun(hit.source(), hit.seqNo(), hit.primaryTerm()))
        .toList();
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
      final SearchRequest.Builder request =
          new SearchRequest.Builder()
              .index(AGENT_INSTANCE_INDEX_NAME)
              .query(QueryDSL.stringTerms(AgentRunIndex.PROCESS_INSTANCE_ID, processInstanceIds))
              .sort(
                  new SortOptions.Builder()
                      .field(f -> f.field(AgentRunIndex.AGENT_INSTANCE_ID).order(SortOrder.Asc))
                      .build())
              .size(AgentRunEnrichmentReaderFields.RUNS_OF_PROCESS_INSTANCES_PAGE_SIZE)
              .allowPartialSearchResults(false);
      if (after != null) {
        request.searchAfter(FieldValue.of(after));
      }
      final SearchResponse<AgentRunDto> response =
          osClient.search(
              request, AgentRunDto.class, "Could not read the agent runs of process instances");
      failIfTimedOut(response, "the agent runs of process instances");
      hits = response.hits().hits();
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
                    new MultiGetOperation.Builder()
                        .index(
                            osClient
                                .applyIndexPrefixes(
                                    getProcessInstanceIndexAliasName(entry.getValue()))
                                .get(0))
                        .id(entry.getKey())
                        .source(
                            QueryDSL.sourceInclude(
                                AgentRunEnrichmentReaderFields.PROCESS_INSTANCE_FIELDS))
                        .build())
            .toList();
    final Map<String, ProcessInstanceDto> found = new HashMap<>();
    for (final MultiGetResponseItem<ProcessInstanceDto> item :
        osClient
            .mget(
                ProcessInstanceDto.class,
                "Could not read the process instances of agent runs",
                docs)
            .docs()) {
      if (item.isFailure()) {
        // A missing index means no instance of this process is stored yet. Any other failure,
        // such as an unavailable shard, must not look like a missing process instance.
        if (AgentRunEnrichmentReaderFields.INDEX_NOT_FOUND.equals(item.failure().error().type())) {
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
  }

  @Override
  public Map<String, String> getProcessDefinitionKeys(final Collection<String> processInstanceIds) {
    if (processInstanceIds.isEmpty()) {
      return Map.of();
    }
    final SearchRequest.Builder request =
        new SearchRequest.Builder()
            .index(PROCESS_INSTANCE_MULTI_ALIAS)
            .query(
                QueryDSL.stringTerms(ProcessInstanceIndex.PROCESS_INSTANCE_ID, processInstanceIds))
            .source(
                QueryDSL.sourceInclude(
                    ProcessInstanceIndex.PROCESS_INSTANCE_ID,
                    ProcessInstanceIndex.PROCESS_DEFINITION_KEY))
            .size(processInstanceIds.size())
            .allowPartialSearchResults(false);
    final SearchResponse<ProcessInstanceDto> response =
        osClient.search(
            request, ProcessInstanceDto.class, "Could not read the top-level process instances");
    failIfTimedOut(response, "the top-level process instances");
    final Map<String, String> keys = new HashMap<>();
    response.hits().hits().stream()
        .map(Hit::source)
        .filter(Objects::nonNull)
        .forEach(
            instance ->
                keys.put(instance.getProcessInstanceId(), instance.getProcessDefinitionKey()));
    return keys;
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
}

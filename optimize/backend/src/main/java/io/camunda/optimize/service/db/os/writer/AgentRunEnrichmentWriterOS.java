/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.writer;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;

import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.client.dsl.QueryDSL;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriterScripts;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.condition.OpenSearchCondition;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.opensearch.client.opensearch._types.Conflicts;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.UpdateByQueryRequest;
import org.opensearch.client.opensearch.core.UpdateByQueryResponse;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.UpdateOperation;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(OpenSearchCondition.class)
public class AgentRunEnrichmentWriterOS implements AgentRunEnrichmentWriter {

  private static final int VERSION_CONFLICT = 409;

  private final OptimizeOpenSearchClient osClient;
  private final AgentRunEnrichmentWriterScripts scripts;

  public AgentRunEnrichmentWriterOS(
      final OptimizeOpenSearchClient osClient, final AgentRunEnrichmentWriterScripts scripts) {
    this.osClient = osClient;
    this.scripts = scripts;
  }

  @Override
  public List<String> updateRuns(final List<RunUpdate> updates) {
    if (updates.isEmpty()) {
      return List.of();
    }
    final String index = osClient.applyIndexPrefixes(AGENT_INSTANCE_INDEX_NAME).get(0);
    final List<BulkOperation> operations =
        updates.stream()
            .map(
                update -> {
                  final Map<String, Object> doc = scripts.toDocument(update.fields());
                  return new BulkOperation.Builder()
                      .update(
                          new UpdateOperation.Builder<Map<String, Object>>()
                              .index(index)
                              .id(update.agentInstanceId())
                              .ifSeqNo(update.seqNo())
                              .ifPrimaryTerm(update.primaryTerm())
                              .document(doc)
                              .build())
                      .build();
                })
            .toList();
    final BulkResponse response =
        osClient.bulk(
            new BulkRequest.Builder().operations(operations),
            "Could not write the enrichment of agent runs");
    final List<String> conflicts = new ArrayList<>();
    final List<String> failures = new ArrayList<>();
    for (final BulkResponseItem item : response.items()) {
      if (item.error() == null) {
        continue;
      }
      if (item.status() == VERSION_CONFLICT) {
        conflicts.add(item.id());
      } else {
        failures.add(item.id() + ": " + item.error().reason());
      }
    }
    if (!failures.isEmpty()) {
      throw new OptimizeRuntimeException(
          "Could not write the enrichment of agent runs: " + String.join(", ", failures));
    }
    return conflicts;
  }

  @Override
  public void removeEnrichment(final Collection<String> processInstanceIds) {
    if (processInstanceIds.isEmpty()) {
      return;
    }
    final UpdateByQueryRequest request =
        new UpdateByQueryRequest.Builder()
            .index(osClient.applyIndexPrefixes(AGENT_INSTANCE_INDEX_NAME))
            .query(
                QueryDSL.and(
                    QueryDSL.stringTerms(AgentRunIndex.PROCESS_INSTANCE_ID, processInstanceIds),
                    QueryDSL.exists(AgentRunIndex.END_DATE)))
            .script(QueryDSL.script(AgentRunEnrichmentWriterScripts.REMOVE_ENRICHED_AT))
            .refresh(Refresh.True)
            .conflicts(Conflicts.Proceed)
            .build();
    long versionConflicts = 0;
    for (int attempt = 1;
        attempt <= AgentRunEnrichmentWriterScripts.MAX_REMOVE_ATTEMPTS;
        attempt++) {
      final UpdateByQueryResponse response;
      try {
        response = osClient.submitUpdateTask(request);
      } catch (final IOException e) {
        throw new OptimizeRuntimeException(
            "Could not remove the enrichment of the agent runs of process instances", e);
      }
      versionConflicts = response.versionConflicts() == null ? 0 : response.versionConflicts();
      if (versionConflicts == 0) {
        return;
      }
    }
    throw new OptimizeRuntimeException(
        String.format(
            "Could not remove the enrichment of %d agent runs: they changed during each of %d "
                + "attempts",
            versionConflicts, AgentRunEnrichmentWriterScripts.MAX_REMOVE_ATTEMPTS));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Reads what the agent run enrichment job needs: the runs to enrich and their process instances.
 */
public interface AgentRunEnrichmentReader {

  /**
   * Completed runs with no {@code enrichedAt}, ordered by ID. Search-based, so a run written within
   * the last refresh interval can be missing. Once the write is searchable, a later scan can find
   * the run if it is still pending. Fails rather than returning partial results, since a short page
   * ends the scan, and the job then drops what it keeps in memory for the runs it did not read.
   *
   * @param afterAgentInstanceId the ID of the last run of the previous page, or null for the first
   *     page
   * @param size the most runs to return
   */
  List<PendingRun> getPendingRuns(String afterAgentInstanceId, int size);

  /**
   * The runs of the given process instances, completed or not, enriched or not. Search-based, so a
   * run written within the last refresh interval can be missing. Fails rather than returning
   * partial results after a shard failure or a timeout, since a missing run could give its incident
   * to another run.
   */
  List<AgentRunDto> getRunsOfProcessInstances(Collection<String> processInstanceIds);

  /**
   * Real-time read of the given process instances, with only the fields enrichment uses. Process
   * instances that are not in Optimize are left out.
   *
   * @param processDefinitionKeyByProcessInstanceId the BPMN process ID of each process instance,
   *     which names the index it is stored in
   */
  Map<String, ProcessInstanceDto> getProcessInstances(
      Map<String, String> processDefinitionKeyByProcessInstanceId);

  /**
   * The BPMN process ID of each given process instance, for top-level process instances whose
   * process is not known. Search-based, so a process instance written within the last refresh
   * interval can be missing. Process instances that are not found are left out. Fails rather than
   * returning partial results.
   */
  Map<String, String> getProcessDefinitionKeys(Collection<String> processInstanceIds);

  /**
   * A run to enrich, with the version it had when it was read. The job writes its result only if
   * the run still has this version, so a change made in the meantime (a late incident that removed
   * {@code enrichedAt}) is not overwritten.
   */
  record PendingRun(AgentRunDto run, long seqNo, long primaryTerm) {}
}

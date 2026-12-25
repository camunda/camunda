/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Writes the results of the agent run enrichment job. */
public interface AgentRunEnrichmentWriter {

  /**
   * Sets the given fields on each run, only if the run still has the version it was read with. A
   * run whose version changed is left untouched by this write. A later scan can retry it if it is
   * still pending.
   *
   * <p>A run that fails for another reason does not stop the write of the other runs, and is
   * returned with the reason, so the caller can act on the runs that were written.
   *
   * @return the runs that were not updated, and why
   */
  UpdateResult updateRuns(List<RunUpdate> updates);

  /**
   * Removes {@code enrichedAt} from the completed runs of the given process instances, so the job
   * enriches them again. Called after the incident import stored incidents on these process
   * instances.
   *
   * <p>Every completed run the search finds is rewritten, also one without {@code enrichedAt}. This
   * changes the version of the run, so a job write based on a read from before the incident fails.
   * A removal that conflicts with a concurrent write, fails on some runs or times out is repeated,
   * up to {@link AgentRunEnrichmentRemoval#MAX_ATTEMPTS} times, with a refresh of the index before
   * each repeat (see {@link AgentRunEnrichmentRemoval}).
   *
   * @throws io.camunda.optimize.service.exceptions.OptimizeRuntimeException when the last attempt
   *     still did not reach every run
   */
  void removeEnrichment(Collection<String> processInstanceIds);

  /**
   * The runs of a write that were not updated: those that changed since they were read, and those
   * that failed for another reason, with that reason. Every other run was updated.
   */
  record UpdateResult(List<String> changedSinceRead, Map<String, String> failureById) {}

  /** The fields to set on one run, and the version of the run they are based on. */
  record RunUpdate(
      String agentInstanceId, long seqNo, long primaryTerm, Map<String, Object> fields) {}
}

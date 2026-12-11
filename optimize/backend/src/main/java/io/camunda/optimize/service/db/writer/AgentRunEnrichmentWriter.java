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
   * run that changed since is left as it is, and the next interval reads it again.
   *
   * @return the IDs of the runs that were not updated because they changed since they were read
   */
  List<String> updateRuns(List<RunUpdate> updates);

  /**
   * Removes {@code enrichedAt} from the completed runs of the given process instances, so the job
   * enriches them again. Called after the incident import stored incidents on these process
   * instances.
   *
   * <p>Every completed run is rewritten, also one without {@code enrichedAt}. This changes the
   * version of the run, so a job write based on a read from before the incident fails. A rewrite
   * that conflicts with a concurrent write is repeated, up to {@link
   * AgentRunEnrichmentWriterScripts#MAX_REMOVE_ATTEMPTS} times.
   */
  void removeEnrichment(Collection<String> processInstanceIds);

  /** The fields to set on one run, and the version of the run they are based on. */
  record RunUpdate(
      String agentInstanceId, long seqNo, long primaryTerm, Map<String, Object> fields) {}
}

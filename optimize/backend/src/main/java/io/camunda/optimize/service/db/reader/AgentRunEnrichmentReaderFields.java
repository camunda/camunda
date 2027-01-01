/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import io.camunda.optimize.service.db.schema.index.ProcessInstanceIndex;
import java.util.List;

/** What the Elasticsearch and OpenSearch readers of the enrichment job read. */
public final class AgentRunEnrichmentReaderFields {

  /**
   * The process instance fields {@code AgentRunEnrichment} reads. A field left out here reads as
   * null there. A long-running agentic process instance holds every flow node instance, incident
   * and variable it ever had; enrichment needs few of them.
   */
  public static final List<String> PROCESS_INSTANCE_FIELDS =
      List.of(
          ProcessInstanceIndex.PROCESS_INSTANCE_ID,
          ProcessInstanceIndex.PROCESS_DEFINITION_KEY,
          ProcessInstanceIndex.STATE,
          ProcessInstanceIndex.FLOW_NODE_INSTANCES
              + "."
              + ProcessInstanceIndex.FLOW_NODE_INSTANCE_ID,
          ProcessInstanceIndex.FLOW_NODE_INSTANCES + "." + ProcessInstanceIndex.FLOW_NODE_ID,
          ProcessInstanceIndex.FLOW_NODE_INSTANCES
              + "."
              + ProcessInstanceIndex.FLOW_NODE_START_DATE,
          ProcessInstanceIndex.FLOW_NODE_INSTANCES + "." + ProcessInstanceIndex.FLOW_NODE_END_DATE,
          ProcessInstanceIndex.FLOW_NODE_INSTANCES
              + "."
              + ProcessInstanceIndex.FLOW_NODE_TOTAL_DURATION,
          ProcessInstanceIndex.INCIDENTS + "." + ProcessInstanceIndex.INCIDENT_ID,
          ProcessInstanceIndex.INCIDENTS + "." + ProcessInstanceIndex.INCIDENT_ACTIVITY_ID,
          ProcessInstanceIndex.INCIDENTS + "." + ProcessInstanceIndex.INCIDENT_CREATE_TIME,
          ProcessInstanceIndex.INCIDENTS + "." + ProcessInstanceIndex.INCIDENT_END_TIME,
          ProcessInstanceIndex.INCIDENTS + "." + ProcessInstanceIndex.INCIDENT_MESSAGE);

  /**
   * How many runs one request reads for the process instances of a page. All runs are read, in
   * pages of this size: a missing run could give an incident to the wrong run.
   */
  public static final int RUNS_OF_PROCESS_INSTANCES_PAGE_SIZE = 10_000;

  /** The error of an mget item whose index does not exist: no instance of the process is stored. */
  public static final String INDEX_NOT_FOUND = "index_not_found_exception";

  private AgentRunEnrichmentReaderFields() {}
}

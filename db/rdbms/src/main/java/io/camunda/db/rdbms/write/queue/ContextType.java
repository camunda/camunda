/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.queue;

import org.jspecify.annotations.NullMarked;

@NullMarked
public enum ContextType {
  // delete+insert is used for AGENT_INSTANCE_ELEMENT_INSTANCE child rows, so order must be
  // preserved to ensure DELETE runs before INSERT
  AGENT_INSTANCE(QueueOrdering.PRESERVE),
  // only INSERT (CREATED) and UPDATE (COMMITTED/DISCARDED) are issued — no delete+insert pattern;
  // INSERT-before-UPDATE ordering within a batch is guaranteed by optimizeQueueOrder's
  // WriteStatementType sort, so no explicit preservation is needed here
  AGENT_HISTORY,
  AGENT_DEFINITION,
  AUDIT_LOG,
  AUTHORIZATION(QueueOrdering.PRESERVE),
  BATCH_OPERATION,
  // case, stage and stage-next statements are all keyed by the case key and only touch that case's
  // rows. Per-key order keeps the case insert before its stage inserts (FK) and applies state
  // updates in record order.
  CASE(QueueOrdering.PRESERVE_PER_ID),
  CORRELATED_MESSAGE_SUBSCRIPTION,
  DECISION_DEFINITION,
  DECISION_INSTANCE,
  EXPORTER_POSITION,
  FLOW_NODE,
  FORM,
  // identity entities can be created, deleted and re-created with the same ID within one flush;
  // the default sort would run both INSERTs before the DELETE and violate the primary key
  GROUP(QueueOrdering.PRESERVE),
  HISTORY_DELETION,
  INCIDENT,
  JOB,
  JOB_METRICS_BATCH,
  MAPPING_RULE(QueueOrdering.PRESERVE),
  // suspend/resume can queue a CORRELATED update then a restore-CREATED upsert for the same row in
  // one flush; the default sort would run CREATED first and leave the row stale as CORRELATED
  MESSAGE_SUBSCRIPTION(QueueOrdering.PRESERVE),
  // state UPDATEs on the same row (e.g. DRAINING then DELETED, or SUSPENDED then DRAINING) can be
  // queued into one flush; their order must be preserved so the state is updated correctly
  PROCESS_DEFINITION(QueueOrdering.PRESERVE),
  PROCESS_INSTANCE,
  ROLE(QueueOrdering.PRESERVE),
  SEQUENCE_FLOW,
  TENANT(QueueOrdering.PRESERVE),
  USAGE_METRIC,
  USAGE_METRIC_TU,
  USER(QueueOrdering.PRESERVE),
  // all statements are keyed by the user task key and only touch that task's rows, so the order
  // only has to hold per key; this lets statements of different user tasks be batched
  USER_TASK(QueueOrdering.PRESERVE_PER_ID),
  VARIABLE,
  VARIABLE_HISTORY,
  WAIT_STATE,
  // delete+insert is used for CLUSTER_VARIABLE_METADATA child rows, so order must be preserved
  // to ensure DELETE runs before INSERT
  CLUSTER_VARIABLE(QueueOrdering.PRESERVE),
  PROCESS_DEF_VAR_NAME_LOOKUP,
  // for global listeners, event types are updated through delete+insert, so order needs to be
  // preserved
  GLOBAL_LISTENER(QueueOrdering.PRESERVE),
  DEPLOYED_RESOURCE;

  private final QueueOrdering ordering;

  ContextType() {
    this(QueueOrdering.SORT_BY_STATEMENT_TYPE);
  }

  ContextType(final QueueOrdering ordering) {
    this.ordering = ordering;
  }

  public QueueOrdering ordering() {
    return ordering;
  }
}

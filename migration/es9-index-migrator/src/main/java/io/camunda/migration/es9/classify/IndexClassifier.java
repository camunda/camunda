/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Decides what {@code migrate} will do with a pre-8 index; the first matching rule wins. */
@NullMarked
public final class IndexClassifier {

  /** Indices listed in {@code SchemaCleanup}; all undated and safe to delete when pre-8. */
  public static final Set<String> CLEANUP_LIST =
      Set.of(
          "tasklist-process-8.4.0_",
          "operate-user-1.2.0_",
          "tasklist-variable-8.3.0_",
          "tasklist-import-position-8.2.0_",
          "tasklist-flownode-instance-8.3.0_",
          "operate-web-session-1.1.0_",
          "tasklist-metric-8.3.0_",
          "operate-import-position-8.3.0_",
          "operate-migration-steps-repository-1.1.0_",
          "tasklist-web-session-1.1.0_",
          "tasklist-user-1.4.0_",
          "operate-user-task-8.5.0_",
          "tasklist-process-instance-8.3.0_",
          "operate-metric-8.3.0_",
          "tasklist-migration-steps-repository-1.1.0_",
          "tasklist-list-view-8.6.0_");

  /**
   * The {@code operate-*} and {@code tasklist-*} names of the 8.10 descriptors, which is the
   * version of the brokers when the Job runs. Any other name of these two families is out of date.
   */
  public static final Set<String> CURRENT_DESCRIPTOR_NAMES =
      Set.of(
          "operate-batch-operation-1.0.0_",
          "operate-decision-8.3.0_",
          "operate-decision-instance-8.3.0_",
          "operate-decision-requirements-8.3.0_",
          "operate-event-8.3.0_",
          "operate-flownode-instance-8.3.1_",
          "operate-incident-8.3.1_",
          "operate-job-8.6.0_",
          "operate-list-view-8.3.0_",
          "operate-message-8.5.0_",
          "operate-metadata-8.8.0_",
          "operate-operation-8.4.1_",
          "operate-post-importer-queue-8.3.0_",
          "operate-process-8.3.0_",
          "operate-sequence-flow-8.3.0_",
          "operate-variable-8.3.0_",
          "tasklist-draft-task-variable-8.3.0_",
          "tasklist-form-8.4.0_",
          "tasklist-task-8.8.0_",
          "tasklist-task-variable-8.3.0_");

  /** Streams that {@code migrate} deletes; any other with a pre-8 backing index is unknown. */
  private static final String DELETABLE_STREAM = "ilm-history-5";

  private static final String DELETABLE_STREAM_PREFIX = ".logs-deprecation.";

  private static final String OPTIMIZE_PREFIX = "optimize-";
  private static final String OPTIMIZE_PROCESS_INSTANCE_PREFIX = "optimize-process-instance-";
  private static final String OPERATE_PREFIX = "operate-";
  private static final String TASKLIST_PREFIX = "tasklist-";
  private static final String ZEEBE_RECORD_PREFIX = "zeebe-record-";
  private static final String ANALYTICS_STATE = "analytics_state";

  public Classification classify(final IndexInfo index) {
    if (index.unreadable()) {
      return new Classification(index, Action.BLOCKED, null);
    }
    if (index.system()) {
      return new Classification(index, Action.SYSTEM, Group.OPTIMIZE);
    }

    final var name = index.name();

    if (name.startsWith(OPTIMIZE_PROCESS_INSTANCE_PREFIX) && index.empty()) {
      return new Classification(index, Action.DELETE, Group.OPTIMIZE);
    }
    if (name.startsWith(OPTIMIZE_PREFIX)) {
      return new Classification(index, Action.COPY, Group.OPTIMIZE);
    }
    if (name.equals(ANALYTICS_STATE) || name.startsWith(ZEEBE_RECORD_PREFIX)) {
      return new Classification(index, Action.COPY, Group.OC);
    }
    if (CLEANUP_LIST.contains(name)) {
      return new Classification(index, Action.DELETE, Group.OC);
    }
    if (name.startsWith(OPERATE_PREFIX) || name.startsWith(TASKLIST_PREFIX)) {
      return classifyOcName(index, name);
    }
    return new Classification(index, Action.BLOCKED, null);
  }

  public boolean isDeletableStream(final String name) {
    return DELETABLE_STREAM.equals(name) || name.startsWith(DELETABLE_STREAM_PREFIX);
  }

  /** The group a migration of the named index belongs to, or null when no group owns the name. */
  public @Nullable Group groupOf(final String name) {
    if (name.startsWith(OPTIMIZE_PREFIX)) {
      return Group.OPTIMIZE;
    }
    return name.equals(ANALYTICS_STATE)
            || name.startsWith(ZEEBE_RECORD_PREFIX)
            || name.startsWith(OPERATE_PREFIX)
            || name.startsWith(TASKLIST_PREFIX)
        ? Group.OC
        : null;
  }

  private static Classification classifyOcName(final IndexInfo index, final String name) {
    if (CURRENT_DESCRIPTOR_NAMES.stream().anyMatch(name::startsWith)) {
      return new Classification(index, Action.COPY, Group.OC);
    }
    // a non-empty one without alias is a leftover of a failed or skipped Operate/Tasklist migration
    if (index.empty()) {
      return new Classification(index, Action.DELETE, Group.OC);
    }
    return index.aliased()
        ? new Classification(index, Action.COPY, Group.OC)
        : new Classification(index, Action.BLOCKED, null);
  }

  public record Classification(IndexInfo index, Action action, @Nullable Group group) {}

  public enum Action {
    COPY,
    DELETE,
    /**
     * A system index or data-stream backing index: {@code migrate} has Elasticsearch migrate it
     * ({@code _migration/system_features}) or deletes its stream.
     */
    SYSTEM,
    /** {@code unknown_index}: no rule covers it and ES 9 would not start with it. */
    BLOCKED
  }
}

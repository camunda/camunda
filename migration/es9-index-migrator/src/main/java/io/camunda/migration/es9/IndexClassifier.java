/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import java.util.Set;
import java.util.function.Predicate;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Decides what {@code migrate} will do with a pre-8 index; the first matching rule wins. */
@NullMarked
final class IndexClassifier {

  /** Names of the apps' own {@code SchemaCleanup}; all undated and safe to delete when pre-8. */
  static final Set<String> CLEANUP_LIST =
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

  enum Action {
    COPY,
    DELETE,
    /**
     * A system index or data-stream backing index: {@code migrate} neither copies nor deletes it
     * but has Elasticsearch migrate it ({@code _migration/system_features}) or deletes its stream.
     */
    SYSTEM,
    /** {@code unknown_index}: no rule covers it and ES 9 would not start with it. */
    BLOCKED
  }

  record Classification(IndexInfo index, Action action, @Nullable Group group) {}

  private final Predicate<String> currentDescriptorName;

  /**
   * @param currentDescriptorName whether a name is one the brokers' version still uses; any other
   *     {@code operate-*}/{@code tasklist-*} name is out of date
   */
  IndexClassifier(final Predicate<String> currentDescriptorName) {
    this.currentDescriptorName = currentDescriptorName;
  }

  Classification classify(final IndexInfo index) {
    final var name = index.name();
    if (name.startsWith(".")) {
      return new Classification(index, Action.SYSTEM, Group.OPTIMIZE);
    }
    if (name.startsWith("optimize-process-instance-") && index.empty()) {
      return new Classification(index, Action.DELETE, Group.OPTIMIZE);
    }
    if (name.startsWith("optimize-")) {
      return new Classification(index, Action.COPY, Group.OPTIMIZE);
    }
    if (name.equals("analytics_state") || name.startsWith("zeebe-record-")) {
      return new Classification(index, Action.COPY, Group.OC);
    }
    if (CLEANUP_LIST.contains(name)) {
      return new Classification(index, Action.DELETE, Group.OC);
    }
    if (name.startsWith("operate-") || name.startsWith("tasklist-")) {
      return classifyOcName(index);
    }
    return new Classification(index, Action.BLOCKED, null);
  }

  private Classification classifyOcName(final IndexInfo index) {
    if (currentDescriptorName.test(index.name())) {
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
}

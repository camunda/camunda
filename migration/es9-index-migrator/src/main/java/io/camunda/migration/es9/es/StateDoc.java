/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The one document in {@code es9-migration-state}: the fencing token and the Job's persistent
 * state.
 *
 * @param token random value of the pod that last acquired the document
 * @param job UID of the Kubernetes Job that last acquired it; an {@code outcome} of another Job is
 *     stale
 * @param outcome {@code running}, {@code done} or {@code failed:<reason>} of {@code job}
 * @param hold the HOLD reason, if one is set; persists across Jobs
 * @param redo automatic redo count per index; cleared by each new Job
 */
@NullMarked
public record StateDoc(
    String token, String job, String outcome, @Nullable String hold, Map<String, Integer> redo) {

  public static final String RUNNING = "running";
  public static final String DONE = "done";

  public static StateDoc fresh(final String token, final String job, final @Nullable String hold) {
    return new StateDoc(token, job, RUNNING, hold, Map.of());
  }

  public StateDoc withOutcome(final String newOutcome) {
    return new StateDoc(token, job, newOutcome, hold, redo);
  }

  public StateDoc withHold(final String reason) {
    return new StateDoc(token, job, outcome, reason, redo);
  }

  /** The document with one more automatic redo counted for the index. */
  public StateDoc withRedoOf(final String index) {
    final var counts = new HashMap<>(redo);
    counts.merge(index, 1, Integer::sum);
    return new StateDoc(token, job, outcome, hold, Map.copyOf(counts));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.util.List;
import java.util.function.Supplier;

/**
 * Repeats the removal of {@code enrichedAt} until it reaches every run, for the Elasticsearch and
 * OpenSearch writers.
 *
 * <p>An update-by-query that hits a version conflict, fails on some runs or times out returns
 * normally and leaves those runs as they were. A run written since the last refresh conflicts at
 * each attempt: update-by-query reads the searchable version, and it refreshes only the indices it
 * changed, so it refreshes nothing when every run conflicted. The index is therefore refreshed
 * before each repeat.
 */
public final class AgentRunEnrichmentRemoval {

  /** How often the removal is tried before it fails. */
  public static final int MAX_ATTEMPTS = 3;

  private AgentRunEnrichmentRemoval() {}

  /**
   * Runs {@code attempt} until it reaches every run, at most {@link #MAX_ATTEMPTS} times, and runs
   * {@code refresh} before each repeat.
   *
   * @throws OptimizeRuntimeException when the last attempt still did not reach every run
   */
  public static void removeWithRetries(final Supplier<Attempt> attempt, final Runnable refresh) {
    Attempt last = attempt.get();
    for (int done = 1; done < MAX_ATTEMPTS && !last.reachedEveryRun(); done++) {
      refresh.run();
      last = attempt.get();
    }
    if (!last.reachedEveryRun()) {
      throw new OptimizeRuntimeException(
          String.format(
              "Could not remove the enrichment of agent runs in %d attempts. Last attempt: %s",
              MAX_ATTEMPTS, last.describe()));
    }
  }

  /**
   * What one update-by-query left undone.
   *
   * @param versionConflicts runs that changed since update-by-query read them
   * @param failures the reasons of runs that could not be written
   * @param timedOut whether the request stopped before it reached every run
   */
  public record Attempt(long versionConflicts, List<String> failures, boolean timedOut) {

    public boolean reachedEveryRun() {
      return versionConflicts == 0 && failures.isEmpty() && !timedOut;
    }

    String describe() {
      return String.format(
          "%d version conflicts, %d failures %s, timed out: %s",
          versionConflicts, failures.size(), failures, timedOut);
    }
  }
}

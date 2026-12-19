/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import io.camunda.migration.es9.es.StateStore.WriteResult;
import java.io.IOException;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Lets a pod act only while it still holds the token of the {@link StateStore}: every check
 * re-reads the document and throws {@link SupersededException} when another pod has taken over.
 */
@NullMarked
public final class Fence {

  private final StateStore store;
  private final String job;

  public Fence(final StateStore store, final String job) {
    this.store = store;
    this.job = job;
  }

  /** Re-reads the document; call it immediately before an action that must not run when stale. */
  public StateDoc state() throws IOException {
    final var current = store.read();
    if (current.isPresent() && !store.isSuperseded()) {
      return current.get();
    }
    throw superseded(current.map(StateDoc::job).orElse(null));
  }

  public void check() throws IOException {
    state();
  }

  /** Writes the document {@code change} produces, see {@link StateStore#write}. */
  public StateDoc write(final UnaryOperator<StateDoc> change) throws IOException {
    return switch (store.write(change)) {
      case WriteResult.Written(final var doc) -> doc;
      case WriteResult.Superseded(final var holder) ->
          throw superseded(holder == null ? null : holder.job());
    };
  }

  /** Deletes the document at the end of the run, see {@link StateStore#delete}. */
  public void delete() {
    store.delete();
  }

  private SupersededException superseded(final @Nullable String holderJob) {
    final var same = holderJob == null || holderJob.equals(job);
    return new SupersededException(
        same,
        holderJob == null
            ? "the state document is missing"
            : "the state document is held by another pod of job " + holderJob);
  }
}

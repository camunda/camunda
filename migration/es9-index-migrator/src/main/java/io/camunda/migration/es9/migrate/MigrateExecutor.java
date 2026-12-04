/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.model.Group;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rewrites the pre-8 indices of one group; for now it only deletes what needs no copy. */
@NullMarked
public final class MigrateExecutor {

  private static final Logger LOG = LoggerFactory.getLogger(MigrateExecutor.class);

  private final ClusterInspector inspector;
  private final IndexDeleter deleter;
  private final IndexClassifier classifier;

  public MigrateExecutor(
      final ClusterInspector inspector,
      final IndexDeleter deleter,
      final IndexClassifier classifier) {
    this.inspector = inspector;
    this.deleter = deleter;
    this.classifier = classifier;
  }

  public ModeResult run(final Group group) throws IOException {
    final var classified = classify();
    final var cleanupResult = cleanup(group, classified);
    if (!cleanupResult.unknownStreams().isEmpty()) {
      final var streams = String.join(", ", cleanupResult.unknownStreams());
      return new ModeResult.NeedsHumanUnclean(
          ReasonCode.UNKNOWN_INDEX.with("data stream " + streams));
    }
    return new ModeResult.Done();
  }

  List<Classification> classify() throws IOException {
    return inspector.pre8Indices().stream().map(classifier::classify).toList();
  }

  /**
   * Deletes the pre-8 indices that the classifier marks for deletion in the group and, in the
   * optimize group, the old data streams. Only pre-8 indices are ever listed, so a post-8 index is
   * never touched, and nothing is deleted that the classifier does not mark.
   */
  CleanupResult cleanup(final Group group, final List<Classification> classified)
      throws IOException {
    final var indices = new ArrayList<String>();
    for (final var c : classified) {
      if (c.action() == Action.DELETE && c.group() == group) {
        deleter.deleteIndex(c.index().name());
        indices.add(c.index().name());
      }
    }

    final var streams = new ArrayList<String>();
    final var unknownStreams = new TreeSet<String>();
    if (group == Group.OPTIMIZE) {
      final var backing =
          classified.stream()
              .filter(c -> c.action() == Action.SYSTEM)
              .map(c -> c.index().name())
              .collect(Collectors.toSet());
      for (final var stream : new TreeSet<>(inspector.streamsWithPre8Backing(backing))) {
        if (classifier.isDeletableStream(stream)) {
          deleter.deleteDataStream(stream);
          streams.add(stream);
        } else {
          LOG.error("data stream {} has a pre-8 backing index and no rule covers it", stream);
          unknownStreams.add(stream);
        }
      }
    }
    LOG.info(
        "cleanup of group {} deleted indices {} and data streams {}, left unknown streams {}",
        group.id(),
        indices,
        streams,
        unknownStreams);
    return new CleanupResult(indices, streams, unknownStreams);
  }

  /** What {@link #cleanup} did: names it deleted and the streams it left alone as unknown. */
  record CleanupResult(List<String> indices, List<String> streams, Set<String> unknownStreams) {}
}

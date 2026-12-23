/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.tasks.ListResponse;
import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.NullMarked;

/**
 * The {@code X-Opaque-Id} the migrator sets on the reindex tasks it starts, and the listing of
 * tasks that tells them from the ones of others.
 */
@NullMarked
final class TaskLister {

  static final String OPAQUE_ID_HEADER = "X-Opaque-Id";
  static final String OPAQUE_ID_PREFIX = "es9-migration-";

  private TaskLister() {}

  static String opaqueId(final String source) {
    return OPAQUE_ID_PREFIX + source;
  }

  /**
   * Lists the tasks of the given actions, each through the {@link Retrier}.
   *
   * @throws IOException when the listing has node or task failures, because it may miss a task, and
   *     a missed task is a missed writer
   */
  static ListResponse list(
      final ElasticsearchClient client,
      final Retrier retrier,
      final String operation,
      final String... actions)
      throws IOException {
    return retrier.call(
        operation,
        () -> {
          final var listing = client.tasks().list(l -> l.actions(List.of(actions)).detailed(false));
          if (!listing.nodeFailures().isEmpty() || !listing.taskFailures().isEmpty()) {
            throw new IOException(
                "the task listing is incomplete, node failures: "
                    + listing.nodeFailures()
                    + ", task failures: "
                    + listing.taskFailures());
          }
          return listing;
        });
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import io.camunda.migration.es9.MigratorSettings;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.Waiter;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Waits until nothing in Elasticsearch can get in the way of the deletes and the copy: a running
 * snapshot makes Elasticsearch refuse to delete an index, and a reindex or by-query task that a
 * stopped app left behind still writes to an index.
 */
@NullMarked
public final class Quiescence {

  private static final Logger LOG = LoggerFactory.getLogger(Quiescence.class);
  private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(5);

  private final ClusterInspector inspector;
  private final Duration timeout;
  private final Waiter waiter;

  public Quiescence(final ClusterInspector inspector, final MigratorSettings settings) {
    this(inspector, settings.quiescenceTimeout(), Waiter.real(DEFAULT_POLL_INTERVAL));
  }

  Quiescence(final ClusterInspector inspector, final Duration timeout, final Waiter waiter) {
    this.inspector = inspector;
    this.timeout = timeout;
    this.waiter = waiter;
  }

  /**
   * @return empty once nothing runs, or what still ran when the timeout was spent, or that the
   *     cluster cannot be read because of a client error that no retry can change, such as a
   *     missing privilege
   */
  public Optional<String> await() throws IOException {
    try {
      return waiter.await(timeout, this::busy).map(busy -> busy + " still after " + timeout);
    } catch (final IOException | RuntimeException e) {
      if (!Retrier.isNonRetryableClientError(e)) {
        throw e;
      }
      LOG.error("Elasticsearch rejected a read of the cluster state", e);
      return Optional.of("the cluster state cannot be read: " + e.getMessage());
    }
  }

  private Optional<String> busy() throws IOException {
    final var snapshots = inspector.runningSnapshots();
    if (!snapshots.isEmpty()) {
      return Optional.of("snapshots " + snapshots);
    }
    final var tasks = inspector.foreignWriteTasks();
    return tasks.isEmpty() ? Optional.empty() : Optional.of("tasks " + tasks);
  }
}

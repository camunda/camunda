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
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Clock;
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
  private final Duration pollInterval;
  private final Clock clock;

  public Quiescence(final ClusterInspector inspector, final MigratorSettings settings) {
    this(inspector, settings.quiescenceTimeout(), DEFAULT_POLL_INTERVAL, Clock.systemUTC());
  }

  Quiescence(
      final ClusterInspector inspector,
      final Duration timeout,
      final Duration pollInterval,
      final Clock clock) {
    this.inspector = inspector;
    this.timeout = timeout;
    this.pollInterval = pollInterval;
    this.clock = clock;
  }

  /**
   * @return empty once nothing runs, or what still ran when the timeout was spent
   */
  public Optional<String> await() throws IOException {
    final var deadline = clock.instant().plus(timeout);
    while (true) {
      final var busy = busy();
      if (busy.isEmpty()) {
        return Optional.empty();
      }
      if (!clock.instant().isBefore(deadline)) {
        return Optional.of(busy.get() + " still after " + timeout);
      }
      LOG.info("waiting for {}", busy.get());
      sleep();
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

  private void sleep() throws InterruptedIOException {
    try {
      Thread.sleep(pollInterval.toMillis());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted while waiting for quiescence");
    }
  }
}

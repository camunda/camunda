/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.migration.GetFeatureUpgradeStatusResponse;
import co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus;
import io.camunda.migration.es9.MigratorSettings;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Migrates the system indices, such as {@code .tasks}, with {@code POST
 * _migration/system_features}. They are never copied or deleted directly.
 */
@NullMarked
public final class SystemFeatureMigrator {

  private static final Logger LOG = LoggerFactory.getLogger(SystemFeatureMigrator.class);
  private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);

  private final ElasticsearchClient client;
  private final Retrier retrier;
  private final Duration timeout;
  private final Waiter waiter;

  public SystemFeatureMigrator(
      final ElasticsearchClient client, final Retrier retrier, final MigratorSettings settings) {
    this(client, retrier, settings.systemFeaturesTimeout(), Waiter.real(POLL_INTERVAL));
  }

  SystemFeatureMigrator(
      final ElasticsearchClient client,
      final Retrier retrier,
      final Duration timeout,
      final Waiter waiter) {
    this.client = client;
    this.retrier = retrier;
    this.timeout = timeout;
    this.waiter = waiter;
  }

  /**
   * Whether a migration of the system indices is running now or ended in an error, for example one
   * a dead pod started. In both cases the system indices may not be usable yet. A status that
   * cannot be read, because of a client error that no retry can change, counts as unfinished too.
   */
  public boolean isUnfinished() throws IOException {
    try {
      final var status =
          retrier
              .call("read the system features", () -> client.migration().getFeatureUpgradeStatus())
              .migrationStatus();
      return status == MigrationStatus.InProgress || status == MigrationStatus.Error;
    } catch (final IOException | RuntimeException e) {
      if (!Retrier.isNonRetryableClientError(e)) {
        throw e;
      }
      LOG.error("Elasticsearch rejected the request to read the system features", e);
      return true;
    }
  }

  /**
   * Waits for a running migration, starts one if anything is left to migrate (also after an {@code
   * ERROR} that a human may have fixed since), and waits until it is finished.
   */
  public Outcome migrate() throws IOException {
    try {
      return migrateAndWait();
    } catch (final IOException | RuntimeException e) {
      if (!Retrier.isNonRetryableClientError(e)) {
        throw e;
      }
      // a retry of the Job would fail the same way, after the indices of the group were copied
      LOG.error("Elasticsearch rejected a request for the migration of the system features", e);
      return Outcome.ERROR;
    }
  }

  private Outcome migrateAndWait() throws IOException {
    final var before = awaitStatusOtherThan(Set.of(MigrationStatus.InProgress));
    if (before.isEmpty()) {
      return Outcome.TIMEOUT;
    }
    if (before.get() == MigrationStatus.NoMigrationNeeded) {
      return Outcome.DONE;
    }

    final var response =
        retrier.callNonIdempotent(
            "start the migration of the system features",
            () -> client.migration().postFeatureUpgrade());
    if (!response.accepted()) {
      LOG.error("Elasticsearch did not accept the migration of the system features: {}", response);
      return Outcome.ERROR;
    }

    // right after the post the status can still be MIGRATION_NEEDED, before it turns IN_PROGRESS
    final var after =
        awaitStatusOtherThan(Set.of(MigrationStatus.InProgress, MigrationStatus.MigrationNeeded));
    return after
        .map(
            migrationStatus ->
                migrationStatus == MigrationStatus.NoMigrationNeeded ? Outcome.DONE : Outcome.ERROR)
        .orElse(Outcome.TIMEOUT);
  }

  /**
   * @return the first status that is not one of the pending ones, or empty at the timeout. The
   *     status of each feature is logged when the wait ends in a timeout or in an error, so that a
   *     human can see which one is stuck.
   */
  private Optional<MigrationStatus> awaitStatusOtherThan(final Set<MigrationStatus> pending)
      throws IOException {
    final var last = new AtomicReference<@Nullable GetFeatureUpgradeStatusResponse>();
    final var stillPending =
        waiter.await(
            timeout,
            () -> {
              final var response =
                  retrier.call(
                      "read the system features",
                      () -> client.migration().getFeatureUpgradeStatus());
              last.set(response);
              final var status = response.migrationStatus();
              return pending.contains(status)
                  ? Optional.of("the system features are " + status.jsonValue())
                  : Optional.empty();
            });
    // the probe ran at least once, so a response was read
    final var response = Objects.requireNonNull(last.get());
    if (stillPending.isPresent()) {
      LOG.error("{} after {}, {}", stillPending.get(), timeout, featureStatuses(response));
      return Optional.empty();
    }
    if (response.migrationStatus() == MigrationStatus.Error) {
      LOG.error("the migration of the system features failed, {}", featureStatuses(response));
    }
    return Optional.of(response.migrationStatus());
  }

  private static String featureStatuses(final GetFeatureUpgradeStatusResponse response) {
    return response.features().stream()
        .map(f -> f.featureName() + "=" + f.migrationStatus().jsonValue())
        .collect(Collectors.joining(", ", "features: ", ""));
  }

  public enum Outcome {
    /** Nothing is left to migrate. */
    DONE,
    /** Elasticsearch refused the migration or reports an error; a human has to look. */
    ERROR,
    /** The migration did not finish within the bound. */
    TIMEOUT
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus.Error;
import static co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus.InProgress;
import static co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus.MigrationNeeded;
import static co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus.NoMigrationNeeded;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch.migration.ElasticsearchMigrationClient;
import co.elastic.clients.elasticsearch.migration.GetFeatureUpgradeStatusResponse;
import co.elastic.clients.elasticsearch.migration.PostFeatureUpgradeResponse;
import co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationFeature;
import co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus;
import io.camunda.migration.es9.es.SystemFeatureMigrator.Outcome;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class SystemFeatureMigratorTest {

  private final ElasticsearchClient client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);
  private final ElasticsearchMigrationClient migrationClient = client.migration();
  private final FakeTime time = new FakeTime();
  private final SystemFeatureMigrator migration =
      new SystemFeatureMigrator(
          client,
          new Retrier(),
          Duration.ofSeconds(3),
          new Waiter(Duration.ofSeconds(1), time, time));

  /** The statuses that consecutive reads return; the last one repeats. */
  private void statuses(final MigrationStatus first, final MigrationStatus... more)
      throws IOException {
    final var responses = new ArrayList<GetFeatureUpgradeStatusResponse>();
    for (final var status : Stream.concat(Stream.of(first), Stream.of(more)).toList()) {
      responses.add(response(status));
    }
    when(migrationClient.getFeatureUpgradeStatus())
        .thenReturn(
            responses.getFirst(),
            responses.subList(1, responses.size()).toArray(GetFeatureUpgradeStatusResponse[]::new));
  }

  private static GetFeatureUpgradeStatusResponse response(final MigrationStatus status) {
    final var response = mock(GetFeatureUpgradeStatusResponse.class);
    when(response.migrationStatus()).thenReturn(status);
    final var feature = mock(MigrationFeature.class);
    when(feature.featureName()).thenReturn("tasks");
    when(feature.migrationStatus()).thenReturn(status);
    when(response.features()).thenReturn(List.of(feature));
    return response;
  }

  private static ElasticsearchException failure(final int status) {
    final var response =
        ErrorResponse.of(r -> r.status(status).error(e -> e.type("some_exception").reason("x")));
    return new ElasticsearchException("endpoint", response);
  }

  private void postAccepted(final boolean accepted) throws IOException {
    final var response = mock(PostFeatureUpgradeResponse.class);
    when(response.accepted()).thenReturn(accepted);
    when(migrationClient.postFeatureUpgrade()).thenReturn(response);
  }

  @Test
  void shouldTellThatAMigrationIsUnfinishedOnlyWhileItIsInProgressOrFailed() throws IOException {
    // given
    statuses(InProgress, Error, MigrationNeeded, NoMigrationNeeded);

    // when / then
    assertThat(migration.isUnfinished()).isTrue();
    assertThat(migration.isUnfinished()).isTrue();
    assertThat(migration.isUnfinished()).isFalse();
    assertThat(migration.isUnfinished()).isFalse();
  }

  @Test
  void shouldCountAStatusThatCannotBeReadForGoodAsUnfinished() throws IOException {
    // given: for example a missing privilege
    when(migrationClient.getFeatureUpgradeStatus()).thenThrow(failure(403));

    // when / then
    assertThat(migration.isUnfinished()).isTrue();
  }

  @Test
  void shouldNotHideAnUnexpectedFailureOfTheStatusReadOfTheUnfinishedCheck() throws IOException {
    // given
    when(migrationClient.getFeatureUpgradeStatus()).thenThrow(failure(500));

    // when / then
    assertThatThrownBy(migration::isUnfinished).isInstanceOf(ElasticsearchException.class);
  }

  @Test
  void shouldStartNothingWhenNoMigrationIsNeeded() throws IOException {
    // given
    statuses(NoMigrationNeeded);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    verify(migrationClient, never()).postFeatureUpgrade();
    verify(migrationClient, times(1)).getFeatureUpgradeStatus();
  }

  @Test
  void shouldStartTheMigrationAndWaitUntilNothingIsLeft() throws IOException {
    // given: right after the post the status can still be MIGRATION_NEEDED
    statuses(MigrationNeeded, MigrationNeeded, InProgress, InProgress, NoMigrationNeeded);
    postAccepted(true);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    verify(migrationClient, times(1)).postFeatureUpgrade();
    verify(migrationClient, times(5)).getFeatureUpgradeStatus();
  }

  @Test
  void shouldWaitForARunningMigrationBeforeLookingAtTheStatus() throws IOException {
    // given
    statuses(InProgress, InProgress, NoMigrationNeeded);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    verify(migrationClient, never()).postFeatureUpgrade();
    verify(migrationClient, times(3)).getFeatureUpgradeStatus();
  }

  @Test
  void shouldStartAgainWhenTheStatusIsErrorAtTheStart() throws IOException {
    // given: a human fixed the cause since the error
    statuses(Error, NoMigrationNeeded);
    postAccepted(true);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    verify(migrationClient, times(1)).postFeatureUpgrade();
  }

  @Test
  void shouldReportAnErrorAfterTheMigrationWasStarted() throws IOException {
    // given
    statuses(MigrationNeeded, InProgress, Error);
    postAccepted(true);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.ERROR);
  }

  @Test
  void shouldReportAnErrorOnANonRetryableClientErrorOfTheMigrationRequest() throws IOException {
    // given: for example a missing privilege
    statuses(MigrationNeeded);
    when(migrationClient.postFeatureUpgrade()).thenThrow(failure(403));

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.ERROR);
  }

  @Test
  void shouldReportAnErrorWhenTheStatusCannotBeReadForGood() throws IOException {
    // given: for example a missing privilege, after Elasticsearch accepted the migration
    final var needed = response(MigrationNeeded);
    when(migrationClient.getFeatureUpgradeStatus()).thenReturn(needed).thenThrow(failure(403));
    postAccepted(true);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.ERROR);
  }

  @Test
  void shouldNotHideAnUnexpectedFailureOfTheMigrationRequest() throws IOException {
    // given
    statuses(MigrationNeeded);
    when(migrationClient.postFeatureUpgrade()).thenThrow(failure(500));

    // when / then
    assertThatThrownBy(migration::migrate).isInstanceOf(ElasticsearchException.class);
  }

  @Test
  void shouldReportAnErrorWhenElasticsearchDoesNotAcceptTheMigration() throws IOException {
    // given
    statuses(MigrationNeeded);
    postAccepted(false);

    // when
    final var outcome = migration.migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.ERROR);
    verify(migrationClient, times(1)).getFeatureUpgradeStatus();
  }

  @Test
  void shouldTimeOutWhenARunningMigrationDoesNotEnd() throws IOException {
    // given
    statuses(InProgress);

    // when
    final var outcome = migration.migrate();

    // then: polls at 0 s, 1 s, 2 s and 3 s, and nothing is started
    assertThat(outcome).isEqualTo(Outcome.TIMEOUT);
    verify(migrationClient, times(4)).getFeatureUpgradeStatus();
    verify(migrationClient, never()).postFeatureUpgrade();
  }

  @Test
  void shouldTimeOutWhenTheStartedMigrationDoesNotEnd() throws IOException {
    // given
    statuses(MigrationNeeded, InProgress);
    postAccepted(true);

    // when
    final var outcome = migration.migrate();

    // then: one read before the post, then a full bound of its own
    assertThat(outcome).isEqualTo(Outcome.TIMEOUT);
    verify(migrationClient, times(1 + 4)).getFeatureUpgradeStatus();
  }
}

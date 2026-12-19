/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.es.SystemFeatureMigrator.Outcome;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class Es9SystemFeatureMigratorIT extends Es7MigratedClusterIT {

  private static final String SYSTEM_INDEX = ".tasks";

  @BeforeAll
  static void createPre8SystemIndexOnEs7ThenStartEs8(@TempDir final Path repository)
      throws Exception {
    start(new Fixtures(Map.of(SYSTEM_INDEX, "{}"), List.of(), SYSTEM_INDEX), repository);
  }

  @Test
  void shouldMigrateAPre8SystemIndexAndLeaveNothingToMigrate() throws Exception {
    // given
    restore(SYSTEM_INDEX);
    assertThat(status()).isEqualTo(MigrationStatus.MigrationNeeded);

    // when
    final var outcome = migrator().migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    assertThat(status()).isEqualTo(MigrationStatus.NoMigrationNeeded);
  }

  @Test
  void shouldDoNothingWhenNoSystemIndexNeedsMigration() throws Exception {
    // given: either nothing was restored, or an earlier test migrated what it restored
    assertThat(status()).isNotEqualTo(MigrationStatus.InProgress);

    // when
    final var outcome = migrator().migrate();

    // then
    assertThat(outcome).isEqualTo(Outcome.DONE);
    assertThat(status()).isEqualTo(MigrationStatus.NoMigrationNeeded);
  }

  private static SystemFeatureMigrator migrator() {
    return new SystemFeatureMigrator(client, new Retrier(), settings(Map.of()));
  }

  private static MigrationStatus status() throws IOException {
    return client.migration().getFeatureUpgradeStatus().migrationStatus();
  }
}

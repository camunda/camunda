/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.state.migration.DbMigrator.MigrationsPerformed;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.stream.impl.ClusterContextImpl;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A binary must open state that the next minor marked with its version, as long as that minor's
 * behavior version is not committed: this is what makes a rollback to the previous minor possible.
 * The marker and the committed cluster behavior are written to a real state.
 */
@ExtendWith(ProcessingStateExtension.class)
final class DbMigratorNewerVersionMarkerTest {

  private MutableProcessingState processingState;
  private MigrationTask migrationTask;

  @BeforeEach
  void setUp() {
    migrationTask = mock(MigrationTask.class);
    when(migrationTask.getIdentifier()).thenReturn("task");
    when(migrationTask.needsToRun(any())).thenReturn(true);
  }

  @Test
  void shouldOpenStateOfNextMinorWhileItsBehaviorVersionIsNotCommitted() {
    // given
    markStateAsMigratedBy("8.12.0");

    // when
    final var migrationsPerformed = migrator(true, "8.11.1").runMigrations();

    // then
    assertThat(migrationsPerformed)
        .as("state of the next minor is opened without running migrations")
        .isEqualTo(MigrationsPerformed.none());
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("the version marker of the next minor is kept")
        .isEqualTo("8.12.0");
  }

  @Test
  void shouldOpenStateOfNextMinorWhenOnlyTheRunningVersionIsCommitted() {
    // given
    markStateAsMigratedBy("8.12.1");
    markBehaviorVersionAsCommitted("8.11.2");

    // when
    final var migrationsPerformed = migrator(true, "8.11.2").runMigrations();

    // then
    assertThat(migrationsPerformed)
        .as("state of the next minor is opened without running migrations")
        .isEqualTo(MigrationsPerformed.none());
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("the version marker of the next minor is kept")
        .isEqualTo("8.12.1");
  }

  @Test
  void shouldRefuseStateOfNextMinorOnceItsBehaviorVersionIsCommitted() {
    // given
    markStateAsMigratedBy("8.12.0");
    markBehaviorVersionAsCommitted("8.12.0");
    final var migrator = migrator(true, "8.11.1");

    // when + then
    assertThatThrownBy(migrator::runMigrations)
        .as("no rollback once the next minor's behavior version is committed")
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("MinorDowngrade")
        .hasMessageContaining("the behavior version 8.12.0 is committed");
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("refused state keeps its version marker")
        .isEqualTo("8.12.0");
  }

  @Test
  void shouldRefuseStateOfNextMinorWhenALaterPatchOfTheRunningMinorIsCommitted() {
    // given
    markStateAsMigratedBy("8.12.0");
    markBehaviorVersionAsCommitted("8.11.3");
    final var migrator = migrator(true, "8.11.1");

    // when + then
    assertThatThrownBy(migrator::runMigrations)
        .as("a committed later patch makes this binary a patch downgrade")
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("MinorDowngrade")
        .hasMessageContaining("the behavior version 8.11.3 is committed");
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("refused state keeps its version marker")
        .isEqualTo("8.12.0");
  }

  @Test
  void shouldRefuseStateOfASkippedMinor() {
    // given
    markStateAsMigratedBy("8.13.0");
    final var migrator = migrator(true, "8.11.1");

    // when + then
    assertThatThrownBy(migrator::runMigrations)
        .as("only the next minor is accepted, not a skipped one")
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("MinorDowngrade");
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("refused state keeps its version marker")
        .isEqualTo("8.13.0");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("otherDowngrades")
  void shouldRefuseOtherDowngradesAsBefore(
      final String marker, final String runningVersion, final String expectedMessage) {
    // given
    markStateAsMigratedBy(marker);
    final var migrator = migrator(true, runningVersion);

    // when + then
    assertThatThrownBy(migrator::runMigrations)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(expectedMessage);
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion()).as("refused state keeps its version marker").isEqualTo(marker);
  }

  @Test
  void shouldKeepTheMarkerOfTheNextMinorWithTheVersionCheckTurnedOff() {
    // given
    markStateAsMigratedBy("8.12.0");

    // when
    final var migrationsPerformed = migrator(false, "8.11.1").runMigrations();

    // then
    assertThat(migrationsPerformed)
        .as("state of the next minor is opened without running migrations")
        .isEqualTo(MigrationsPerformed.none());
    verify(migrationTask, never()).runMigration(any());
    assertThat(migratedByVersion())
        .as("the version marker of the next minor is kept")
        .isEqualTo("8.12.0");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedStatesOfNewerMinors")
  void shouldMigrateRefusedStateOfNewerMinorAsBeforeWithTheVersionCheckTurnedOff(
      final String marker, final String committedBehaviorVersion) {
    // given
    markStateAsMigratedBy(marker);
    if (!committedBehaviorVersion.isEmpty()) {
      markBehaviorVersionAsCommitted(committedBehaviorVersion);
    }

    // when
    final var migrationsPerformed = migrator(false, "8.11.1").runMigrations();

    // then
    assertThat(migrationsPerformed.versionChanged())
        .as("with the check off, migrations run on refused state as before")
        .isTrue();
    verify(migrationTask).runMigration(any());
    assertThat(migratedByVersion())
        .as("with the check off, the marker is overwritten as before")
        .isEqualTo("8.11.1");
  }

  private static Stream<Arguments> refusedStatesOfNewerMinors() {
    return Stream.of(
        Arguments.of(named("next minor, committed", "8.12.0"), "8.12.0"),
        Arguments.of(named("skipped minor, not committed", "8.13.0"), ""));
  }

  private static Stream<Arguments> otherDowngrades() {
    return Stream.of(
        Arguments.of(named("patch downgrade", "8.11.2"), "8.11.1", "PatchDowngrade"),
        Arguments.of(named("major downgrade", "9.0.0"), "8.11.1", "MajorDowngrade"),
        Arguments.of(
            named("pre-release marker of the next minor", "8.12.0-alpha1"),
            "8.11.1",
            "pre-release"),
        Arguments.of(
            named("pre-release binary on state of the next minor", "8.12.0"),
            "8.11.0-alpha3",
            "pre-release"));
  }

  private DbMigratorImpl migrator(
      final boolean versionCheckRestrictionEnabled, final String runningVersion) {
    return new DbMigratorImpl(
        versionCheckRestrictionEnabled,
        new MigrationTaskContextImpl(new ClusterContextImpl(1), processingState),
        List.of(migrationTask),
        runningVersion);
  }

  private void markStateAsMigratedBy(final String version) {
    processingState.getMigrationState().setMigratedByVersion(version);
  }

  private String migratedByVersion() {
    return processingState.getMigrationState().getMigratedByVersion();
  }

  private void markBehaviorVersionAsCommitted(final String version) {
    final var behaviorVersion = SemanticVersion.parse(version).orElseThrow();
    processingState
        .getClusterBehaviorState()
        .setCurrentClusterBehavior(
            ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(behaviorVersion)));
  }
}

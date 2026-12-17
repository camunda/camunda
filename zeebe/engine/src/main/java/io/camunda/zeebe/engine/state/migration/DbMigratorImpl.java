/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.migration;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.engine.state.migration.to_8_2.DecisionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_2.DecisionRequirementsMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyDecisionStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyJobStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyMessageStartEventSubscriptionStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyMessageStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyMessageSubscriptionStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyProcessMessageSubscriptionStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.MultiTenancyProcessStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_3.ProcessInstanceByProcessDefinitionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_4.MultiTenancySignalSubscriptionStateMigration;
import io.camunda.zeebe.engine.state.migration.to_8_5.ColumnFamilyPrefixCorrectionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_6.OrderedCommandDistributionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_7.EnsureRetriableDeploymentDistributionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_7.IdempotentCommandDistributionMigration;
import io.camunda.zeebe.engine.state.migration.to_8_8.PermissionStateCorrectionMigration;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.stream.api.ClusterContext;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck.CheckResult.Compatible;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck.CheckResult.Incompatible;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck.CheckResult.Indeterminate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@NullMarked
public class DbMigratorImpl implements DbMigrator {

  // add new migration tasks here, migrations are executed in the order they appear in the list
  public static final List<MigrationTask> MIGRATION_TASKS =
      List.of(
          new ProcessMessageSubscriptionSentTimeMigration(),
          new MessageSubscriptionSentTimeMigration(),
          new TemporaryVariableMigration(),
          new DecisionMigration(),
          new DecisionRequirementsMigration(),
          new ProcessInstanceByProcessDefinitionMigration(),
          new JobTimeoutCleanupMigration(),
          new JobBackoffCleanupMigration(),
          new MultiTenancyProcessStateMigration(),
          new MultiTenancyDecisionStateMigration(),
          new MultiTenancyMessageStateMigration(),
          new MultiTenancyMessageStartEventSubscriptionStateMigration(),
          new MultiTenancyMessageSubscriptionStateMigration(),
          new MultiTenancyProcessMessageSubscriptionStateMigration(),
          new MultiTenancyJobStateMigration(),
          new ColumnFamilyPrefixCorrectionMigration(),
          new MultiTenancySignalSubscriptionStateMigration(),
          new JobBackoffRestoreMigration(),
          new RoutingInfoInitializationMigration(),
          new OrderedCommandDistributionMigration(),
          new IdempotentCommandDistributionMigration(),
          new EnsureRetriableDeploymentDistributionMigration(),
          new PermissionStateCorrectionMigration());
  private static final Logger LOGGER =
      LoggerFactory.getLogger(DbMigratorImpl.class.getPackageName());
  private static final String NEXT_MINOR_STATE_ACCEPTED_MESSAGE =
      "{} has already run on this partition's state, and it is newer than this broker ({})."
          + " This is expected during a rolling upgrade or a rollback. This broker can run on it"
          + " because the cluster has not yet switched to the behavior of {}. Once it has,"
          + " versions older than {} can no longer open this state.";
  // Be mindful of https://github.com/camunda/camunda/issues/7248. In particular, that issue
  // should be solved first, before adding any migration that can take a long time
  private final MutableMigrationTaskContext migrationTaskContext;
  private final List<MigrationTask> migrationTasks;
  private final String currentVersion;
  private final boolean versionCheckRestrictionEnabled;

  private int skippedMigrations = 0;

  public DbMigratorImpl(
      final boolean versionCheckRestrictionEnabled,
      final ClusterContext clusterContext,
      final MutableProcessingState processingState,
      final @Nullable String version) {
    this(
        versionCheckRestrictionEnabled,
        new MigrationTaskContextImpl(clusterContext, processingState),
        MIGRATION_TASKS,
        version);
  }

  @VisibleForTesting
  public DbMigratorImpl(
      final boolean versionCheckRestrictionEnabled,
      final MutableMigrationTaskContext migrationTaskContext,
      final List<MigrationTask> migrationTasks,
      final @Nullable String currentVersion) {
    this.versionCheckRestrictionEnabled = versionCheckRestrictionEnabled;
    this.migrationTaskContext = migrationTaskContext;
    this.migrationTasks = migrationTasks;
    this.currentVersion = currentVersion != null ? currentVersion : VersionUtil.getVersion();
  }

  @Override
  public MigrationsPerformed runMigrations() {
    final var migratedByVersion =
        migrationTaskContext.processingState().getMigrationState().getMigratedByVersion();
    final var checkResult = VersionCompatibilityCheck.check(migratedByVersion, currentVersion);
    var initializationOnly = false;
    switch (checkResult) {
      case final Compatible.SameVersion same -> {
        LOGGER.trace("Snapshot is from the same version as the current version: {}", same);
        LOGGER.debug("No migrations to run, snapshot is the same as current version");
        return MigrationsPerformed.none();
      }
      case final Compatible compatible ->
          LOGGER.debug("Snapshot is compatible with current version: {}", compatible);

      case final Indeterminate.PreviousVersionUnknown unknown -> {
        LOGGER.trace(
            "Snapshot is from an unknown version, not checking compatibility with current version: {}",
            unknown);
        LOGGER.debug("Snapshot is empty, only initialization migrations will be run.");
        initializationOnly = true;
      }
      case final Indeterminate indeterminate ->
          LOGGER.warn(
              "Could not check compatibility of snapshot with current version: {}", indeterminate);

      case final Incompatible.UseOfPreReleaseVersion preRelease ->
          refuse("Cannot upgrade to or from a pre-release version: %s".formatted(preRelease));
      case final Incompatible.MinorDowngrade downgrade
          when isNextMinorStateBeforeBehaviorVersionCommit(downgrade) -> {
        final var newerMinor =
            "%d.%d".formatted(downgrade.from().major(), downgrade.from().minor());
        LOGGER.info(
            NEXT_MINOR_STATE_ACCEPTED_MESSAGE,
            downgrade.from(),
            downgrade.to(),
            newerMinor,
            newerMinor);
        return MigrationsPerformed.none();
      }
      case final Incompatible incompatible ->
          refuse(
              "Snapshot is not compatible with current version: %s%s"
                  .formatted(incompatible, describeNewerCommittedBehaviorVersion()));
    }
    logPreview(migrationTasks, initializationOnly);

    final var executedMigrations = runMigrations(initializationOnly);

    markMigrationsAsCompleted();
    logSummary(executedMigrations);

    return MigrationsPerformed.fromList(executedMigrations);
  }

  private List<MigrationTask> runMigrations(final boolean initializationOnly) {
    final var executedMigrations = new ArrayList<MigrationTask>();
    final var migrationsToRun =
        initializationOnly
            ? migrationTasks.stream().filter(MigrationTask::isInitialization).toList()
            : migrationTasks;
    for (int index = 1; index <= migrationsToRun.size(); index++) {
      // one based index looks nicer in logs
      final var migration = migrationsToRun.get(index - 1);
      final var executed = handleMigrationTask(migration, index, migrationsToRun.size());
      if (executed) {
        executedMigrations.add(migration);
      }
    }
    return executedMigrations;
  }

  /**
   * State that the next minor migrated is opened as long as that minor's behavior version is not
   * committed: after a rollback to this minor, and on a follower of this minor that installs a
   * snapshot of a newer leader during a rolling upgrade. Not committed means the committed behavior
   * version is not newer than this binary; nothing committed reads as {@link
   * ClusterBehavior#UNKNOWN_VERSION}. It is decided before {@link #versionCheckRestrictionEnabled}
   * applies, because the state is not incompatible: with the check turned off, migrations would run
   * on the newer state and overwrite its marker.
   */
  private boolean isNextMinorStateBeforeBehaviorVersionCommit(
      final Incompatible.MinorDowngrade downgrade) {
    return downgrade.from().minor() == downgrade.to().minor() + 1
        && committedBehaviorVersion().compareTo(downgrade.to()) <= 0;
  }

  private SemanticVersion committedBehaviorVersion() {
    return migrationTaskContext
        .processingState()
        .getClusterBehaviorState()
        .getCurrentClusterBehavior()
        .toClusterBehavior()
        .behaviorVersion();
  }

  /**
   * Names a committed behavior version newer than this binary, because it is why the state of a
   * newer minor is refused although the marker alone would allow a rollback.
   */
  private String describeNewerCommittedBehaviorVersion() {
    final var committedBehaviorVersion = committedBehaviorVersion();
    final var runningVersion = SemanticVersion.parse(currentVersion);
    if (runningVersion.isEmpty() || committedBehaviorVersion.compareTo(runningVersion.get()) <= 0) {
      return "";
    }
    return "; the behavior version %s is committed".formatted(committedBehaviorVersion);
  }

  private void refuse(final String errorMsg) {
    if (versionCheckRestrictionEnabled) {
      throw new IllegalStateException(errorMsg);
    }
    LOGGER.warn(
        "Detected issue with migration, but ignoring as configured. Details: '{}'", errorMsg);
  }

  private void markMigrationsAsCompleted() {
    migrationTaskContext.processingState().getMigrationState().setMigratedByVersion(currentVersion);
  }

  private void logPreview(
      final List<MigrationTask> migrationTasks, final boolean initializationOnly) {
    LOGGER.info(
        "Starting processing {} migration tasks (use LogLevel.DEBUG for more details) ... ",
        migrationTasks.size());
    LOGGER.debug(
        "Found {} migration tasks: {}",
        migrationTasks.size(),
        migrationTasks.stream()
            .filter(task -> !initializationOnly || task.isInitialization())
            .map(MigrationTask::getIdentifier)
            .collect(Collectors.joining(", ")));
  }

  private void logSummary(final List<MigrationTask> executedMigrations) {
    final var executedTasks = executedMigrations.size();
    final var totalTasks = executedTasks + skippedMigrations;

    LOGGER.info(
        "Completed processing of {}/{} migration tasks (use LogLevel.DEBUG for more details) ... ",
        executedTasks,
        totalTasks);
    LOGGER.debug(
        "Executed {} migration tasks ({} skipped out of {}): {}",
        executedTasks,
        skippedMigrations,
        totalTasks,
        executedMigrations.stream()
            .map(MigrationTask::getIdentifier)
            .collect(Collectors.joining(", ")));
    skippedMigrations = 0;
  }

  private boolean handleMigrationTask(
      final MigrationTask migrationTask, final int index, final int total) {
    if (migrationTask.needsToRun(migrationTaskContext)) {
      runMigration(migrationTask, index, total);
      return true;
    } else {
      logMigrationSkipped(migrationTask, index, total);
      return false;
    }
  }

  private void logMigrationSkipped(
      final MigrationTask migrationTask, final int index, final int total) {
    skippedMigrations++;
    LOGGER.debug(
        "Skipping {} migration ({}/{}). It was determined it does not need to run right now.",
        migrationTask.getIdentifier(),
        index,
        total);
  }

  private void runMigration(final MigrationTask migrationTask, final int index, final int total) {
    LOGGER.debug("Starting {} migration ({}/{})", migrationTask.getIdentifier(), index, total);
    final var startTime = System.currentTimeMillis();
    migrationTask.runMigration(migrationTaskContext);
    final var duration = System.currentTimeMillis() - startTime;

    LOGGER.debug(
        "Finished {} migration ({}/{}) in {} ms.",
        migrationTask.getIdentifier(),
        index,
        total,
        duration);
  }
}

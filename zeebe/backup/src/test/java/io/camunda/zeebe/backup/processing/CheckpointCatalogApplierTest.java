/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static io.camunda.zeebe.backup.processing.state.CheckpointState.NO_CHECKPOINT;
import static io.camunda.zeebe.protocol.record.value.management.CheckpointType.MANUAL_BACKUP;
import static io.camunda.zeebe.protocol.record.value.management.CheckpointType.MARKER;
import static io.camunda.zeebe.protocol.record.value.management.CheckpointType.SCHEDULED_BACKUP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.processing.CheckpointCatalogApplier.Cancelled;
import io.camunda.zeebe.backup.processing.CheckpointCatalogApplier.Confirmed;
import io.camunda.zeebe.backup.processing.CheckpointCatalogApplier.Created;
import io.camunda.zeebe.backup.processing.CheckpointCatalogApplier.Decision;
import io.camunda.zeebe.backup.processing.CheckpointCatalogApplier.Deleted;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated("Replay changes the JVM formatting locale")
final class CheckpointCatalogApplierTest {
  private static final LogId LOG = new LogId("cluster", "tenant", 2);
  private static final UUID HISTORY = new UUID(0, 1);

  @TempDir Path directory;
  private ZeebeDb<ZbColumnFamilies> db;
  private TransactionContext context;
  private CheckpointCatalogApplier applier;
  private DbCheckpointState checkpoints;
  private DbCheckpointMetadataState metadata;
  private DbBackupRangeState ranges;
  private DbBackupCatalog catalog;

  @BeforeEach
  void setup() {
    open("leader");
  }

  private void open(final String name) {
    db =
        new ZeebeRocksDbFactory<ZbColumnFamilies>(
                new RocksDbConfiguration(),
                new ConsistencyChecksSettings(true, true),
                new AccessMetricsConfiguration(Kind.NONE),
                SimpleMeterRegistry::new)
            .createDb(directory.resolve(name).toFile());
    context = db.createContext();
    applier = new CheckpointCatalogApplier(db, context, Set.of());
    checkpoints = new DbCheckpointState(db, context);
    metadata = new DbCheckpointMetadataState(db, context);
    ranges = new DbBackupRangeState(db, context);
    catalog = new DbBackupCatalog(db, context);
  }

  @AfterEach
  void close() throws Exception {
    db.close();
  }

  @Test
  void shouldRecoverTheSameDescriptorsAndRangesFromSnapshotAndFullReplay() throws Exception {
    // given: the snapshot includes an attempt that outlives its predecessor
    final var first = confirm(1, 15, 3, 2, 0);
    final var second = confirm(2, 25, 4, 3, 10);
    final var third = confirm(3, 121, 5, 4, 20);
    final Decision[] prefix = {create(1), first, create(2), second, create(3)};
    final Decision[] suffix = {new Deleted(119, 2), third};
    apply(prefix);
    assertThat(catalog.projection().live()).containsExactly(first.entry(), second.entry());
    assertThat(ranges.getAllRanges()).containsExactly(new BackupRange(1, 2));
    db.createSnapshot(directory.resolve("snapshot").toFile());

    // when / then
    final var expected =
        new Projection(LOG, HISTORY, 121, third.entry(), List.of(first.entry(), third.entry()));
    apply(suffix);
    assertRecovered(expected);
    db.close();
    open("snapshot");
    apply(suffix);
    assertRecovered(expected);
    db.close();
    open("replay");
    final var previous = Locale.getDefault(Locale.Category.FORMAT);
    try {
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
      apply(prefix);
      apply(suffix);
      assertRecovered(expected);
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, previous);
    }
  }

  private void assertRecovered(final Projection expected) {
    assertThat(catalog.projection()).isEqualTo(expected);
    assertThat(checkpoints.getLatestBackupId()).isEqualTo(3);
    assertThat(checkpoints.getLatestBackupPosition()).isEqualTo(30);
    assertThat(checkpoints.getLatestBackupTimestamp()).isEqualTo(121_000);
    assertThat(metadata.getCheckpoint(3).getCheckpointTimestamp()).isEqualTo(3000);
    assertThat(metadata.getCheckpoint(2)).isNull();
    // Continuity was verified from 2, not from the predecessor restored by deletion.
    assertThat(ranges.getAllRanges()).containsExactly(new BackupRange(1, 1), new BackupRange(3, 3));
  }

  @Test
  void shouldKeepAnOlderAttemptEligibleAcrossCancellationMarkersAndFailedCreation() {
    // given
    apply(
        create(1),
        create(2),
        new Created(3, 30, 3000, MARKER, 3, LOG, HISTORY),
        new Created(4, 40, 4000, MANUAL_BACKUP, 0, LOG, HISTORY));
    reject(new Cancelled(2, 19), "checkpointPosition 19 does not match pending CREATE at 20");

    // when
    apply(new Cancelled(2, 20));
    reject(confirm(2, 50, 4, 3, 0), "Backup 2: no pending CREATE");
    reject(confirm(3, 51, 4, 3, 0), "Backup 3: no pending CREATE");
    reject(confirm(4, 52, 4, 3, 0), "Backup 4: no pending CREATE");
    final var accepted = confirm(1, 53, 4, 3, 0);
    apply(accepted);

    // then
    reject(new Cancelled(1, 10), "Backup 1: no pending CREATE");
    assertThat(checkpoints.getLatestCheckpointId()).isEqualTo(4);
    assertThat(metadata.getCheckpoint(3).getCheckpointType()).isEqualTo(MARKER);
    assertThat(catalog.projection().live()).containsExactly(accepted.entry());
    assertThat(ranges.getAllRanges()).containsExactly(new BackupRange(1, 1));
  }

  @Test
  void shouldRetireOnlySupersededAttemptsAndKeepBothBoundsAfterDeletingTheLastBackup()
      throws Exception {
    // given
    final var second = confirm(2, 50, 4, 3, 0);
    apply(create(1), create(2), create(3), second);
    reject(new Deleted(50, 2), "must exceed revision 50");
    reject(new Deleted(51, 3), "Backup 3 is not live");
    apply(new Deleted(55, 2));
    db.createSnapshot(directory.resolve("empty").toFile());
    db.close();
    open("empty");

    // when
    reject(confirm(1, 56, 5, 4, 0), "Backup 1: no pending CREATE");
    reject(confirm(2, 57, 5, 4, 0), "Backup 2: no pending CREATE");
    reject(confirm(3, 54, 4, 3, 0), "must exceed revision 55");
    reject(confirm(3, 58, 3, 3, 0), "Regressing snapshotIndex: 3 < 4");
    reject(confirm(3, 59, 5, 2, 0), "Regressing requiredSegmentEnd: 2 < 3");

    // then
    assertThat(catalog.projection())
        .isEqualTo(new Projection(LOG, HISTORY, 55, second.entry(), List.of()));
    assertThat(checkpoints.getLatestBackupId()).isEqualTo(NO_CHECKPOINT);
    assertThat(ranges.getAllRanges()).isEmpty();
    assertThat(metadata.getAllCheckpoints()).isEmpty();
    final var retry = confirm(3, 60, 4, 3, 0);
    apply(retry);
    assertThat(catalog.projection().live()).containsExactly(retry.entry());
  }

  @Test
  void shouldNotReopenAnAttemptByReusingItsIdOrPosition() {
    // given
    reject(new Created(0, 1, 1000, MANUAL_BACKUP, 3, LOG, HISTORY), "Checkpoint 0");
    reject(new Created(1, 0, 1000, MANUAL_BACKUP, 3, LOG, HISTORY), "at 0");
    apply(create(1), new Cancelled(1, 10));

    // when
    reject(new Created(1, 20, 2000, MANUAL_BACKUP, 3, LOG, HISTORY), "must follow checkpoint 1");
    reject(new Created(2, 10, 2000, MANUAL_BACKUP, 3, LOG, HISTORY), "must follow checkpoint 1");

    // then
    assertThat(checkpoints.getLatestCheckpointId()).isOne();
    assertThat(checkpoints.getLatestCheckpointPosition()).isEqualTo(10);
    reject(confirm(1, 30, 4, 3, 0), "no pending CREATE");
  }

  @Test
  void shouldValidateTheProposalAgainstTheOriginalCreateBeforeChangingState() {
    // given
    apply(create(1), create(2));
    final var valid = confirm(1, 50, 3, 2, 0);
    final var wrong = new UUID(0, 2);

    // when
    reject(confirm(1, 10, 3, 2, 0), "must precede confirmation position 10");
    reject(
        confirm(
            new Created(1, 10, 1000, MANUAL_BACKUP, 3, new LogId("other", "tenant", 2), HISTORY)),
        "clusterId");
    reject(
        confirm(
            new Created(1, 10, 1000, MANUAL_BACKUP, 3, new LogId("cluster", "other", 2), HISTORY)),
        "tenantId");
    reject(
        confirm(
            new Created(1, 10, 1000, MANUAL_BACKUP, 3, new LogId("cluster", "tenant", 1), HISTORY)),
        "partitionId");
    reject(
        new Created(3, 30, 3000, MANUAL_BACKUP, 3, LOG, wrong),
        "does not match catalog log or history");
    reject(
        confirm(new Created(1, 11, 1000, MANUAL_BACKUP, 3, LOG, HISTORY)), "checkpointPosition 11");
    reject(
        confirm(new Created(1, 10, 1000, MARKER, 3, LOG, HISTORY)),
        "checkpointType must create a backup");
    reject(
        confirm(new Created(1, 10, 1000, MANUAL_BACKUP, 0, LOG, HISTORY)),
        "numberOfPartitions must be positive");
    reject(confirm(new Created(1, 10, 1000, SCHEDULED_BACKUP, 3, LOG, HISTORY)), "checkpointType");
    reject(confirm(new Created(1, 10, 1000, MANUAL_BACKUP, 4, LOG, HISTORY)), "numberOfPartitions");
    reject(
        confirm(new Created(1, 10, 1001, MANUAL_BACKUP, 3, LOG, HISTORY)), "checkpointTimestamp");
    reject(confirm(new Created(1, 10, 1000, MANUAL_BACKUP, 3, LOG, wrong)), "historyId");
    reject(confirm(1, 42, 3, 2, -1), "continuity position -1");
    reject(confirm(2, 46, 3, 2, 5), "continuity position 5");

    // then
    assertThat(checkpoints.getLatestCheckpointId()).isEqualTo(2);
    assertThat(checkpoints.getLatestBackupId()).isEqualTo(NO_CHECKPOINT);
    assertThat(catalog.head().revision()).isZero();
    assertThat(metadata.getAllCheckpoints()).isEmpty();
    assertThat(ranges.getAllRanges()).isEmpty();
    apply(valid, confirm(2, 51, 4, 3, 0));
    assertThat(catalog.projection().live()).hasSize(2);
  }

  @Test
  void shouldRollBackEligibilityAndCheckpointStateTogether() throws Exception {
    // given
    final var decision = confirm(1, 20, 0, 1, 0);
    apply(create(1));
    final var tx = context.getCurrentTransaction();
    tx.run(() -> applier.apply(decision));
    assertThat(catalog.projection().live()).containsExactly(decision.entry());

    // when
    tx.rollback();

    // then
    assertThat(checkpoints.getLatestBackupId()).isEqualTo(NO_CHECKPOINT);
    assertThat(metadata.getAllCheckpoints()).isEmpty();
    assertThat(ranges.getAllRanges()).isEmpty();
    assertThat(catalog.head().revision()).isZero();
    apply(decision);
    assertThat(catalog.projection().live()).containsExactly(decision.entry());
  }

  private void apply(final Decision... decisions) {
    for (final var decision : decisions) {
      context.runInTransaction(() -> applier.apply(decision));
    }
  }

  private void reject(final Decision decision, final String reason) {
    context.runInTransaction(
        () ->
            assertThatThrownBy(() -> applier.apply(decision))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(reason));
  }

  private static Created create(final long id) {
    return new Created(id, id * 10, id * 1000, MANUAL_BACKUP, 3, LOG, HISTORY);
  }

  private static Confirmed confirm(final Created attempt) {
    return confirm(attempt, 45, 3, 2, 0);
  }

  private static Confirmed confirm(
      final long id,
      final long position,
      final long index,
      final long end,
      final long predecessor) {
    return confirm(create(id), position, index, end, predecessor);
  }

  private static Confirmed confirm(
      final Created attempt,
      final long position,
      final long index,
      final long end,
      final long predecessor) {
    final var first = index == 0 ? 1 : end * 2;
    final var descriptor =
        new BackupDescriptorImpl(
            index == 0 ? Optional.empty() : Optional.of(index + "-1-7-6-0"),
            OptionalLong.of(first),
            attempt.position(),
            attempt.partitions(),
            "8.11",
            Instant.ofEpochMilli(attempt.timestamp()),
            attempt.type(),
            Optional.of(attempt.history()),
            Optional.of(attempt.logId().clusterId()),
            Optional.of(attempt.logId().tenantId()));
    final var files = new NamedFileSetImpl(Map.of());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(7, "west", attempt.logId().partitionId(), attempt.id()),
            descriptor,
            files,
            files);
    return Confirmed.from(
        position,
        position * 1000,
        new PreparedBackup(backup, first, predecessor, index, OptionalLong.of(end)));
  }
}

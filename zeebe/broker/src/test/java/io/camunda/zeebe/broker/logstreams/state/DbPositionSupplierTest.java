/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.logstreams.state;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointState;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.exporter.stream.ExportersState;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.test.TestZeebeDbFactory;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class DbPositionSupplierTest {

  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private DbCheckpointState checkpointState;
  private ExportersState exportersState;

  @BeforeEach
  void setUp(@TempDir final Path dbDir) {
    zeebeDb = TestZeebeDbFactory.defaultFactory().createDb(dbDir.toFile());
    final var tx = zeebeDb.createContext();
    checkpointState = new DbCheckpointState(zeebeDb, tx);
    exportersState = new ExportersState(zeebeDb, tx);
  }

  @AfterEach
  void tearDown() throws Exception {
    zeebeDb.close();
  }

  @Test
  void shouldReturnMaxValueWhenContinuousBackupIsDisabled(@TempDir final Path progressDir) {
    // given
    final var cfg = new BackupCfg();
    cfg.setContinuous(false);
    cfg.setLogUploadInterval(null);
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of("hist-1", 10, 50, true));
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, uploadProgress);

    // when
    final long position = supplier.getHighestBackupPosition();

    // then
    assertThat(position).isEqualTo(Long.MAX_VALUE);
  }

  @Test
  void shouldUseLatestBackupPositionWhenContinuousOnlyWithoutLogUpload() {
    // given - without log-upload-interval the partition is wired with an empty UploadProgress
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    cfg.setLogUploadInterval(null);
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, UploadProgress.empty());

    // when / then - no checkpoint yet -> NO_CHECKPOINT
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);

    // when / then - confirmed checkpoint recorded -> uses checkpoint position
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
  }

  @Test
  void shouldUseUploadProgressPositionWhenLogUploadIsEnabled(@TempDir final Path progressDir) {
    // given
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    cfg.setLogUploadInterval(Duration.ofSeconds(10));
    final var uploadProgress = FileUploadProgress.open(progressDir);
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, uploadProgress);

    // when / then - absent UploadProgress + no checkpoint -> NO_CHECKPOINT
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);

    // when / then - absent UploadProgress or recordless entry falls back to latestBackupPosition
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
    uploadProgress.advance(UploadedPosition.withoutRecords("hist-1", 1, true));
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);

    // when / then - UploadProgress with position drives compaction directly
    uploadProgress.advance(UploadedPosition.of("hist-1", 5, 345L, true));
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(345L);

    // when / then - clearing returns to latestBackupPosition fallback
    uploadProgress.clearAt(500L);
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
  }

  @Test
  void shouldWaitForTheFirstVerifiedRecordAfterFailover(@TempDir final Path dir) {
    // given - the new leader can resume at index 8 but cannot confirm the old position
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    FileUploadProgress.open(dir).advance(UploadedPosition.of("hist-1", 5, 345L, true));
    final var progress = FileUploadProgress.open(dir);
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, progress);

    // when / then - a recordless broadcast leaves compaction at the confirmed checkpoint
    progress.applyReplicated(
        UploadedPosition.withoutRecords("hist-1", 7, true), progress.clearedAtPosition());
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);

    // when / then - the next application entry releases the log through its position
    progress.applyReplicated(
        UploadedPosition.of("hist-1", 8, 346L, true), progress.clearedAtPosition());
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(346L);
  }

  @Test
  void shouldHoldCompactionUntilLeaderConfirmsOrReplacesDiskProgress(@TempDir final Path dir) {
    // given
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    final var saved = UploadedPosition.of("hist-1", 5, 345L, true);
    FileUploadProgress.open(dir).advance(saved);

    // when / then - a leader broadcast can confirm the same cursor or replace it with a lower one
    for (final var confirmed : List.of(saved, UploadedPosition.of("hist-1", 3, 200L, true))) {
      final var reopened = FileUploadProgress.open(dir);
      final var supplier = new DbPositionSupplier(zeebeDb, cfg, reopened);
      assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
      reopened.applyReplicated(confirmed, reopened.clearedAtPosition());
      assertThat(supplier.getHighestBackupPosition()).isEqualTo(confirmed.position().orElseThrow());
    }
  }

  @Test
  void shouldIgnoreLocalProgressRecordedBeforeLastClearedPosition(@TempDir final Path progressDir) {
    // given - local progress recorded before a clear, then a snapshot installed past the
    // STATE_CLEARED event (the clear already wiped the confirmed backup)
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    cfg.setLogUploadInterval(Duration.ofSeconds(10));
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of("hist-old", 50, 999L, true));
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, uploadProgress);
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(999L);

    // when
    checkpointState.updateLastClearedPosition(500L);

    // then - stale local progress is ignored, compaction is pinned
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(CheckpointState.NO_CHECKPOINT);

    // when - post-clear progress replicated from the leader reaches this replica
    uploadProgress.applyReplicated(UploadedPosition.of("hist-new", 1, 120L, true), 500L);

    // then - progress is trusted again
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
  }

  @Test
  void shouldNotPolluteHighestExportedPositionWithUploadProgress(@TempDir final Path progressDir) {
    // given
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    cfg.setLogUploadInterval(Duration.ofSeconds(10));
    exportersState.setPosition("exporter-a", 75L);
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of("hist-1", 50, 999L, true));
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, uploadProgress);

    // when / then
    assertThat(supplier.getHighestExportedPosition()).isEqualTo(75L);
    assertThat(supplier.getLowestExportedPosition()).isEqualTo(75L);
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(999L);
  }

  @Test
  void shouldUseUploadProgressOfActiveHistory(@TempDir final Path progressDir) {
    // given
    final var cfg = continuousWithLogUpload();
    final var activeHistory = new DeterministicHistorySupplier("cluster-a", "default");
    final var activeHistoryId = activeHistory.current().orElseThrow().historyId().toString();
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of(activeHistoryId, 5, 345L, true));
    final var supplier = new DbPositionSupplier(zeebeDb, cfg, uploadProgress, activeHistory);

    // when / then
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(345L);
  }

  @Test
  void shouldFallBackToLatestBackupPositionForUploadProgressOfAnotherHistory(
      @TempDir final Path progressDir) {
    // given - a follower still holds progress of the history before a switch
    final var cfg = continuousWithLogUpload();
    final var oldHistoryId =
        DeterministicHistorySupplier.historyId("cluster-old", "default").toString();
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of(oldHistoryId, 50, 999L, true));
    final var supplier =
        new DbPositionSupplier(
            zeebeDb,
            cfg,
            uploadProgress,
            new DeterministicHistorySupplier("cluster-new", "default"));

    // when / then
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
  }

  @Test
  void shouldFallBackToLatestBackupPositionWhileActiveHistoryIsUnknown(
      @TempDir final Path progressDir) {
    // given
    final var cfg = continuousWithLogUpload();
    final var historyId = DeterministicHistorySupplier.historyId("cluster-a", "default").toString();
    checkpointState.setLatestBackupInfo(1L, 120L, 1000L, CheckpointType.SCHEDULED_BACKUP, 1L);
    final var uploadProgress = FileUploadProgress.open(progressDir);
    uploadProgress.advance(UploadedPosition.of(historyId, 50, 999L, true));
    final var supplier =
        new DbPositionSupplier(
            zeebeDb,
            cfg,
            uploadProgress,
            new DeterministicHistorySupplier(Optional::empty, "default"));

    // when / then
    assertThat(supplier.getHighestBackupPosition()).isEqualTo(120L);
  }

  private static BackupCfg continuousWithLogUpload() {
    final var cfg = new BackupCfg();
    cfg.setContinuous(true);
    cfg.setLogUploadInterval(Duration.ofSeconds(10));
    return cfg;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.RestorePointResolver.UploadedLogTail;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

@Execution(ExecutionMode.CONCURRENT)
final class RestorePointResolverTest {

  private static final int TAIL_PARTITION_COUNT = 3;

  /** The backups do not cover the requested point: an earlier point can still be restored. */
  private static void isRestorePointUnavailable(final Throwable failure) {
    assertThat(failure)
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            f -> assertThat(f.reason()).isEqualTo(Reason.RESTORE_POINT_UNAVAILABLE));
  }

  /** The backups themselves are broken: no restore point helps until they are repaired. */
  private static void isBackupsInconsistent(final Throwable failure) {
    assertThat(failure)
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            f -> assertThat(f.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT));
  }

  @Test
  void shouldResolveWithSinglePartitionSingleBackup() {
    // given – one partition, one SCHEDULED_BACKUP checkpoint, one range covering it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var cp = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var meta = metadata(1, List.of(cp), List.of(new RangeEntry(1, 1)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(1);
    assertThat(result.partitions()).hasSize(1);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(cp.checkpointId());
  }

  @Test
  void shouldPickLatestCommonCheckpointWhenNoToProvided() {
    // given – two partitions, both share checkpoints 1 and 2
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1p1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p1 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp1p2 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var metadataByPartition =
        List.of(
            metadata(1, List.of(cp1p1, cp2p1), List.of(new RangeEntry(1, 2))),
            metadata(2, List.of(cp1p2, cp2p2), List.of(new RangeEntry(1, 2))));

    // when – no 'to' timestamp
    final var result = RestorePointResolver.resolve(metadataByPartition, null, null, Map.of());

    // then – it picks the checkpoint closest to now (= checkpoint 2)
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1p1.checkpointId(), cp2p1.checkpointId());
    assertThat(result.partitions().get(2).backupIds())
        .containsExactly(cp1p2.checkpointId(), cp2p2.checkpointId());
  }

  @Test
  void shouldPickCheckpointClosestToTimestamp() {
    // given – two partitions, checkpoints at t1 and t2; 'to' is closer to t1
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-06-01T00:00:00Z");
    final var to = Instant.parse("2025-01-15T00:00:00Z"); // much closer to t1

    final var cp1p1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p1 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp1p2 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var metadataByPartition =
        List.of(
            metadata(1, List.of(cp1p1, cp2p1), List.of(new RangeEntry(1, 2))),
            metadata(2, List.of(cp1p2, cp2p2), List.of(new RangeEntry(1, 2))));

    // when
    final var result = RestorePointResolver.resolve(metadataByPartition, null, to, Map.of());

    // then – checkpoint 1 is closest to 'to'
    assertThat(result.globalCheckpointId()).isOne();
    assertThat(result.partitions().get(1).backupIds()).containsExactly(cp1p1.checkpointId());
    assertThat(result.partitions().get(2).backupIds()).containsExactly(cp1p2.checkpointId());
  }

  @Test
  void shouldSkipMarkerCheckpointsInBackupList() {
    // given – partition with MARKER then SCHEDULED_BACKUP checkpoints
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");

    final var marker = entry(1, 100, t1, CheckpointType.MARKER, OptionalLong.empty());
    final var backup1 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var backup2 = entry(3, 300, t3, CheckpointType.MANUAL_BACKUP, OptionalLong.of(201));

    final var meta = metadata(1, List.of(marker, backup1, backup2), List.of(new RangeEntry(1, 3)));

    // when – target checkpoint 3
    final var result = RestorePointResolver.resolve(List.of(meta), null, t3, Map.of());

    // then – marker is excluded from backups, only backup-type entries are included
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup1.checkpointId(), backup2.checkpointId());
  }

  @Test
  void shouldStopCollectingBackupsAtCommonCheckpoint() {
    // given – partition with 3 backup checkpoints, common checkpoint is 2
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));

    final var meta = metadata(1, List.of(cp1, cp2, cp3), List.of(new RangeEntry(1, 3)));

    // when – 'to' is closest to t2
    final var result = RestorePointResolver.resolve(List.of(meta), null, t2, Map.of());

    // then – stops at checkpoint 2, does not include checkpoint 3
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldFilterByFromTimestamp() {
    // given – two ranges: [1,2] starting at t1, [3,4] starting at t3
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta =
        metadata(
            1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 2), new RangeEntry(3, 4)));

    // when – from=t2 means range start timestamp must be <= t2 (not after t2)
    final var result = RestorePointResolver.resolve(List.of(meta), t2, null, Map.of());

    // then – range [3,4] is filtered out (start=t3 > from=t2), and within range [1,2],
    // cp1 is trimmed because its timestamp (t1) is before 'from' (t2)
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(cp2.checkpointId());
  }

  @Test
  void shouldFilterByExportedPosition() {
    // given – two ranges, 'exportedPosition' excludes the second range
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta =
        metadata(
            1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 2), new RangeEntry(3, 4)));

    // when – exportedPosition=100 means range start's firstLogPosition must be <= 100
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 100L));

    // then – only checkpoints from range [1,2]
    // cp1.firstLogPosition=50 <= 100 ✓, cp3.firstLogPosition=250 > 100 ✗
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldThrowWhenNoUsableRangeFound() {
    // given – 'from' is before all range start timestamps, so all are filtered out
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // cp1 at 2025-01-01, from at 2024-01-01 -> cp1.isAfter(from)=true -> skip
    final var fromBeforeAll = Instant.parse("2024-01-01T00:00:00Z");

    // when/then
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(List.of(meta), fromBeforeAll, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found")
        .hasMessageContaining("partition 1")
        .hasMessageContaining("from=2024-01-01");
  }

  @Test
  void shouldThrowWhenNoCommonCheckpointExists() {
    // given – two partitions with non-overlapping checkpoint ids
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1p1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var metadataByPartition =
        List.of(
            metadata(1, List.of(cp1p1), List.of(new RangeEntry(1, 1))),
            metadata(2, List.of(cp2p2), List.of(new RangeEntry(2, 2))));

    // when/then
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(metadataByPartition, null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("Could not find common checkpoint")
        .hasMessageContaining("Restorable checkpoint count per partition");
  }

  @Test
  void shouldHandleManualBackupType() {
    // given – single partition with MANUAL_BACKUP checkpoint
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var cp = entry(1, 100, t1, CheckpointType.MANUAL_BACKUP, OptionalLong.of(50));
    final var meta = metadata(1, List.of(cp), List.of(new RangeEntry(1, 1)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then – MANUAL_BACKUP should be included (shouldCreateBackup() = true)
    assertThat(result.globalCheckpointId()).isEqualTo(1);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(cp.checkpointId());
  }

  @Test
  void shouldHandleMixedMarkerAndBackupCheckpoints() {
    // given – markers interspersed with backups; only backups should appear in result
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");
    final var t5 = Instant.parse("2025-01-05T00:00:00Z");

    final var marker1 = entry(1, 100, t1, CheckpointType.MARKER, OptionalLong.empty());
    final var backup1 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker2 = entry(3, 300, t3, CheckpointType.MARKER, OptionalLong.empty());
    final var backup2 = entry(4, 400, t4, CheckpointType.MANUAL_BACKUP, OptionalLong.of(201));
    final var marker3 = entry(5, 500, t5, CheckpointType.MARKER, OptionalLong.empty());

    final var meta =
        metadata(
            1, List.of(marker1, backup1, marker2, backup2, marker3), List.of(new RangeEntry(1, 5)));

    // when – target closest to t4 (checkpoint 4)
    final var result = RestorePointResolver.resolve(List.of(meta), null, t4, Map.of());

    // then – only backup-type checkpoints, stopping at checkpoint 4
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup1.checkpointId(), backup2.checkpointId());
  }

  @Test
  void shouldHandleThreePartitionsWithCommonCheckpoint() {
    // given – 3 partitions, all share checkpoint 2
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                2,
                List.of(
                    entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60)),
                    entry(2, 210, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(111))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                3,
                List.of(
                    entry(1, 120, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(70)),
                    entry(2, 220, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(121))),
                List.of(new RangeEntry(1, 2))));

    // when
    final var result = RestorePointResolver.resolve(metadataByPartition, null, null, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions()).hasSize(3);
    assertThat(result.partitions().get(1).backupIds()).hasSize(2);
    assertThat(result.partitions().get(2).backupIds()).hasSize(2);
    assertThat(result.partitions().get(3).backupIds()).hasSize(2);
  }

  @Test
  void shouldSelectCommonCheckpointWhenPartitionsHaveDifferentCheckpoints() {
    // given – partition 1 has checkpoints [1,2,3], partition 2 has [2,3,4]
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-02-01T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201))),
                List.of(new RangeEntry(1, 3))),
            metadata(
                2,
                List.of(
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201)),
                    entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301))),
                List.of(new RangeEntry(2, 4))));

    // when – no 'to', so picks closest to now; checkpoint 3 is common and closer to now than 2
    final var result = RestorePointResolver.resolve(metadataByPartition, null, null, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(3);
  }

  @Test
  void shouldSelectCommonCheckpointClosestToToWhenMultipleCommonExist() {
    // given – two partitions, common checkpoints are 1, 2, 3; 'to' is closest to 2
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-06-01T00:00:00Z");
    final var t3 = Instant.parse("2025-12-01T00:00:00Z");
    final var to = Instant.parse("2025-05-15T00:00:00Z"); // closest to t2

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201))),
                List.of(new RangeEntry(1, 3))),
            metadata(
                2,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201))),
                List.of(new RangeEntry(1, 3))));

    // when
    final var result = RestorePointResolver.resolve(metadataByPartition, null, to, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).hasSize(2); // cp1, cp2
    assertThat(result.partitions().get(2).backupIds()).hasSize(2);
  }

  @Test
  void shouldIncludeOnlyBackupsUpToCommonCheckpointWithMarkersInBetween() {
    // given – markers before and after the common checkpoint
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");

    final var marker = entry(1, 100, t1, CheckpointType.MARKER, OptionalLong.empty());
    final var backup = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var markerAfter = entry(3, 300, t3, CheckpointType.MARKER, OptionalLong.empty());

    final var meta =
        metadata(1, List.of(marker, backup, markerAfter), List.of(new RangeEntry(1, 3)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, t2, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(backup.checkpointId());
  }

  @Test
  void shouldUseFromAndToTogether() {
    // given – single range with 4 checkpoints; from trims early ones, to limits the end
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-02-01T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – from=t2 trims cp1 (t1 < t2), to=t3 picks cp3 as common checkpoint
    final var result = RestorePointResolver.resolve(List.of(meta), t2, t3, Map.of());

    // then – cp1 trimmed by from, cp4 excluded by to → only cp2 and cp3
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp2.checkpointId(), cp3.checkpointId());
  }

  @Test
  void shouldHandleExportedPositionFilteringOutAllRanges() {
    // given – exportedPosition is too small for any range
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));

    final var meta = metadata(1, List.of(cp1), List.of(new RangeEntry(1, 1)));

    // when – exportedPosition=10 < cp1.firstLogPosition=50 -> range filtered out
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 10L)))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found")
        .hasMessageContaining("partition 1")
        .hasMessageContaining("exportedPosition=10");
  }

  @Test
  void shouldFilterOutRangeWhereEndCheckpointPositionIsLessThanExportedPosition() {
    // given – two ranges; the first range's end checkpoint position is less than exportedPosition
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta =
        metadata(
            1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 2), new RangeEntry(3, 4)));

    // when – exportedPosition=250; range [1,2] end cp2.checkpointPosition=200 < 250 -> filtered
    // range [3,4] start cp3.firstLogPosition=250 <= 250 ✓, end cp4.checkpointPosition=400 >= 250 ✓
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 250L));

    // then – only checkpoints from range [3,4]
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp3.checkpointId(), cp4.checkpointId());
  }

  @Test
  void shouldThrowWhenExportedPositionExceedsAllRangeEndPositions() {
    // given – exportedPosition is beyond the end checkpoint position of all ranges
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when – exportedPosition=500 > cp2.checkpointPosition=200 -> range filtered out
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 500L)))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found")
        .hasMessageContaining("partition 1")
        .hasMessageContaining("exportedPosition=500");
  }

  @Test
  void shouldSelectBackupsBasedOnToTimestamp() {
    // given – partition has checkpoints [1,2,3,4], but 'to' limits to checkpoint 2
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – 'to' is closest to t2
    final var result = RestorePointResolver.resolve(List.of(meta), null, t2, Map.of());

    // then – only backups up to checkpoint 2 are returned
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldFailWhenOnePartitionHasNoBackupsInTimeInterval() {
    // given – P1 has backups in interval, P2 has backups outside interval (from filters it out)
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                2,
                List.of(
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201)),
                    entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301))),
                List.of(new RangeEntry(3, 4))));

    // when/then – from=t2 filters out P2's range (t3 > t2)
    assertThatThrownBy(() -> RestorePointResolver.resolve(metadataByPartition, t2, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found")
        .hasMessageContaining("partition 2");
  }

  @Test
  void shouldFilterCommonCheckpointByPerPartitionExportedPosition() {
    // given – two partitions share checkpoints 2 and 3; partition 2's exported position
    // requires checkpoint position >= 200, so checkpoint 2 (position 110 on P2) is skipped
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(2, 100, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(2, 3))),
            metadata(
                2,
                List.of(
                    entry(1, 10, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(109)),
                    entry(2, 110, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60)),
                    entry(3, 210, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(111))),
                List.of(new RangeEntry(1, 3))));

    // when – P2 exportedPosition=200 means cp1 on P2 (checkpointPosition=110) < 200 -> skip cp1
    final var result =
        RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(2, 200L));

    // then – checkpoint 3 is selected (cp2 on P2 has checkpointPosition=210 >= 200)
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    // P1 has no exported position → all checkpoints kept
    assertThat(result.partitions().get(1).backupIds()).hasSize(2);
    // P2 cp2 (pos=110) is kept as the safe starting snapshot (last before exportedPosition=200) but
    // cp1 is discarded based on the exporter position.
    assertThat(result.partitions().get(2).backupIds()).hasSize(2);
  }

  @Test
  void shouldThrowWhenExportedPositionExceedsAllCommonCheckpoints() {
    // given – two partitions share checkpoint 1; partition 1's exported position exceeds it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50))),
                List.of(new RangeEntry(1, 1))),
            metadata(
                2,
                List.of(entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60))),
                List.of(new RangeEntry(1, 1))));

    // when – P1 exportedPosition=500 > cp1.checkpointPosition=100 -> range filtered out
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(1, 500L)))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found")
        .hasMessageContaining("partition 1");
  }

  @Test
  void shouldUsePerPartitionExportedPositionsInRangeFiltering() {
    // given – two partitions with different exported positions filtering different ranges
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201)),
                    entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301))),
                List.of(new RangeEntry(1, 2), new RangeEntry(3, 4))),
            metadata(
                2,
                List.of(
                    entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60)),
                    entry(2, 210, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(111)),
                    entry(3, 310, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(211)),
                    entry(4, 410, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(311))),
                List.of(new RangeEntry(1, 2), new RangeEntry(3, 4))));

    // when – P1 exportedPosition=250 filters out range [1,2] (end cp2.pos=200 < 250)
    //        P2 exportedPosition=260 filters out range [1,2] (end cp2.pos=210 < 260)
    //        Both partitions use range [3,4]
    final var result =
        RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(1, 250L, 2, 260L));

    // then – common checkpoint from range [3,4] -> cp 4
    assertThat(result.globalCheckpointId()).isEqualTo(4);
  }

  @Test
  void shouldSelectTheRangeContainingFromWithoutExportedPositions() {
    // given - two separate ranges, both starting before `from`, but only the second reaches it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");
    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(250)),
                    entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301))),
                List.of(new RangeEntry(1, 2), new RangeEntry(3, 4))));

    // when
    final var withTo = RestorePointResolver.resolve(metadataByPartition, t3, t4, null);
    final var withoutTo = RestorePointResolver.resolve(metadataByPartition, t3, null, null);

    // then - both restore from the second range, not up to the end of the first
    assertThat(withTo.globalCheckpointId()).isEqualTo(4);
    assertThat(withTo.partitions().get(1).backupIds()).containsExactly(3L, 4L);
    assertThat(withoutTo.globalCheckpointId()).isEqualTo(4);
    assertThat(withoutTo.partitions().get(1).backupIds()).containsExactly(3L, 4L);
  }

  @Test
  void shouldFailWhenNoCommonCheckpointExistsAcrossMultiplePartitions() {
    // given – partitions have non-overlapping checkpoint sets
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                2,
                List.of(
                    entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201)),
                    entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301))),
                List.of(new RangeEntry(3, 4))));

    // when/then
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(metadataByPartition, null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("Could not find common checkpoint");
  }

  @Test
  void shouldAcceptExplicitlyContiguousStreamingBackupWithNewerStandaloneFirstLogPosition() {
    // given - streaming backup cp2 has standalone firstLogPosition=400 > cp1.checkpointPosition+1,
    // but explicit range contiguity was confirmed when cp2 was committed.
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 =
        new CheckpointEntry(
            2, 500, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(400), Optional.of(true));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldAcceptSyncedStreamingBackupWhoseContinuityWasVerified() {
    // given - partition state synced by a broker: a legacy backup, then a streaming backup whose
    // snapshot boundary (400) is past the previous checkpoint (100) but whose log was verified to
    // continue it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();
    final var t2 = Instant.parse("2025-01-02T00:00:00Z").toEpochMilli();
    final var meta =
        syncedMetadata(
            List.of(
                new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 1, t1, 100, 50, false),
                new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 2, t2, 500, 400, true)),
            List.of(new BackupRange(1, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L, 2L);
  }

  @Test
  void shouldRejectSyncedBackupWithGapWhoseContinuityWasNotVerified() {
    // given - the same positions synced without verified continuity
    final var t1 = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();
    final var t2 = Instant.parse("2025-01-02T00:00:00Z").toEpochMilli();
    final var meta =
        syncedMetadata(
            List.of(
                new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 1, t1, 100, 50, false),
                new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 2, t2, 500, 400, false)),
            List.of(new BackupRange(1, 2)));

    // when / then - the legacy boundary check still finds the gap
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isBackupsInconsistent)
        .hasMessageContaining("Unexpected data gaps");
  }

  @Test
  void shouldNotRestoreBackupAcrossVerifiedGapFromOverlappingRange() {
    // given - a gap was verified after backup 1, so backup 2 starts a new range, although its
    // first log position (90) precedes backup 1's position (100)
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(90));
    final var meta =
        metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 1), new RangeEntry(2, 2)));

    // when - only backup 2's range covers the exported position
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 150L));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(2L);
  }

  @Test
  void shouldRestoreLatestCheckpointOfLaterRangeOverlappingExportedPosition() {
    // given - backup 1 covers positions [50, 100] and backup 2, in a separate range after a
    // verified gap, covers positions [90, 200], so both ranges cover the exported position 95
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(90));
    final var meta =
        metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 1), new RangeEntry(2, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 95L));

    // then - the latest checkpoint is restored from its own range only
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(2L);
  }

  @Test
  void shouldRestoreRangeFromLaterBackupWhoseLogStartsBeforeExportedPosition() {
    // given - backup 2 reused an older snapshot, so its log starts at position 1, while backup 1's
    // log starts at position 50, after the exported position 20
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 20L));

    // then - the range is restored from backup 2 alone
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(2L);
  }

  @Test
  void shouldThrowWhenBackupsHaveDataGap() {
    // given – two backup checkpoints with a gap: cp2.firstLogPosition (300) >
    // cp1.checkpointPosition
    // (100) + 1
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    // firstLogPosition=300 creates a gap with cp1.checkpointPosition=100
    final var cp2 = entry(2, 400, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(300));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when/then – gap detected between cp1 and cp2
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isBackupsInconsistent)
        .hasMessageContaining("Unexpected data gaps")
        .hasMessageContaining("first log position");
  }

  @Test
  void shouldNotJoinSeparateRangesEvenWhenLogPositionsAreAdjacent() {
    // given - backup 2 was deleted after compaction removed a recordless entry after backup 1
    final var first = entry(1, 74, day(1), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var last = entry(3, 100, day(3), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(75));
    final var meta =
        metadata(1, List.of(first, last), List.of(new RangeEntry(1, 1), new RangeEntry(3, 3)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then
    assertThat(result.partitions().get(1).backupIds()).containsExactly(3L);
  }

  @Test
  void shouldAcceptAdjacentPositionsWithinAnOlderRecordedRange() {
    // given - v1 confirmations could join adjacent positions without overlap
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then – no exception, both backups included
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldNotThrowWhenBackupsOverlap() {
    // given – two backup checkpoints where cp2.firstLogPosition (50) < cp1.checkpointPosition (100)
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(10));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));

    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of());

    // then – overlapping is fine, no exception
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp2.checkpointId());
  }

  @Test
  void shouldDetectGapBetweenBackupsWhenMarkersAreInBetween() {
    // given – marker between two backups; gap check should be between the two backups only
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");

    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var marker = entry(2, 200, t2, CheckpointType.MARKER, OptionalLong.empty());
    // firstLogPosition=300 creates a gap with backup1.checkpointPosition=100
    final var backup2 = entry(3, 400, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(300));

    final var meta = metadata(1, List.of(backup1, marker, backup2), List.of(new RangeEntry(1, 3)));

    // when/then – gap detected between backup1 and backup2 (marker is skipped)
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isBackupsInconsistent)
        .hasMessageContaining("Unexpected data gaps");
  }

  @Test
  void shouldResolveWhenExportedPositionIsNegativeOne() {
    // given – exported position -1 means nothing has been exported yet; the backup needs to start
    // from position 1 (the first exportable log entry). A range whose first log position is 1
    // should be accepted.
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var cp = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var meta = metadata(1, List.of(cp), List.of(new RangeEntry(1, 1)));

    // when – exportedPosition=-1 is normalized to 1; cp.firstLogPosition=1 <= 1 -> range accepted
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, -1L));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(1);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(cp.checkpointId());
  }

  @Test
  void shouldResolveMultiplePartitionsWhenOneHasExportedPositionNegativeOne() {
    // given – two partitions; partition 2 has exportedPosition=-1 (nothing exported yet)
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                2,
                List.of(
                    entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
                    entry(2, 210, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(111))),
                List.of(new RangeEntry(1, 2))));

    // when – P1 exported 100, P2 exported nothing (-1 → normalized to 1)
    final var result =
        RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(1, 100L, 2, -1L));

    // then – both partitions resolve successfully
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions()).hasSize(2);
  }

  @Test
  void shouldThrowWhenBackupsHaveDataGapAcrossMultiplePartitions() {
    // given – partition 1 is contiguous, partition 2 has a gap
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");

    final var metadataByPartition =
        List.of(
            metadata(
                1,
                List.of(
                    entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50)),
                    entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
                List.of(new RangeEntry(1, 2))),
            metadata(
                2,
                List.of(
                    entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60)),
                    // firstLogPosition=500 creates a gap with cp1.checkpointPosition=110
                    entry(2, 600, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(500))),
                List.of(new RangeEntry(1, 2))));

    // when/then – gap detected on partition 2
    assertThatThrownBy(
            () -> RestorePointResolver.resolve(metadataByPartition, null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isBackupsInconsistent)
        .hasMessageContaining("Unexpected data gaps");
  }

  @Test
  void shouldTrimCheckpointsBeforeExportedPosition() {
    // given – 4 checkpoints in one range, exportedPosition between cp2 and cp3
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – exportedPosition=250 is between cp2(pos=200) and cp3(pos=300)
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 250L));

    // then – cp1 is trimmed, but cp2 is kept as the starting snapshot because its exporter
    // position is guaranteed to be <= the RDBMS exported position
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp2.checkpointId(), cp3.checkpointId(), cp4.checkpointId());
  }

  @Test
  void shouldTrimCheckpointsBeforeFromTimestamp() {
    // given – 4 checkpoints in one range, from between t2 and t3
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-02-01T00:00:00Z");
    final var t3 = Instant.parse("2025-03-01T00:00:00Z");
    final var t4 = Instant.parse("2025-04-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, cp2, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – from=Feb 15 means cp1(Jan 1) and cp2(Feb 1) are before the requested start
    final var from = Instant.parse("2025-02-15T00:00:00Z");
    final var result = RestorePointResolver.resolve(List.of(meta), from, null, Map.of());

    // then – cp1 and cp2 trimmed, only cp3 and cp4 are restored
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp3.checkpointId(), cp4.checkpointId());
  }

  @Test
  void shouldTrimDifferentlyPerPartitionBasedOnExportedPosition() {
    // given – two partitions with 4 checkpoints each and different exported positions
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");

    final var cp1p1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2p1 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp3p1 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var cp4p1 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var cp1p2 = entry(1, 110, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(60));
    final var cp2p2 = entry(2, 210, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(111));
    final var cp3p2 = entry(3, 310, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(211));
    final var cp4p2 = entry(4, 410, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(311));

    final var metadataByPartition =
        List.of(
            metadata(1, List.of(cp1p1, cp2p1, cp3p1, cp4p1), List.of(new RangeEntry(1, 4))),
            metadata(2, List.of(cp1p2, cp2p2, cp3p2, cp4p2), List.of(new RangeEntry(1, 4))));

    // when – P1 exportedPosition=250 (between cp2 and cp3), P2 exportedPosition=350 (between cp3
    // and cp4)
    final var result =
        RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(1, 250L, 2, 350L));

    // then – P1 starts from cp2 (last before 250), P2 starts from cp3 (last before 350)
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp2p1.checkpointId(), cp3p1.checkpointId(), cp4p1.checkpointId());
    assertThat(result.partitions().get(2).backupIds())
        .containsExactly(cp3p2.checkpointId(), cp4p2.checkpointId());
  }

  @Test
  void shouldNotTrimSafeBackupWhenMarkerIsInterspersedBeforeExportedPosition() {
    // given – a MARKER sits between the last safe backup and the first backup >= exportedPosition
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var marker = entry(2, 200, t2, CheckpointType.MARKER, OptionalLong.empty());
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, marker, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – exportedPosition=250 is between marker(pos=200) and cp3(pos=300);
    // cp1(pos=100) is the last backup before exportedPosition and must be kept
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, Map.of(1, 250L));

    // then – cp1 must not be trimmed; it is the safe starting snapshot
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp1.checkpointId(), cp3.checkpointId(), cp4.checkpointId());
  }

  @Test
  void shouldNotTrimSafeBackupWhenMarkerIsInterspersedBeforeFromTimestamp() {
    // given – a MARKER sits between the last backup before 'from' and the first backup >= 'from'
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-15T00:00:00Z");
    final var t3 = Instant.parse("2025-02-01T00:00:00Z");
    final var t4 = Instant.parse("2025-03-01T00:00:00Z");

    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var marker = entry(2, 200, t2, CheckpointType.MARKER, OptionalLong.empty());
    final var cp3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var cp4 = entry(4, 400, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));

    final var meta = metadata(1, List.of(cp1, marker, cp3, cp4), List.of(new RangeEntry(1, 4)));

    // when – from=Jan 20 is between marker(t2=Jan 15) and cp3(t3=Feb 1);
    // the first backup-type checkpoint at or after 'from' is cp3
    final var from = Instant.parse("2025-01-20T00:00:00Z");
    final var result = RestorePointResolver.resolve(List.of(meta), from, null, Map.of());

    // then – cp1 is trimmed (before 'from'), marker is skipped, restore starts from cp3
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(cp3.checkpointId(), cp4.checkpointId());
  }

  @Test
  void shouldNotRestoreToAMarkerWithoutABackupBeforeIt() {
    // given - a marker in the log of the first backup, whose snapshot can be ahead of the marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var marker = entry(1, 50, t1, CheckpointType.MARKER, OptionalLong.empty());
    final var backup2 = entry(2, 100, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup3 = entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var meta = metadata(1, List.of(marker, backup2, backup3), List.of(new RangeEntry(2, 3)));

    // when - restoring to the marker's time
    final var result = RestorePointResolver.resolve(List.of(meta), null, t1, Map.of());

    // then - the closest checkpoint that can be restored is the first backup
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(backup2.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(backup2.checkpointPosition());
  }

  @Test
  void shouldKeepTheBackupBeforeTheMarkerWhenDiscardingBackupsBeforeFrom() {
    // given - 'from' lies between the backup before a marker and the marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-03T00:00:00Z");
    final var t3 = Instant.parse("2025-01-05T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = entry(2, 150, t2, CheckpointType.MARKER, OptionalLong.empty());
    final var backup3 = entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var meta = metadata(1, List.of(backup1, marker, backup3), List.of(new RangeEntry(1, 3)));
    final var from = Instant.parse("2025-01-02T00:00:00Z");

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), from, t2, null);

    // then - the restore starts from the backup before the marker, as the snapshot of the backup
    // after it is ahead of the marker
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup1.checkpointId(), backup3.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(marker.checkpointPosition());
  }

  @Test
  void shouldRestoreEveryPartitionToTheMarkerWhenTheBackupsAfterItDiffer() {
    // given - backup 20 was never confirmed on partition 2 and backup 25 never on partition 1, so
    // marker 15 is the latest checkpoint common to both partitions that covers the exported
    // positions; each partition's first backup after the marker is a different one
    final var t10 = Instant.parse("2025-01-01T10:00:00Z");
    final var t15 = Instant.parse("2025-01-01T15:00:00Z");
    final var t20 = Instant.parse("2025-01-01T20:00:00Z");
    final var t25 = Instant.parse("2025-01-01T23:00:00Z");
    final var backup10p1 = entry(10, 100, t10, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker15p1 = entry(15, 150, t15, CheckpointType.MARKER, OptionalLong.empty());
    final var backup20p1 =
        entry(20, 200, t20, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var backup10p2 = entry(10, 80, t10, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker15p2 = entry(15, 130, t15, CheckpointType.MARKER, OptionalLong.empty());
    final var backup25p2 =
        entry(25, 260, t25, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(81));
    final var metadataByPartition =
        List.of(
            metadata(
                1, List.of(backup10p1, marker15p1, backup20p1), List.of(new RangeEntry(10, 20))),
            metadata(
                2, List.of(backup10p2, marker15p2, backup25p2), List.of(new RangeEntry(10, 25))));

    // when
    final var result =
        RestorePointResolver.resolve(metadataByPartition, null, null, Map.of(1, 120L, 2, 110L));

    // then - both partitions are restored to the marker, each at its own position of it
    assertThat(result.globalCheckpointId()).isEqualTo(15);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup10p1.checkpointId(), backup20p1.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(marker15p1.checkpointPosition());
    assertThat(result.partitions().get(2).backupIds())
        .containsExactly(backup10p2.checkpointId(), backup25p2.checkpointId());
    assertThat(result.partitions().get(2).checkpointPosition())
        .hasValue(marker15p2.checkpointPosition());
  }

  @Test
  void shouldRestoreToTheMarkerClosestToTo() {
    // given
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = entry(2, 150, t2, CheckpointType.MARKER, OptionalLong.empty());
    final var backup3 = entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var meta = metadata(1, List.of(backup1, marker, backup3), List.of(new RangeEntry(1, 3)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, t2, Map.of());

    // then - the backup after the marker holds it in its log, but the restore ends at the marker
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup1.checkpointId(), backup3.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(marker.checkpointPosition());
  }

  @Test
  void shouldRejectAMarkerTheRestoredLogCannotEndAt() {
    // given - inconsistent metadata: the marker's position is before the backup taken ahead of it,
    // whose snapshot the restore starts from
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = entry(2, 50, t2, CheckpointType.MARKER, OptionalLong.empty());
    final var backup3 = entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var meta = metadata(1, List.of(backup1, marker, backup3), List.of(new RangeEntry(1, 3)));

    // when - then
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), null, t2, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining(
            "Cannot restore partition 1 up to checkpoint 2 at position 50: it must be in [101, 200]");
  }

  @Test
  void shouldStartFromTheLastBackupBeforeTheExportedPositionWhenRestoringToAMarker() {
    // given - two backups before a marker, the exported position between the second and the marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker = entry(3, 250, t3, CheckpointType.MARKER, OptionalLong.empty());
    final var backup4 = entry(4, 300, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var meta =
        metadata(1, List.of(backup1, backup2, marker, backup4), List.of(new RangeEntry(1, 4)));

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, t3, Map.of(1, 220L));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup2.checkpointId(), backup4.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(marker.checkpointPosition());
  }

  @Test
  void shouldRestoreToAMarkerFromTheBackupBeforeItWhenItCoversTheExportedPosition() {
    // given - 'from' and the exported position both lie between the second backup and a marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-04T00:00:00Z");
    final var t4 = Instant.parse("2025-01-05T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker = entry(3, 250, t3, CheckpointType.MARKER, OptionalLong.empty());
    final var backup4 = entry(4, 300, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var meta =
        metadata(1, List.of(backup1, backup2, marker, backup4), List.of(new RangeEntry(1, 4)));
    final var from = Instant.parse("2025-01-03T00:00:00Z");

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), from, t3, Map.of(1, 220L));

    // then - the backup before 'from' that precedes the marker is kept, and covers the position
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds())
        .containsExactly(backup2.checkpointId(), backup4.checkpointId());
    assertThat(result.partitions().get(1).checkpointPosition())
        .hasValue(marker.checkpointPosition());
  }

  @Test
  void shouldNotRestoreToAMarkerWhenTheBackupKeptAfterFromDoesNotCoverTheExportedPosition() {
    // given - 'from' lies between the second backup and a marker, but the exported position lies
    // between the two backups, so only the discarded first backup covers it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-04T00:00:00Z");
    final var t4 = Instant.parse("2025-01-05T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 = entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker = entry(3, 250, t3, CheckpointType.MARKER, OptionalLong.empty());
    final var backup4 = entry(4, 300, t4, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(201));
    final var meta =
        metadata(1, List.of(backup1, backup2, marker, backup4), List.of(new RangeEntry(1, 4)));
    final var from = Instant.parse("2025-01-03T00:00:00Z");

    // when - then
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), from, t3, Map.of(1, 150L)))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("the exporter position 150 is not covered by the first remaining");
  }

  @Test
  void shouldRestoreMarkersOnlyFromTheRangeTheyFollowABackupIn() {
    // given - after a verified gap, the second range starts from a backup sharing the first range's
    // old snapshot, so its log also holds marker 2, which has no backup before it in that range
    final var backup1 = entry(1, 100, day(1), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker2 = entry(2, 150, day(2), CheckpointType.MARKER, OptionalLong.empty());
    final var backup3 =
        entry(3, 200, day(3), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var backup4 = entry(4, 300, day(4), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker5 = entry(5, 350, day(5), CheckpointType.MARKER, OptionalLong.empty());
    final var backup6 =
        entry(6, 400, day(6), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(301));
    final var meta =
        metadata(
            1,
            List.of(backup1, marker2, backup3, backup4, marker5, backup6),
            List.of(new RangeEntry(1, 3), new RangeEntry(4, 6)));

    // when
    final var toMarker2 = RestorePointResolver.resolve(List.of(meta), null, day(2), null);
    final var toMarker5 = RestorePointResolver.resolve(List.of(meta), null, day(5), null);

    // then - each marker is restored from the backups of the range it follows a backup in
    assertThat(toMarker2.globalCheckpointId()).isEqualTo(2);
    assertThat(toMarker2.partitions().get(1).backupIds()).containsExactly(1L, 3L);
    assertThat(toMarker2.partitions().get(1).checkpointPosition()).hasValue(150);
    assertThat(toMarker5.globalCheckpointId()).isEqualTo(5);
    assertThat(toMarker5.partitions().get(1).backupIds()).containsExactly(4L, 6L);
    assertThat(toMarker5.partitions().get(1).checkpointPosition()).hasValue(350);
  }

  @Test
  void shouldReadCheckpointsLinearlyWhenManyRangesShareAnOldSnapshot() {
    // given - 500 ranges after verified gaps, each of a backup sharing the old snapshot at
    // position 1, two markers, and a backup continuing it, so every range's log holds every
    // earlier checkpoint
    final int rangeCount = 500;
    final List<CheckpointEntry> entries = new ArrayList<>();
    final List<RangeEntry> ranges = new ArrayList<>();
    for (int range = 0; range < rangeCount; range++) {
      final long first = 4L * range + 1;
      entries.add(
          entry(
              first, first * 10, day(first), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)));
      entries.add(
          entry(
              first + 1,
              (first + 1) * 10,
              day(first + 1),
              CheckpointType.MARKER,
              OptionalLong.empty()));
      entries.add(
          entry(
              first + 2,
              (first + 2) * 10,
              day(first + 2),
              CheckpointType.MARKER,
              OptionalLong.empty()));
      entries.add(
          entry(
              first + 3,
              (first + 3) * 10,
              day(first + 3),
              CheckpointType.SCHEDULED_BACKUP,
              OptionalLong.of(first * 10 + 1)));
      ranges.add(new RangeEntry(first, first + 3));
    }
    final var checkpoints = new CountingCheckpoints(entries);
    final var meta = metadata(1, checkpoints, ranges);

    // when
    final var result = RestorePointResolver.resolve(List.of(meta), null, null, null);

    // then - each range reads only its own checkpoints, far fewer than every checkpoint per range
    assertThat(result.globalCheckpointId()).isEqualTo(2_000);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1_997L, 2_000L);
    assertThat(checkpoints.reads()).isLessThan(rangeCount * entries.size() / 10);
  }

  private static Instant day(final long day) {
    return Instant.parse("2025-01-01T00:00:00Z").plus(Duration.ofDays(day));
  }

  @Test
  void shouldRejectGapBetweenBackupsWhoseContiguityIsNotConfirmed() {
    // given - only a confirmed contiguity exempts a backup from its first log position check
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var cp1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(50));
    final var cp2 =
        new CheckpointEntry(
            2,
            500,
            t2,
            CheckpointType.SCHEDULED_BACKUP,
            OptionalLong.of(400),
            java.util.Optional.of(false));
    final var meta = metadata(1, List.of(cp1, cp2), List.of(new RangeEntry(1, 2)));

    // when - then
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), null, null, Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isBackupsInconsistent)
        .hasMessageContaining("Unexpected data gaps");
  }

  @Test
  void shouldRestoreToAMarkerAfterTheLastBackupThatTheUploadedLogCovers() {
    // given - two markers after the last backup; the uploaded log covers only the first
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var covered = marker(2, 150, t2);
    final var uncovered = marker(3, 180, t3);
    final var meta =
        metadata(1, List.of(backup, covered, uncovered), List.of(new RangeEntry(1, 1)));
    final var from = Instant.parse("2025-01-01T12:00:00Z");

    // when - the time range starts after the backup and ends at the uncovered marker
    final var result =
        RestorePointResolver.resolve(List.of(meta), from, t3, null, Map.of(1, tail(1, 160)));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(150);
  }

  @Test
  void shouldKeepTheLastBackupsTimeWhenContinuingItsRangeToAMarkerTakenBeforeItWasConfirmed() {
    // given - backup 2 is confirmed at 10:00:10, after marker 3 was taken at 10:00:08
    final var t1 = Instant.parse("2025-01-01T10:00:00Z");
    final var confirmed = Instant.parse("2025-01-01T10:00:10Z");
    final var markerTaken = Instant.parse("2025-01-01T10:00:08Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 =
        entry(2, 200, confirmed, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker = marker(3, 250, markerTaken);
    final var meta = metadata(1, List.of(backup1, backup2, marker), List.of(new RangeEntry(1, 2)));

    // when - the time range starts between the marker and the backup's confirmation
    final var result =
        RestorePointResolver.resolve(
            List.of(meta),
            Instant.parse("2025-01-01T10:00:09Z"),
            Instant.parse("2025-01-01T10:00:11Z"),
            null,
            Map.of(1, tail(2, 260)));

    // then - the range still holds the backup, which is closest to `to`
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(2L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(200);
  }

  @Test
  void shouldRestoreAMarkerAfterTheLastStreamingBackupThroughThatBackup() {
    // given - streaming backup 2 continues backup 1 although its log starts at its own snapshot
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 =
        new CheckpointEntry(
            2,
            200,
            t2,
            CheckpointType.SCHEDULED_BACKUP,
            OptionalLong.of(150),
            java.util.Optional.of(true));
    final var marker = marker(3, 250, t3);
    final var meta = metadata(1, List.of(backup1, backup2, marker), List.of(new RangeEntry(1, 2)));

    // when
    final var result =
        RestorePointResolver.resolve(List.of(meta), t1, t3, null, Map.of(1, tail(2, 250)));

    // then - the restore passes backup 2's checkpoint, which it has to find in the log
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L, 2L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(250);
  }

  @Test
  void shouldNotRestoreAfterTheLastBackupWithoutAnUploadedLog() {
    // given
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = marker(2, 150, t2);
    final var meta = metadata(1, List.of(backup, marker), List.of(new RangeEntry(1, 1)));
    final var from = Instant.parse("2025-01-01T12:00:00Z");

    // when - then - the range ends at its backup, before `from`
    assertThatThrownBy(() -> RestorePointResolver.resolve(List.of(meta), from, t2, null))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found");
  }

  @Test
  void shouldRestoreToACoveredMarkerWhenTheExportedPositionIsPastTheLastBackup() {
    // given - the RDBMS exported past the last backup, up to before the covered marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = marker(2, 150, t2);
    final var meta = metadata(1, List.of(backup, marker), List.of(new RangeEntry(1, 1)));

    // when
    final var result =
        RestorePointResolver.resolve(
            List.of(meta), null, null, Map.of(1, 120L), Map.of(1, tail(1, 150)));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(150);
  }

  @Test
  void shouldNotRestoreToAnUncoveredMarkerWhenTheExportedPositionIsPastTheLastBackup() {
    // given - the uploaded log ends before the only marker after the exported position
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker = marker(2, 150, t2);
    final var meta = metadata(1, List.of(backup, marker), List.of(new RangeEntry(1, 1)));

    // when - then
    assertThatThrownBy(
            () ->
                RestorePointResolver.resolve(
                    List.of(meta), null, null, Map.of(1, 120L), Map.of(1, tail(1, 149))))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found");
  }

  @Test
  void shouldNotExtendAnEarlierRangeWithTheUploadedLogOfTheLatestRange() {
    // given - a marker after the first range's backup, and the latest range's log covering it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker2 = marker(2, 150, t2);
    final var backup3 = entry(3, 300, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(250));
    final var marker4 = marker(4, 350, t4);
    final var meta =
        metadata(
            1,
            List.of(backup1, marker2, backup3, marker4),
            List.of(new RangeEntry(1, 1), new RangeEntry(3, 3)));
    final var uploadedLogTails = Map.of(1, tail(3, 400));

    // when - then - the first range still ends at its backup, before `from`
    final var afterBackup1 = Instant.parse("2025-01-01T12:00:00Z");
    assertThatThrownBy(
            () ->
                RestorePointResolver.resolve(
                    List.of(meta), afterBackup1, t2, null, uploadedLogTails))
        .isInstanceOf(IllegalStateException.class)
        .satisfies(RestorePointResolverTest::isRestorePointUnavailable)
        .hasMessageContaining("No usable range found");

    // and - the latest range is extended up to the marker after its backup
    final var result = RestorePointResolver.resolve(List.of(meta), t3, t4, null, uploadedLogTails);
    assertThat(result.globalCheckpointId()).isEqualTo(4);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(3L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(350);
  }

  @Test
  void shouldNotExtendARangePastTheNextBackup() {
    // given - a backup outside of any range follows the range's backup, and a marker follows it
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");
    final var backup1 = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var marker2 = marker(2, 150, t2);
    final var backup3 = entry(3, 200, t3, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker4 = marker(4, 250, t4);
    final var meta =
        metadata(1, List.of(backup1, marker2, backup3, marker4), List.of(new RangeEntry(1, 1)));

    // when
    final var result =
        RestorePointResolver.resolve(List.of(meta), t1, t4, null, Map.of(1, tail(1, 400)));

    // then - the marker after the next backup is not restorable from the range's backup
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(150);
  }

  @Test
  void shouldNotRestoreToAMarkerTakenWithMorePartitionsThanTheBackup() {
    // given - the group scaled up after the backup, before the marker
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var scaledUp = marker(2, 150, t2, OptionalInt.of(TAIL_PARTITION_COUNT + 2));
    final var meta = metadata(1, List.of(backup, scaledUp), List.of(new RangeEntry(1, 1)));

    // when
    final var result =
        RestorePointResolver.resolve(List.of(meta), t1, t2, null, Map.of(1, tail(1, 160)));

    // then - restoring the marker would wipe the partitions the backup does not hold
    assertThat(result.globalCheckpointId()).isEqualTo(1);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(100);
  }

  @Test
  void shouldNotRestoreToAMarkerThatRecordedNoPartitionCount() {
    // given - a marker taken while scaling, or by a broker that did not record the count
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var unknown = marker(2, 150, t2, OptionalInt.empty());
    final var meta = metadata(1, List.of(backup, unknown), List.of(new RangeEntry(1, 1)));

    // when
    final var result =
        RestorePointResolver.resolve(List.of(meta), t1, t2, null, Map.of(1, tail(1, 160)));

    // then - it cannot prove the group still had the backup's partitions
    assertThat(result.globalCheckpointId()).isEqualTo(1);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(100);
  }

  @Test
  void shouldStopContinuingARangeAtTheFirstMarkerTakenWithAnotherPartitionCount() {
    // given - a marker with the backup's partitions, then one with others, then another
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var t4 = Instant.parse("2025-01-04T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var meta =
        metadata(
            1,
            List.of(
                backup,
                marker(2, 150, t2),
                marker(3, 160, t3, OptionalInt.of(TAIL_PARTITION_COUNT + 2)),
                marker(4, 170, t4)),
            List.of(new RangeEntry(1, 1)));

    // when
    final var result =
        RestorePointResolver.resolve(List.of(meta), t1, t4, null, Map.of(1, tail(1, 200)));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(2);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(150);
  }

  @Test
  void shouldContinueARangePastAMarkerThatRecordedNoPartitionCountToALaterMarker() {
    // given - after an upgrade, the backup is followed by a marker an 8.10 broker took without a
    // partition count, then one taken with the backup's partitions
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-04T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var meta =
        metadata(
            1,
            List.of(backup, marker(2, 150, t2, OptionalInt.empty()), marker(3, 170, t3)),
            List.of(new RangeEntry(1, 1)));

    // when
    final var latest =
        RestorePointResolver.resolve(List.of(meta), t1, null, null, Map.of(1, tail(1, 200)));
    final var closestToTheUncountedMarker =
        RestorePointResolver.resolve(List.of(meta), t1, t2, null, Map.of(1, tail(1, 200)));

    // then - the later marker is restorable, the uncounted one never is
    assertThat(latest.globalCheckpointId()).isEqualTo(3);
    assertThat(latest.partitions().get(1).checkpointPosition()).hasValue(170);
    assertThat(closestToTheUncountedMarker.globalCheckpointId()).isEqualTo(1);
    assertThat(closestToTheUncountedMarker.partitions().get(1).checkpointPosition()).hasValue(100);
  }

  @Test
  void shouldOnlyContinueTheLatestRangeToAMarkerTakenWithAtMostTheGivenPartitionCount() {
    // given
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var ranges = List.of(new RangeEntry(1, 1));

    // when - then
    assertThat(
            RestorePointResolver.mayContinueLatestRange(
                metadata(1, List.of(backup, marker(2, 150, t2)), ranges),
                t1,
                null,
                TAIL_PARTITION_COUNT))
        .isTrue();
    assertThat(
            RestorePointResolver.mayContinueLatestRange(
                metadata(1, List.of(backup, marker(2, 150, t2)), ranges),
                t1,
                null,
                TAIL_PARTITION_COUNT + 2))
        .isTrue();
    assertThat(
            RestorePointResolver.mayContinueLatestRange(
                metadata(1, List.of(backup, marker(2, 150, t2)), ranges),
                t1,
                null,
                TAIL_PARTITION_COUNT - 1))
        .isFalse();
    assertThat(
            RestorePointResolver.mayContinueLatestRange(
                metadata(1, List.of(backup, marker(2, 150, t2, OptionalInt.empty())), ranges),
                t1,
                null,
                TAIL_PARTITION_COUNT))
        .isFalse();
    assertThat(
            RestorePointResolver.mayContinueLatestRange(
                metadata(
                    1,
                    List.of(backup, marker(2, 150, t2, OptionalInt.empty()), marker(3, 160, t2)),
                    ranges),
                t1,
                null,
                TAIL_PARTITION_COUNT))
        .isTrue();
  }

  @Test
  void shouldSkipOldCheckpointsWhenContinuingTheLatestRange() {
    // given - only the final backup and marker are in the range
    final List<CheckpointEntry> entries = new ArrayList<>();
    for (int id = 1; id < 2_000; id++) {
      entries.add(marker(id, id, day(id)));
    }
    entries.add(
        entry(2_000, 2_000, day(2_000), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)));
    entries.add(marker(2_001, 2_001, day(2_001)));
    final var checkpoints = new CountingCheckpoints(entries);
    final var meta = metadata(1, checkpoints, List.of(new RangeEntry(2_000, 2_000)));

    // when
    final var continues =
        RestorePointResolver.hasMarkerAfterLatestRangeTakenWith(meta, TAIL_PARTITION_COUNT);
    final var result =
        RestorePointResolver.resolve(
            List.of(meta), null, null, null, Map.of(1, tail(2_000, 2_001)));

    // then
    assertThat(continues).isTrue();
    assertThat(result.globalCheckpointId()).isEqualTo(2_001);
    assertThat(checkpoints.reads()).isLessThan(100);
  }

  @Test
  void shouldOnlyFindAMarkerAfterTheLatestRangeTakenWithTheBackupsPartitionCount() {
    // given
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var backup = entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var ranges = List.of(new RangeEntry(1, 1));
    final var meta =
        metadata(
            1,
            List.of(backup, marker(2, 150, t2, OptionalInt.empty()), marker(3, 160, t2)),
            ranges);

    // when - then
    assertThat(RestorePointResolver.hasMarkerAfterLatestRangeTakenWith(meta, TAIL_PARTITION_COUNT))
        .isTrue();
    assertThat(
            RestorePointResolver.hasMarkerAfterLatestRangeTakenWith(meta, TAIL_PARTITION_COUNT + 2))
        .isFalse();
    assertThat(
            RestorePointResolver.hasMarkerAfterLatestRangeTakenWith(
                metadata(1, List.of(backup), ranges), TAIL_PARTITION_COUNT))
        .isFalse();
  }

  @Test
  void shouldRestoreEveryPartitionToAMarkerAfterItsLastBackup() {
    // given - the partitions took their last backups and the marker at different positions
    final var t1 = Instant.parse("2025-01-01T00:00:00Z");
    final var t2 = Instant.parse("2025-01-02T00:00:00Z");
    final var t3 = Instant.parse("2025-01-03T00:00:00Z");
    final var meta1 =
        metadata(
            1,
            List.of(
                entry(1, 100, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
                entry(2, 200, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101)),
                marker(3, 250, t3)),
            List.of(new RangeEntry(1, 2)));
    final var meta2 =
        metadata(
            2,
            List.of(
                entry(1, 10, t1, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
                entry(2, 20, t2, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(11)),
                marker(3, 25, t3)),
            List.of(new RangeEntry(1, 2)));

    // when
    final var result =
        RestorePointResolver.resolve(
            List.of(meta1, meta2), t1, t3, null, Map.of(1, tail(2, 260), 2, tail(2, 25)));

    // then
    assertThat(result.globalCheckpointId()).isEqualTo(3);
    assertThat(result.partitions().get(1).backupIds()).containsExactly(1L, 2L);
    assertThat(result.partitions().get(1).checkpointPosition()).hasValue(250);
    assertThat(result.partitions().get(2).backupIds()).containsExactly(1L, 2L);
    assertThat(result.partitions().get(2).checkpointPosition()).hasValue(25);
  }

  /** A marker taken while the group had {@link #TAIL_PARTITION_COUNT} partitions. */
  private static CheckpointEntry marker(
      final long id, final long position, final Instant timestamp) {
    return marker(id, position, timestamp, OptionalInt.of(TAIL_PARTITION_COUNT));
  }

  private static CheckpointEntry marker(
      final long id,
      final long position,
      final Instant timestamp,
      final OptionalInt numberOfPartitions) {
    return new CheckpointEntry(
        id,
        position,
        timestamp,
        CheckpointType.MARKER,
        OptionalLong.empty(),
        Optional.empty(),
        numberOfPartitions);
  }

  /** The uploaded log past a backup taken with {@link #TAIL_PARTITION_COUNT} partitions. */
  private static UploadedLogTail tail(final long rangeEndBackupId, final long latestPosition) {
    return new UploadedLogTail(rangeEndBackupId, latestPosition, TAIL_PARTITION_COUNT);
  }

  private static CheckpointEntry entry(
      final long id,
      final long position,
      final Instant timestamp,
      final CheckpointType type,
      final OptionalLong firstLogPosition) {
    return new CheckpointEntry(id, position, timestamp, type, firstLogPosition);
  }

  /** Metadata of partition 1 as a broker syncs it to the backup store and a restore loads it. */
  private static BackupMetadata syncedMetadata(
      final List<Checkpoint> checkpoints, final List<BackupRange> ranges) {
    final var store = new TestRestorableBackupStore();
    final var syncer =
        new BackupMetadataSyncer(
            1, store, new SimpleMeterRegistry(), Optional::empty, new TestConcurrencyControl(true));
    syncer.store(new BackupMetadataSnapshot(1, checkpoints, ranges)).join();
    return BackupMetadataSyncer.load(store, 1, Runnable::run).join().orElseThrow();
  }

  private static BackupMetadata metadata(
      final int partitionId,
      final List<CheckpointEntry> checkpoints,
      final List<RangeEntry> ranges) {
    return new BackupMetadata(1, partitionId, Instant.EPOCH, checkpoints, ranges);
  }

  /** The checkpoints of a partition, counting how often an entry is read. */
  private static final class CountingCheckpoints extends AbstractList<CheckpointEntry>
      implements RandomAccess {

    private final List<CheckpointEntry> checkpoints;
    private final AtomicInteger reads = new AtomicInteger();

    private CountingCheckpoints(final List<CheckpointEntry> checkpoints) {
      this.checkpoints = checkpoints;
    }

    int reads() {
      return reads.get();
    }

    @Override
    public CheckpointEntry get(final int index) {
      reads.incrementAndGet();
      return checkpoints.get(index);
    }

    @Override
    public int size() {
      return checkpoints.size();
    }
  }
}

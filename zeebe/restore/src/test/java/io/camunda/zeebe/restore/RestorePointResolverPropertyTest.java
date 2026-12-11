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

import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.RestoreFailure.InvalidState;
import io.camunda.zeebe.restore.RestorePointModel.Reason;
import io.camunda.zeebe.restore.RestorePointModel.Rejected;
import io.camunda.zeebe.restore.RestorePointModel.Resolution;
import io.camunda.zeebe.restore.RestorePointModel.Resolved;
import io.camunda.zeebe.restore.RestorePointResolver.RestorableBackups;
import io.camunda.zeebe.restore.RestorePointResolver.UploadedLogTail;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tag;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;
import org.jspecify.annotations.Nullable;

/**
 * Compares {@link RestorePointResolver} with {@link RestorePointModel} on backup metadata that a
 * simulated cluster writes: checkpoints taken on every partition, backups that fail on some of
 * them, compaction that leaves gaps between backups, and backups deleted later, which shrink and
 * split ranges. The time range and exported positions are drawn from the timestamps and positions
 * of that history, so they hit its boundaries. A partition's log can be uploaded past the last
 * backup of one of its ranges, usually the latest, up to a position near a later checkpoint, so a
 * marker after that backup can be restored.
 */
final class RestorePointResolverPropertyTest {

  private static final Instant START = Instant.parse("2025-01-01T00:00:00Z");
  private static final int MAX_PARTITIONS = 3;

  /** Fixed-seed scenarios so normal builds stay deterministic and fast. */
  @Property(tries = 200, seed = "69091")
  void shouldResolveTheRestorePointOfTheModel(
      @ForAll("histories") final History history, @ForAll("queries") final Query query) {
    verifyResolveMatchesModel(history, query);
  }

  /** More scenarios with a fresh seed on every property-test run. */
  @Tag("randomized")
  @Property(tries = 1_000)
  void shouldResolveTheRestorePointOfTheModelWithRandomSeeds(
      @ForAll("histories") final History history, @ForAll("queries") final Query query) {
    verifyResolveMatchesModel(history, query);
  }

  /** The latest restore point must also resolve after every step of the history. */
  @Property(tries = 200, seed = "69091")
  void shouldResolveTheLatestRestorePointOfTheModelAfterEveryStep(
      @ForAll("histories") final History history) {
    verifyLatestAfterEveryStep(history);
  }

  /** Randomized prefix resolution across every step of generated histories. */
  @Tag("randomized")
  @Property(tries = 1_000)
  void shouldResolveTheLatestRestorePointOfTheModelAfterEveryStepWithRandomSeeds(
      @ForAll("histories") final History history) {
    verifyLatestAfterEveryStep(history);
  }

  private static void verifyResolveMatchesModel(final History history, final Query query) {
    // given
    final var metadata = history.metadata();
    final var uploadedLogTails = query.uploadedLogTails(history);

    // when - then
    final var expected =
        assertResolvesLikeTheModel(
            metadata,
            query.from(history),
            query.to(history),
            query.exportedPositions(history),
            uploadedLogTails);
    Statistics.label("outcome").collect(outcomeOf(expected));
    Statistics.label("partitions").collect(metadata.size());
    Statistics.label("ranges on partition 1").collect(metadata.getFirst().ranges().size());
  }

  private static void verifyLatestAfterEveryStep(final History history) {
    for (int steps = 1; steps <= history.steps().size(); steps++) {
      final var metadata =
          new History(history.partitionCount(), history.steps().subList(0, steps)).metadata();

      Statistics.label("latest outcome")
          .collect(outcomeOf(assertResolvesLikeTheModel(metadata, null, null, null, Map.of())));
    }
  }

  private static String outcomeOf(final Resolution resolution) {
    return switch (resolution) {
      case final Resolved ignored -> "resolved";
      case final Rejected rejected -> "rejected: " + rejected.reason();
    };
  }

  private static Resolution assertResolvesLikeTheModel(
      final List<BackupMetadata> metadata,
      final @Nullable Instant from,
      final @Nullable Instant to,
      final @Nullable Map<Integer, Long> exportedPositions,
      final Map<Integer, UploadedLogTail> uploadedLogTails) {
    final var expected =
        RestorePointModel.resolve(metadata, from, to, exportedPositions, uploadedLogTails);
    switch (expected) {
      case final Resolved resolved -> {
        final var actual =
            RestorePointResolver.resolve(metadata, from, to, exportedPositions, uploadedLogTails);
        assertThat(actual)
            .describedAs(
                "metadata=%s, from=%s, to=%s, exportedPositions=%s, uploadedLogTails=%s",
                metadata, from, to, exportedPositions, uploadedLogTails)
            .isEqualTo(resolved.backups());
        assertRestorable(metadata, actual, exportedPositions, uploadedLogTails);
      }
      case final Rejected rejected ->
          assertThatThrownBy(
                  () ->
                      RestorePointResolver.resolve(
                          metadata, from, to, exportedPositions, uploadedLogTails),
                  "expected a rejection, as the model rejects with '%s', for metadata=%s, from=%s, to=%s, exportedPositions=%s, uploadedLogTails=%s",
                  rejected.detail(),
                  metadata,
                  from,
                  to,
                  exportedPositions,
                  uploadedLogTails)
              .isInstanceOfSatisfying(
                  InvalidState.class,
                  failure ->
                      assertThat(failure.reason()).isEqualTo(failureReasonOf(rejected.reason())))
              .hasMessageContaining(messageOf(rejected.reason()));
    }
    return expected;
  }

  /**
   * The failure reason the resolver names for a reason of the model: gaps or a missing backup after
   * a restorable checkpoint make the backups inconsistent, all others leave the restore point
   * unavailable.
   */
  private static RestoreFailure.Reason failureReasonOf(final Reason reason) {
    return switch (reason) {
      case NO_RANGE, NO_RESTORE_POINT, START_PAST_EXPORTED, LOG_CANNOT_END ->
          RestoreFailure.Reason.RESTORE_POINT_UNAVAILABLE;
      case NO_BACKUP_AFTER, GAP -> RestoreFailure.Reason.BACKUPS_INCONSISTENT;
    };
  }

  /** What the resolver's message says for a reason of the model. */
  private static String messageOf(final Reason reason) {
    return switch (reason) {
      case NO_RANGE -> "No usable range found for partition";
      case NO_RESTORE_POINT -> "Could not find common checkpoint across partitions";
      case NO_BACKUP_AFTER -> "does not cover the common checkpoint";
      case GAP -> "Unexpected data gaps";
      case START_PAST_EXPORTED -> "is not covered by the first remaining backup";
      case LOG_CANNOT_END -> "where a log restored from backups";
    };
  }

  /**
   * Backups are stamped when confirmed and markers when taken, so a marker taken while the last
   * backup of a range was uploaded is stamped before it. Continuing that range to the marker must
   * keep the time the backup covered. The generated histories never stamp a marker before the
   * backup preceding it.
   */
  @Example
  void shouldKeepTheLastBackupsTimeWhenContinuingItsRangeToAMarkerStampedBeforeIt() {
    // given - backup 2 is confirmed at 10s, after marker 3 was taken at 8s
    final var backup1 =
        new CheckpointEntry(1, 100, START, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
    final var backup2 =
        new CheckpointEntry(
            2, 200, START.plusSeconds(10), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101));
    final var marker =
        new CheckpointEntry(
            3,
            250,
            START.plusSeconds(8),
            CheckpointType.MARKER,
            OptionalLong.empty(),
            Optional.empty(),
            OptionalInt.of(1));
    final var metadata =
        List.of(
            new BackupMetadata(
                BackupMetadata.VERSION,
                1,
                START,
                List.of(backup1, backup2, marker),
                List.of(new RangeEntry(1, 2))));
    final var from = START.plusSeconds(9);
    final var to = START.plusSeconds(11);
    final var uploadedLogTails = Map.of(1, new UploadedLogTail(2, 260, 1));

    // when
    final var expected = RestorePointModel.resolve(metadata, from, to, null, uploadedLogTails);

    // then
    assertThat(expected)
        .isInstanceOfSatisfying(
            Resolved.class,
            resolved -> {
              assertThat(resolved.backups().globalCheckpointId()).isEqualTo(2);
              assertThat(RestorePointResolver.resolve(metadata, from, to, null, uploadedLogTails))
                  .isEqualTo(resolved.backups());
            });
  }

  /**
   * A marker after the last backup taken with another partition count than that backup, or with
   * none, ends the range at the backup: restoring the marker could wipe partitions the backup does
   * not hold. The generated histories take such markers, but rarely restore past a backup to one.
   */
  @Example
  void shouldNotContinueARangeToAMarkerTakenWithAnotherPartitionCount() {
    for (final var markerPartitions :
        List.of(MarkerPartitions.UNKNOWN, MarkerPartitions.SCALED_UP)) {
      // given - a backup taken with one partition, and a marker after it the uploaded log covers
      final var backup =
          new CheckpointEntry(1, 100, START, CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1));
      final var marker =
          new CheckpointEntry(
              2,
              150,
              START.plusSeconds(10),
              CheckpointType.MARKER,
              OptionalLong.empty(),
              Optional.empty(),
              markerPartitions.numberOfPartitions(1));
      final var metadata =
          List.of(
              new BackupMetadata(
                  BackupMetadata.VERSION,
                  1,
                  START,
                  List.of(backup, marker),
                  List.of(new RangeEntry(1, 1))));
      final var uploadedLogTails = Map.of(1, new UploadedLogTail(1, 200, 1));

      // when
      final var expected =
          RestorePointModel.resolve(
              metadata, START, marker.checkpointTimestamp(), null, uploadedLogTails);

      // then
      assertThat(expected)
          .describedAs("a marker taken with %s partitions", markerPartitions)
          .isInstanceOfSatisfying(
              Resolved.class,
              resolved -> {
                assertThat(resolved.backups().globalCheckpointId()).isEqualTo(1);
                assertThat(
                        RestorePointResolver.resolve(
                            metadata, START, marker.checkpointTimestamp(), null, uploadedLogTails))
                    .isEqualTo(resolved.backups());
              });
    }
  }

  /**
   * Checks what makes a resolved restore usable, independent of which restore point was chosen:
   * every partition restores consecutive, gap free backups it holds, and its restored log ends at
   * the restore point as that partition recorded it: at or before its last backup, or at a marker
   * after it that the log uploaded past that backup covers.
   */
  private static void assertRestorable(
      final List<BackupMetadata> metadata,
      final RestorableBackups restorable,
      final @Nullable Map<Integer, Long> exportedPositions,
      final Map<Integer, UploadedLogTail> uploadedLogTails) {
    assertThat(restorable.partitions().keySet())
        .containsExactlyInAnyOrderElementsOf(
            metadata.stream().map(BackupMetadata::partitionId).toList());
    for (final var partition : metadata) {
      final var restore = restorable.partitions().get(partition.partitionId());
      final var byId = new TreeMap<Long, CheckpointEntry>();
      partition
          .checkpoints()
          .forEach(checkpoint -> byId.put(checkpoint.checkpointId(), checkpoint));
      final var restorePoint = byId.get(restorable.globalCheckpointId());
      assertThat(restorePoint).describedAs("restore point on partition").isNotNull();
      assertThat(restore.checkpointPosition()).hasValue(restorePoint.checkpointPosition());

      final var backups =
          byId
              .subMap(restore.backupIds().first(), true, restore.backupIds().last(), true)
              .values()
              .stream()
              .filter(checkpoint -> checkpoint.checkpointType().shouldCreateBackup())
              .toList();
      assertThat(backups)
          .describedAs("consecutive backups of partition %d", partition.partitionId())
          .extracting(CheckpointEntry::checkpointId)
          .containsExactlyElementsOf(restore.backupIds());
      for (int i = 1; i < backups.size(); i++) {
        assertThat(RestorePointModel.continues(backups.get(i), backups.get(i - 1)))
            .describedAs(
                "backup %d continues backup %d",
                backups.get(i).checkpointId(), backups.get(i - 1).checkpointId())
            .isTrue();
        if (backups.get(i).getFirstLogPositionOrDefault()
            > backups.get(i - 1).checkpointPosition() + 1) {
          Statistics.label("restored backups")
              .collect("explicitly contiguous past the previous checkpoint");
        }
      }
      final var lastBackup = backups.getLast();
      if (restorePoint.checkpointId() > lastBackup.checkpointId()) {
        Statistics.label("restore point").collect("marker after the last backup");
        final var tail = uploadedLogTails.get(partition.partitionId());
        assertThat(restorePoint.checkpointType().shouldCreateBackup()).isFalse();
        assertThat(tail)
            .describedAs("log uploaded past backup %d", lastBackup.checkpointId())
            .isNotNull()
            .extracting(UploadedLogTail::rangeEndBackupId)
            .isEqualTo(lastBackup.checkpointId());
        assertThat(restorePoint.checkpointPosition())
            .isLessThanOrEqualTo(tail.latestUploadedPosition());
        assertThat(restorePoint.numberOfPartitions())
            .describedAs("partitions marker %d was taken with", restorePoint.checkpointId())
            .hasValue(tail.numberOfPartitions());
      } else {
        Statistics.label("restore point").collect("at or before the last backup");
        if (backups.size() == 1) {
          assertThat(restorePoint).isEqualTo(lastBackup);
        }
      }
      if (backups.size() > 1) {
        assertThat(restorePoint.checkpointPosition())
            .isGreaterThan(backups.get(backups.size() - 2).checkpointPosition());
      }
      final var exported =
          exportedPositions == null ? null : exportedPositions.get(partition.partitionId());
      if (exported != null) {
        assertThat(restorePoint.checkpointPosition()).isGreaterThanOrEqualTo(exported);
      }
    }
  }

  @Provide
  Arbitrary<History> histories() {
    final var partitionEvent =
        Combinators.combine(
                Arbitraries.integers().between(1, 40),
                Arbitraries.integers().between(0, 59),
                Arbitraries.frequency(Tuple.of(5, true), Tuple.of(1, false)),
                Arbitraries.oneOf(Arbitraries.just(0), Arbitraries.integers().between(0, 100)),
                Arbitraries.frequency(Tuple.of(2, false), Tuple.of(1, true)))
            .as(PartitionEvent::new);
    final var checkpoint =
        Combinators.combine(
                Arbitraries.frequency(
                    Tuple.of(1, CheckpointType.MARKER),
                    Tuple.of(2, CheckpointType.SCHEDULED_BACKUP),
                    Tuple.of(1, CheckpointType.MANUAL_BACKUP)),
                Arbitraries.integers().between(1, 3),
                Arbitraries.integers().between(1, 120),
                partitionEvent.list().ofSize(MAX_PARTITIONS),
                Arbitraries.frequency(
                    Tuple.of(4, MarkerPartitions.GROUP),
                    Tuple.of(1, MarkerPartitions.UNKNOWN),
                    Tuple.of(1, MarkerPartitions.SCALED_UP)))
            .as(TakeCheckpoint::new);
    final var deletion = Arbitraries.integers().between(0, 20).map(DeleteBackup::new);
    final var step =
        Arbitraries.frequencyOf(
            Tuple.of(5, checkpoint.map(Step.class::cast)),
            Tuple.of(1, deletion.map(Step.class::cast)));
    return Combinators.combine(
            Arbitraries.integers().between(1, MAX_PARTITIONS),
            step.list().ofMinSize(2).ofMaxSize(15))
        .as(History::new);
  }

  @Provide
  Arbitrary<Query> queries() {
    final var exported =
        Combinators.combine(
                Arbitraries.frequency(
                    Tuple.of(1, PositionKind.NOTHING_EXPORTED),
                    Tuple.of(8, PositionKind.NEAR_CHECKPOINT),
                    Tuple.of(4, PositionKind.NEAR_FIRST_LOG_POSITION),
                    Tuple.of(1, PositionKind.ANYWHERE)),
                Arbitraries.integers().between(0, 50),
                Arbitraries.integers().between(-1, 1))
            .as(PositionChoice::new);
    final var tail =
        Combinators.combine(
                Arbitraries.frequency(
                    Tuple.of(2, TailKind.NONE),
                    Tuple.of(3, TailKind.LATEST_RANGE),
                    Tuple.of(1, TailKind.ANY_RANGE)),
                Arbitraries.integers().between(0, 50),
                Arbitraries.integers().between(0, 50),
                Arbitraries.integers().between(-1, 1))
            .as(TailChoice::new);
    // a time of a restore has to lie in a range on every partition, so most queries leave it out
    return Combinators.combine(
            timeChoice(20),
            timeChoice(3),
            Arbitraries.frequency(Tuple.of(1, true), Tuple.of(2, false)),
            exported.list().ofSize(MAX_PARTITIONS),
            tail.list().ofSize(MAX_PARTITIONS))
        .as(Query::new);
  }

  private static Arbitrary<TimeChoice> timeChoice(final int noneWeight) {
    return Combinators.combine(
            Arbitraries.frequency(
                Tuple.of(noneWeight, TimeKind.NONE),
                Tuple.of(2, TimeKind.AT),
                Tuple.of(1, TimeKind.JUST_BEFORE),
                Tuple.of(1, TimeKind.JUST_AFTER),
                Tuple.of(2, TimeKind.HALFWAY_TO_NEXT),
                Tuple.of(1, TimeKind.BEFORE_ALL),
                Tuple.of(1, TimeKind.AFTER_ALL)),
            Arbitraries.integers().between(0, 50))
        .as(TimeChoice::new);
  }

  /** A step of the simulated cluster, applied to every partition. */
  sealed interface Step permits TakeCheckpoint, DeleteBackup {}

  /**
   * Takes a checkpoint: a marker, or a backup that each partition records only if it succeeded
   * there. A marker records the partition count the group had when it was taken.
   */
  record TakeCheckpoint(
      CheckpointType type,
      int idIncrement,
      int minutesLater,
      List<PartitionEvent> partitions,
      MarkerPartitions markerPartitions)
      implements Step {

    @Override
    public String toString() {
      return "TakeCheckpoint[%s, id +%d, +%d min, %s]"
          .formatted(
              type.shouldCreateBackup() ? type : type + " " + markerPartitions,
              idIncrement,
              minutesLater,
              partitions);
    }
  }

  /**
   * The partition count a marker records: the group's, none as while scaling or on an older broker,
   * or more than the group's backups hold, as after a scale-up the restore predates.
   */
  enum MarkerPartitions {
    GROUP,
    UNKNOWN,
    SCALED_UP;

    OptionalInt numberOfPartitions(final int partitionCount) {
      return switch (this) {
        case GROUP -> OptionalInt.of(partitionCount);
        case UNKNOWN -> OptionalInt.empty();
        case SCALED_UP -> OptionalInt.of(partitionCount + 1);
      };
    }
  }

  /**
   * What a partition does up to a checkpoint: write some records, record the checkpoint a little
   * later than the others, and compact part of its log. A partition that misses the checkpoint, or
   * whose backup fails, records nothing. A streaming backup is verified to continue the previous
   * backup through the uploaded log, so its first log position, that of its own snapshot, may lie
   * past the previous backup's checkpoint.
   */
  record PartitionEvent(
      int recordsWritten,
      int secondsLate,
      boolean recorded,
      int percentCompacted,
      boolean streaming) {

    @Override
    public String toString() {
      return "(%d records, %ds late, %s, %d%% compacted%s)"
          .formatted(
              recordsWritten,
              secondsLate,
              recorded ? "recorded" : "missed",
              percentCompacted,
              streaming ? ", streaming" : "");
    }
  }

  /** Deletes one of the backups taken so far, on every partition. */
  record DeleteBackup(int backupSelector) implements Step {}

  /** The metadata a cluster of {@code partitionCount} partitions writes for the given steps. */
  record History(int partitionCount, List<Step> steps) {

    List<BackupMetadata> metadata() {
      final var partitions =
          IntStream.rangeClosed(1, partitionCount).mapToObj(SimulatedPartition::new).toList();
      final var backupIds = new TreeSet<Long>();
      var checkpointId = 0L;
      var time = START;
      for (final var step : steps) {
        switch (step) {
          case final TakeCheckpoint checkpoint -> {
            checkpointId += checkpoint.idIncrement();
            time = time.plus(Duration.ofMinutes(checkpoint.minutesLater()));
            for (final var partition : partitions) {
              partition.takeCheckpoint(
                  checkpointId,
                  checkpoint.type(),
                  time,
                  checkpoint.partitions().get(partition.partitionId - 1),
                  checkpoint.markerPartitions().numberOfPartitions(partitionCount));
            }
            if (checkpoint.type().shouldCreateBackup()) {
              backupIds.add(checkpointId);
            }
          }
          case final DeleteBackup deletion -> {
            if (!backupIds.isEmpty()) {
              final var deleted =
                  backupIds.stream().toList().get(deletion.backupSelector() % backupIds.size());
              backupIds.remove(deleted);
              partitions.forEach(partition -> partition.deleteBackup(deleted));
            }
          }
        }
      }
      return partitions.stream().map(SimulatedPartition::metadata).toList();
    }

    /** When any partition recorded a checkpoint, or only a backup. */
    List<Instant> timestamps(final boolean backupsOnly) {
      return metadata().stream()
          .flatMap(partition -> partition.checkpoints().stream())
          .filter(checkpoint -> !backupsOnly || checkpoint.checkpointType().shouldCreateBackup())
          .map(CheckpointEntry::checkpointTimestamp)
          .distinct()
          .sorted()
          .toList();
    }
  }

  /**
   * One partition as the cluster drives it: it writes records, compacts its log and records the
   * checkpoints it takes in its {@link BackupMetadataModel}.
   */
  static final class SimulatedPartition {
    private final int partitionId;
    private final BackupMetadataModel metadata;
    private long position;
    private long firstLogPosition = 1;

    SimulatedPartition(final int partitionId) {
      this.partitionId = partitionId;
      metadata = new BackupMetadataModel(partitionId);
    }

    void takeCheckpoint(
        final long checkpointId,
        final CheckpointType type,
        final Instant time,
        final PartitionEvent event,
        final OptionalInt markerPartitionCount) {
      position += event.recordsWritten();
      final var compactable = Math.max(0, position - 1 - firstLogPosition);
      firstLogPosition += compactable * event.percentCompacted() / 100;
      if (!event.recorded()) {
        return;
      }
      final var backup = type.shouldCreateBackup();
      metadata.record(
          new CheckpointEntry(
              checkpointId,
              position,
              time.plusSeconds(event.secondsLate()),
              type,
              backup ? OptionalLong.of(firstLogPosition) : OptionalLong.empty(),
              backup && event.streaming() ? Optional.of(true) : Optional.empty(),
              backup ? OptionalInt.empty() : markerPartitionCount));
    }

    void deleteBackup(final long checkpointId) {
      metadata.deleteBackup(checkpointId);
    }

    BackupMetadata metadata() {
      return metadata.metadata();
    }
  }

  enum TimeKind {
    NONE,
    AT,
    JUST_BEFORE,
    JUST_AFTER,
    HALFWAY_TO_NEXT,
    BEFORE_ALL,
    AFTER_ALL
  }

  /** A time relative to the timestamps of the history, so it hits their boundaries. */
  record TimeChoice(TimeKind kind, int selector) {

    @Nullable Instant resolve(final List<Instant> timestamps) {
      if (kind == TimeKind.NONE) {
        return null;
      }
      if (timestamps.isEmpty()) {
        return START;
      }
      final var index = selector % timestamps.size();
      final var at = timestamps.get(index);
      return switch (kind) {
        case NONE -> null;
        case AT -> at;
        case JUST_BEFORE -> at.minusMillis(1);
        case JUST_AFTER -> at.plusMillis(1);
        case HALFWAY_TO_NEXT ->
            index + 1 < timestamps.size()
                ? at.plus(Duration.between(at, timestamps.get(index + 1)).dividedBy(2))
                : at.plusSeconds(1);
        case BEFORE_ALL -> timestamps.getFirst().minus(Duration.ofHours(1));
        case AFTER_ALL -> timestamps.getLast().plus(Duration.ofHours(1));
      };
    }
  }

  enum PositionKind {
    NOTHING_EXPORTED,
    NEAR_CHECKPOINT,
    NEAR_FIRST_LOG_POSITION,
    ANYWHERE
  }

  /** An exported position relative to the positions a partition recorded. */
  record PositionChoice(PositionKind kind, int selector, int offset) {

    long resolve(final BackupMetadata partition) {
      final var checkpoints = partition.checkpoints();
      if (kind == PositionKind.NOTHING_EXPORTED || checkpoints.isEmpty()) {
        return -1;
      }
      final var checkpoint = checkpoints.get(selector % checkpoints.size());
      return switch (kind) {
        case NOTHING_EXPORTED -> -1;
        case NEAR_CHECKPOINT -> checkpoint.checkpointPosition() + offset;
        case NEAR_FIRST_LOG_POSITION ->
            checkpoint.firstLogPosition().orElse(checkpoint.checkpointPosition()) + offset;
        case ANYWHERE -> selector % (checkpoints.getLast().checkpointPosition() + 2);
      };
    }
  }

  enum TailKind {
    NONE,
    LATEST_RANGE,
    ANY_RANGE
  }

  /**
   * The log a partition uploaded past the last backup of a range, as the restore validation reads
   * it for the latest range, up to a position near a checkpoint after that backup. A split range,
   * one that is not the latest, tells that only the range ending at that backup is extended.
   */
  record TailChoice(TailKind kind, int rangeSelector, int positionSelector, int offset) {

    /**
     * @param partitionCount the partition count of the group, which its backups hold
     */
    @Nullable UploadedLogTail resolve(final BackupMetadata partition, final int partitionCount) {
      final var ranges = partition.ranges();
      if (kind == TailKind.NONE || ranges.isEmpty()) {
        return null;
      }
      final var rangeEnd =
          kind == TailKind.LATEST_RANGE
              ? ranges.getLast().end()
              : ranges.get(rangeSelector % ranges.size()).end();
      final var after =
          partition.checkpoints().stream()
              .filter(checkpoint -> checkpoint.checkpointId() >= rangeEnd)
              .toList();
      final var near = after.get(positionSelector % after.size());
      return new UploadedLogTail(rangeEnd, near.checkpointPosition() + offset, partitionCount);
    }
  }

  /**
   * A time range and, if the restore has secondary storage, an exported position per partition.
   * {@code from} is drawn near backups, which ranges start and end at, and {@code to} near any
   * checkpoint. {@code to} is dropped if it is before {@code from}, which the restore API rejects.
   */
  record Query(
      TimeChoice fromChoice,
      TimeChoice toChoice,
      boolean withExportedPositions,
      List<PositionChoice> exported,
      List<TailChoice> tails) {

    @Nullable Instant from(final History history) {
      return ordered(history)[0];
    }

    @Nullable Instant to(final History history) {
      return ordered(history)[1];
    }

    @Nullable Map<Integer, Long> exportedPositions(final History history) {
      if (!withExportedPositions) {
        return null;
      }
      final var positions = new HashMap<Integer, Long>();
      for (final var partition : history.metadata()) {
        positions.put(
            partition.partitionId(), exported.get(partition.partitionId() - 1).resolve(partition));
      }
      return positions;
    }

    Map<Integer, UploadedLogTail> uploadedLogTails(final History history) {
      final var uploadedLogTails = new HashMap<Integer, UploadedLogTail>();
      for (final var partition : history.metadata()) {
        final var tail =
            tails.get(partition.partitionId() - 1).resolve(partition, history.partitionCount());
        if (tail != null) {
          uploadedLogTails.put(partition.partitionId(), tail);
        }
      }
      return uploadedLogTails;
    }

    private @Nullable Instant[] ordered(final History history) {
      final var from = fromChoice.resolve(history.timestamps(true));
      final var to = toChoice.resolve(history.timestamps(false));
      if (from != null && to != null && from.isAfter(to)) {
        return new Instant[] {from, null};
      }
      return new Instant[] {from, to};
    }
  }
}

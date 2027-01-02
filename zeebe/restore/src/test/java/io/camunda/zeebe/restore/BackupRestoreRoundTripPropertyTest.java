/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static io.camunda.zeebe.backup.management.BackupMetadataSyncer.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.maintenance.CatalogFixture;
import io.camunda.zeebe.backup.management.BackupConfirmationRecorder;
import io.camunda.zeebe.backup.management.BackupService;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.management.StreamingBackupSupport;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.LogUploader.InitialUploadStart;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploadMetrics;
import io.camunda.zeebe.backup.upload.SnapshotUploadPolicy;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreParameters;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.TenantRestoreArguments;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.validation.RestoreValidator;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.Tag;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Writes a generated journal of Raft entries with snapshots, compaction, checkpoints and deleted
 * backups, and backs it up in both layouts at every backup checkpoint: in the legacy layout, which
 * copies a snapshot and the segments into every backup, and in the streaming layout, which uploads
 * the log continuously, archives every snapshot and takes backups referring to both. Like a broker
 * whose log upload interval is set later, the streaming partition can start uploading after some
 * backups in the legacy layout, which it keeps restoring from.
 *
 * <p>Every chain of backups the backup metadata of a layout considers restorable is restored, and
 * every checkpoint is resolved as a time range in both layouts. Each restore is compared with the
 * original journal, not with the other layout: it must hold the original entries up to the restore
 * point and start early enough for the snapshot it restored, whose files are the original ones. A
 * checkpoint both layouts can resolve is resolved alike; a marker after the last backup is only
 * resolved in the streaming layout, if its uploaded log holds every entry from that backup's
 * checkpoint record on.
 *
 * <p>The journal, snapshot store, backup services, log and snapshot uploaders, restore validation
 * and restore service are the real ones. The actors run on a controlled scheduler, driven by the
 * test thread, so a run only depends on its seed. The backup stores copy the files of a legacy
 * backup when saving it, as they are compacted or replaced later.
 */
final class BackupRestoreRoundTripPropertyTest {

  private static final int PARTITION_ID = 1;
  // the only partition of the group, which backups and markers record
  private static final int PARTITION_COUNT = 1;
  private static final int NODE_ID = 1;
  // small enough that segment boundaries fall between checkpoints and compaction deletes segments
  private static final int MAX_SEGMENT_SIZE = 1024;
  // small enough that an upload writes several segment objects
  private static final int MAX_UPLOADED_OBJECT_BYTES = 2048;
  private static final String CLUSTER_ID = "cluster";
  private static final String TENANT_ID = "tenant";
  // the history every broker derives, which a marker after a legacy backup is restored from
  private static final UUID HISTORY_ID =
      DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID);
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo(CLUSTER_ID, TENANT_ID, HISTORY_ID, Instant.EPOCH));

  @Example
  void shouldRestoreAfterAnEmptyProjectionSweepsPastADelayedConfirmation() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given: a deleted backup and a committed successor not yet visible in the bucket
      partition.startLogUploads();
      final var log = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
      final var decisions = new CatalogFixture(partition.objectStore, log, HISTORY_ID);
      final var standalone = new CatalogFixture(partition.objectStore, log, HISTORY_ID);
      final var store = partition.backupStores.get(Layout.STREAMING);
      partition.apply(append(1, 2));
      partition.uploadLog();
      partition.apply(append(1));
      partition.takeSnapshotPastTheLatestBackup();
      partition.apply(append(1));
      final var first = decisions.confirm(100, partition.prepareProposal());
      first.run();
      final var empty = decisions.delete(200, 1);
      empty.run();
      partition.apply(append(1, 2, 1));
      partition.takeSnapshotPastTheLatestBackup();
      partition.apply(append(1, 1));
      final var second = decisions.confirm(300, partition.prepareProposal());
      partition.apply(append(1, 1));
      partition.takeSnapshotPastTheLatestBackup();
      partition.apply(append(1));
      partition.uploadLog();
      assertThat(partition.objectStore.list(log.snapshotManifestsPrefix(), null, 10)).hasSize(3);

      // when: the aged intermediate snapshot is absent from the published backup list
      assertThat(standalone.backups()).isEmpty();
      final var stale = standalone.sweep(store);
      second.run();
      final var reclaimed = standalone.sweep(store);
      empty.run();
      first.run();

      // then: reconstruct the restore inputs solely from a cold read, not per-backup manifests
      assertThat(store.backups).isEmpty();
      final var recovered = new CatalogFixture(partition.objectStore, log, HISTORY_ID).backups();
      assertThat(recovered).extracting(b -> b.id().checkpointId()).containsExactly(2L);
      final var backup = recovered.getFirst();
      store.backups.put(backup.id(), backup);
      final var descriptor = backup.descriptor();
      partition
          .metadata
          .get(Layout.STREAMING)
          .recordConfirmedBackup(
              new CheckpointEntry(
                  backup.id().checkpointId(),
                  descriptor.checkpointPosition(),
                  descriptor.checkpointTimestamp(),
                  descriptor.checkpointType(),
                  descriptor.firstLogPosition(),
                  Optional.of(false)),
              -1);
      final var checkpoint = partition.checkpoint(2);
      final var restore = partition.resolveTimeRange(Layout.STREAMING, checkpoint).orElseThrow();
      assertRestoredUpTo(partition, Layout.STREAMING, restore, checkpoint);
      assertThat(stale.snapshots()).isZero();
      assertThat(stale.segments()).isOne();
      assertThat(reclaimed.snapshots()).isOne();
      assertThat(reclaimed.segments()).isPositive();
    }
  }

  /** Small scenarios with a fixed seed, so that they run the same on every build. */
  @Property(tries = 5, seed = "69091")
  void shouldRestoreTheJournalUpToTheRestorePoint(@ForAll("histories") final History history)
      throws Exception {
    runRoundTrip(history);
  }

  /** More scenarios with a new seed on every property-test run. */
  @Tag("randomized")
  @Property(tries = 50)
  void shouldRestoreTheJournalUpToTheRestorePointWithRandomSeeds(
      @ForAll("histories") final History history) throws Exception {
    runRoundTrip(history);
  }

  private static void runRoundTrip(final History history) throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      history.applyTo(partition);
      Statistics.label("backups").collect(partition.backups().size());
      Statistics.label("log uploads")
          .collect(
              history.logUploadsStartAt() == 0
                  ? "from the start"
                  : "after legacy backups, " + history.switchoverSnapshot());

      // when - then
      assertEveryRestorePointRestores(partition);
    }
  }

  @Example
  void shouldStartANewLegacyRangeWhenCompactionDropsARecordlessEntryAfterTheCheckpoint()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given - backup 2 allows compaction past backup 1 and the configuration entry after it
      List.of(
              append(3, 1, 1),
              backup(),
              append(0, 3, 1),
              backup(),
              snapshot(0),
              compact(),
              new DeleteBackup(1))
          .forEach(partition::apply);
      final var first = partition.checkpoint(1);
      assertThat(partition.journal.getFirstIndex()).isEqualTo(first.index() + 2);

      // when
      partition.apply(backup());

      // then - positions are adjacent but the Raft indexes are not
      final var last = partition.checkpoint(3);
      assertThat(last.firstLogPosition()).isEqualTo(first.position() + 1);
      final var chain = new RestoreChain(partition.backups(), last);
      assertThat(partition.connects(Layout.LEGACY, chain.partitionRestore())).isFalse();
      assertThat(partition.restorableChains(Layout.LEGACY)).doesNotContain(chain);
      assertThatThrownBy(() -> partition.restore(Layout.LEGACY, chain.partitionRestore()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Expected the log after checkpoint position");
      assertEveryRestorePointRestores(partition);
    }
  }

  /** Older ranges may join adjacent positions. Restore still checks the actual Raft indexes. */
  @Example
  void shouldRestoreAnOlderRangeWhoseLogStartsRightAfterThePreviousBackup() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      List.of(append(3, 1, 3, 1, 3, 1, 3, 1, 3, 1, 3), backup(), append(1))
          .forEach(partition::apply);
      partition.takeSnapshotPastTheLatestBackup();
      partition.apply(backup());
      final var backups = partition.backups();
      assertThat(backups.get(1).firstLogPosition()).isEqualTo(backups.get(0).position() + 1);
      final var restore = new RestoreChain(backups, backups.get(1));
      assertThat(partition.restorableChains(Layout.LEGACY)).doesNotContain(restore);
      final var metadata =
          new BackupMetadata(
              BackupMetadata.VERSION,
              PARTITION_ID,
              Instant.EPOCH,
              backups.stream()
                  .map(
                      backup ->
                          new CheckpointEntry(
                              backup.checkpointId(),
                              backup.position(),
                              backup.timestamp(),
                              CheckpointType.SCHEDULED_BACKUP,
                              OptionalLong.of(backup.firstLogPosition())))
                  .toList(),
              List.of(new RangeEntry(1, 2)));
      assertThat(
              RestorePointResolver.resolve(List.of(metadata), null, null, Map.of(PARTITION_ID, -1L))
                  .partitions())
          .containsExactly(Map.entry(PARTITION_ID, restore.partitionRestore()));

      // when - then
      assertRestoredUpTo(partition, Layout.LEGACY, restore.partitionRestore(), backups.get(1));
    }
  }

  @Example
  void shouldRestoreBackupsTakenBeforeTheFirstSnapshot() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(
              0,
              List.of(
                  append(2, 1),
                  backup(),
                  append(3),
                  marker(),
                  append(1),
                  backup(),
                  append(2),
                  marker()))
          .applyTo(partition);
      for (final var layout : Layout.values()) {
        assertThat(partition.backups())
            .allSatisfy(
                backup -> assertThat(partition.descriptor(layout, backup).snapshotId()).isEmpty());
      }

      // when - then
      assertEveryRestorePointRestores(partition);
    }
  }

  @Example
  void shouldRestoreAcrossTheSwitchFromLegacyToStreamingBackups() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given - log uploads start after the third backup
      new History(
              7,
              List.of(
                  append(2, 1),
                  backup(),
                  append(3, 1),
                  snapshot(1),
                  backup(),
                  append(1),
                  backup(),
                  append(1, 0),
                  backup(),
                  append(0, 2),
                  marker(),
                  backup(),
                  append(1),
                  marker()))
          .applyTo(partition);
      assertThat(partition.backups())
          .extracting(
              backup -> partition.descriptor(Layout.STREAMING, backup).historyId().isPresent())
          .containsExactly(false, false, false, true, true);
      assertThat(partition.restorableChains(Layout.STREAMING))
          .describedAs("a chain of legacy and streaming backups")
          .anySatisfy(
              chain ->
                  assertThat(chain.backups())
                      .extracting(CheckpointRecord::checkpointId)
                      .contains(3L, 4L));

      // when - then
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * A partition that starts uploading its log after two legacy backups keeps its latest snapshot,
   * taken a few entries before the first backup's checkpoint, so like a broker it uploads its log
   * from right after that snapshot. The first streaming backup refers to that older snapshot, and
   * its restore needs the entries uploaded between it and the legacy backups' checkpoints.
   */
  @Example
  void shouldRestoreAcrossTheSwitchToStreamingBackupsFromAnOlderSnapshot() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(
              7,
              List.of(
                  append(2, 1, 1),
                  backup(),
                  append(3, 1, 2),
                  snapshot(5),
                  append(1, 1),
                  backup(),
                  append(2),
                  backup(),
                  append(1),
                  marker()),
              SwitchoverSnapshot.KEPT)
          .applyTo(partition);
      final var backups = partition.backups();
      final var snapshotId =
          partition.descriptor(Layout.STREAMING, backups.getLast()).snapshotId().orElseThrow();
      final var snapshotIndex = partition.snapshotIndex(snapshotId);
      assertThat(partition.descriptor(Layout.STREAMING, backups.getLast()).historyId()).isPresent();
      assertThat(partition.uploadStartIndex())
          .isEqualTo(snapshotIndex + 1)
          .isLessThan(backups.getFirst().index());

      // when - then
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * A history the property does not generate: the latest backup was deleted after compaction
   * removed the checkpoint record of the backup before it, so no uploaded log can continue that
   * backup. Like a partition restored into an empty store, the uploader starts a new range at the
   * journal's first entry instead of failing on the gap, and the streaming backup taken next does
   * not join the compacted backup.
   */
  @Example
  void shouldStartLogUploadsAfterACompactedBackupAsANewRange() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given - backup 1, a few segments of entries, backup 2, then a snapshot before backup 2
      final var entries = new int[60];
      Arrays.fill(entries, 3);
      List.of(
              append(2),
              backup(),
              append(entries),
              backup(),
              snapshot(0),
              compact(),
              new DeleteBackup(1))
          .forEach(partition::apply);
      assertThat(partition.backups())
          .extracting(CheckpointRecord::checkpointId)
          .containsExactly(1L);
      assertThat(partition.holdsLatestBackupCheckpoint()).isFalse();

      // when
      partition.startLogUploads();
      partition.apply(uploadLog());
      partition.apply(backup());

      // then
      assertThat(partition.descriptor(Layout.STREAMING, partition.backups().getLast()).historyId())
          .isPresent();
      assertThat(partition.restorableChains(Layout.STREAMING))
          .describedAs("restorable chains in the streaming layout")
          .noneMatch(chain -> chain.backups().size() > 1);
      assertEveryRestorePointRestores(partition);
    }
  }

  @Example
  void shouldRestoreEntriesWithoutRecordsBetweenBackups() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given - configuration entries right after checkpoints, where backups are joined
      new History(
              0,
              List.of(
                  append(0, 2),
                  backup(),
                  append(0, 0, 1),
                  marker(),
                  append(0),
                  backup(),
                  append(0, 1),
                  snapshot(0),
                  compact(),
                  uploadLog(),
                  compact(),
                  backup(),
                  append(0),
                  marker(),
                  append(0)))
          .applyTo(partition);
      assertThat(partition.backups())
          .allSatisfy(
              backup ->
                  assertThat(partition.written(backup.index() + 1, backup.index() + 1))
                      .extracting(JournalEntry::asqn)
                      .containsExactly(SegmentedJournal.ASQN_IGNORE));

      // when - then
      assertEveryRestorePointRestores(partition);
    }
  }

  @Example
  void shouldRestoreAMarkerAfterTheLastBackupOnlyFromTheStreamingLayout() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(0, List.of(append(2), backup(), append(1, 3), marker(), append(1)))
          .applyTo(partition);
      final var marker = partition.checkpoints().getLast();
      final var backup = partition.backups().getLast();

      // when
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, marker);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(legacy).isEmpty();
      assertThat(streaming).contains(restoreUpTo(marker, backup));
      assertRestoredUpTo(partition, Layout.STREAMING, streaming.orElseThrow(), marker);
    }
  }

  @Example
  void shouldRestoreAMarkerAfterALegacyBackupFromTheLogUploadedAfterIt() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given - log uploads start after the backup, which stays in the legacy layout
      new History(3, List.of(append(2), backup(), append(1, 3), marker(), append(1)))
          .applyTo(partition);
      final var marker = partition.checkpoints().getLast();
      final var backup = partition.backups().getLast();
      assertThat(partition.descriptor(Layout.STREAMING, backup).historyId()).isEmpty();

      // when
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(streaming).contains(restoreUpTo(marker, backup));
      assertRestoredUpTo(partition, Layout.STREAMING, streaming.orElseThrow(), marker);
    }
  }

  /**
   * A history the property generates: log uploads start at backup 2, which is deleted, so the
   * uploaded log starts at backup 2's checkpoint record and misses the records between it and
   * backup 1. The restore validation withholds the log past backup 1, so the marker after it does
   * not resolve, and a restore forced up to it fails rather than leave a gap.
   */
  @Example
  void shouldNotResolveAMarkerAfterTheLastBackupWhoseUploadedLogMissesEntriesAfterIt()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(
              4, List.of(append(1), backup(), append(2), backup(), new DeleteBackup(1), marker()))
          .applyTo(partition);
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L);
      final var backup = backups.getFirst();
      final var marker = partition.checkpoints().getLast();
      assertThat(partition.uploadedLogContinues(backup)).isFalse();

      // when
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, marker);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(legacy).isEmpty();
      assertThat(streaming).isEmpty();
      assertThatThrownBy(() -> partition.restore(Layout.STREAMING, restoreUpTo(marker, backup)))
          .isInstanceOf(IllegalStateException.class);
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * Log uploads start at backup 2, right after backup 1, and backup 2 is deleted. The uploaded log
   * continues backup 1's journal, but starts after its checkpoint record, so the restore validation
   * cannot rule out a missing entry without records right after it and does not resolve the marker
   * past backup 1.
   */
  @Example
  void shouldNotResolveAMarkerAfterTheLastBackupWhoseUploadedLogStartsAfterItsCheckpoint()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(3, List.of(append(1), backup(), backup(), new DeleteBackup(1), marker()))
          .applyTo(partition);
      final var backup = partition.backups().getLast();
      final var marker = partition.checkpoints().getLast();
      assertThat(backup.checkpointId()).isEqualTo(1L);
      assertThat(partition.uploadedLogContinues(backup)).isTrue();
      assertThat(partition.validationCoversUploadedLogAfter(backup)).isFalse();

      // when
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(streaming).isEmpty();
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * The shortened form of a history the property generated (seed -8980317855216734882): log uploads
   * start at backup 2, right after a snapshot taken before it, and backup 2 is deleted. The
   * streaming backup 4 refers to that snapshot, but its uploaded log only starts at backup 2's
   * checkpoint record, so it must not be joined with backup 1: the entries between backup 1 and
   * backup 2 were never uploaded. Only the legacy backups, which hold that log, restore the marker
   * between them.
   */
  @Example
  void shouldNotJoinAStreamingBackupWithALegacyBackupItsUploadedLogDoesNotContinue()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(
              6,
              List.of(
                  append(1),
                  backup(),
                  append(1),
                  backup(),
                  marker(),
                  append(1),
                  new DeleteBackup(1),
                  backup()))
          .applyTo(partition);
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L, 4L);
      final var legacyBackup = backups.getFirst();
      final var streamingBackup = backups.getLast();
      assertThat(partition.descriptor(Layout.STREAMING, streamingBackup).historyId()).isPresent();
      assertThat(partition.uploadedLogContinues(legacyBackup)).isFalse();
      assertThat(
              partition.descriptor(Layout.LEGACY, streamingBackup).firstLogPosition().orElseThrow())
          .isLessThanOrEqualTo(legacyBackup.position());
      final var marker = partition.checkpoint(3);

      // when
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, marker);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(
              partition
                  .descriptor(Layout.STREAMING, streamingBackup)
                  .firstLogPosition()
                  .orElseThrow())
          .isGreaterThan(legacyBackup.position() + 1);
      assertThat(legacy).contains(new RestoreChain(backups, marker).partitionRestore());
      assertThat(streaming).isEmpty();
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * Log uploads start at backup 2, which follows a configuration entry after backup 1, and backup 2
   * is deleted. The uploaded log starts at the position right after backup 1, but without the
   * configuration entry in between, so the streaming backup 3 must not be confirmed as continuing
   * backup 1.
   */
  @Example
  void shouldNotConfirmAStreamingBackupWhoseUploadedLogMissesEntriesAfterThePreviousBackup()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // when
      new History(
              4, List.of(append(1), backup(), append(0), backup(), new DeleteBackup(1), backup()))
          .applyTo(partition);

      // then
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L, 3L);
      final var legacyBackup = backups.getFirst();
      final var streamingBackup = backups.getLast();
      assertThat(partition.descriptor(Layout.STREAMING, streamingBackup).historyId()).isPresent();
      assertThat(partition.written(legacyBackup.index() + 1, legacyBackup.index() + 1))
          .extracting(JournalEntry::asqn)
          .containsExactly(SegmentedJournal.ASQN_IGNORE);
      assertThat(partition.uploadedLogContinues(legacyBackup)).isFalse();
      assertThat(partition.isConfirmedContinuation(Layout.STREAMING, streamingBackup)).isFalse();
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * Log uploads start at backup 2, right after backup 1, and backup 2 is deleted. The uploaded log
   * continues backup 1's journal but lacks its checkpoint record, from which alone the coordinator
   * proves continuity, so backup 3 is not confirmed as continuing backup 1. Restores still join
   * them, as no entry between them is missing.
   */
  @Example
  void shouldConfirmContinuityOnlyFromAnUploadedLogHoldingThePreviousCheckpoint() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // when
      new History(3, List.of(append(1), backup(), backup(), new DeleteBackup(1), backup()))
          .applyTo(partition);

      // then
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L, 3L);
      final var legacyBackup = backups.getFirst();
      final var streamingBackup = backups.getLast();
      assertThat(partition.descriptor(Layout.STREAMING, streamingBackup).historyId()).isPresent();
      assertThat(partition.uploadedLogContinues(legacyBackup)).isTrue();
      assertThat(partition.uploadedLogHoldsCheckpointOf(legacyBackup)).isFalse();
      assertThat(partition.isConfirmedContinuation(Layout.STREAMING, streamingBackup)).isFalse();
      assertThat(partition.restorableChains(Layout.STREAMING))
          .contains(new RestoreChain(backups, streamingBackup));
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * The shortened form of a history whose marker the legacy layout resolves but the streaming
   * layout does not: log uploads start at backup 2, right after backup 1, and backup 2 is deleted
   * before backup 4. The uploaded log continues backup 1, so a direct restore joins backups 1 and 4
   * in both layouts, but backup 4 was not verified to continue backup 1 when it was confirmed, so
   * the streaming metadata records them in separate ranges and a time range at marker 3 cannot be
   * restored from them.
   */
  @Example
  void shouldResolveAMarkerOnlyInTheLayoutWhoseMetadataRecordsItsBackupsInOneRange()
      throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      new History(
              3, List.of(append(1), backup(), backup(), marker(), new DeleteBackup(1), backup()))
          .applyTo(partition);
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L, 4L);
      final var marker = partition.checkpoint(3);
      final var restore = new RestoreChain(backups, marker).partitionRestore();
      assertThat(partition.uploadedLogContinues(backups.getFirst())).isTrue();

      // when
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, marker);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(partition.connects(Layout.LEGACY, restore)).isTrue();
      assertThat(partition.connects(Layout.STREAMING, restore)).isFalse();
      assertThat(legacy).contains(restore);
      assertThat(streaming).isEmpty();
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * The streaming metadata keeps backups 1 and 4 in one range across a gap between the legacy ones:
   * backup 3 is deleted after compaction removed the log between backup 1 and it, so the legacy
   * backup 4 does not continue backup 1, but the log uploaded from the start does, and backup 4 was
   * verified to continue backup 1 when it was confirmed. Only the streaming layout restores marker
   * 2 between them.
   */
  @Example
  void shouldResolveAMarkerInsideAStreamingBackupRangeOnlyInTheStreamingLayout() throws Exception {
    try (final var partition = new BackedUpPartition()) {
      // given
      final var entries = new int[60];
      Arrays.fill(entries, 3);
      new History(
              0,
              List.of(
                  append(2),
                  backup(),
                  append(1),
                  marker(),
                  append(entries),
                  backup(),
                  append(1),
                  snapshot(0),
                  uploadLog(),
                  compact(),
                  new DeleteBackup(1),
                  backup()))
          .applyTo(partition);
      final var backups = partition.backups();
      assertThat(backups).extracting(CheckpointRecord::checkpointId).containsExactly(1L, 4L);
      final var marker = partition.checkpoint(2);
      assertThat(partition.isInsideMetadataRange(Layout.STREAMING, marker)).isTrue();
      assertThat(partition.isInsideMetadataRange(Layout.LEGACY, marker)).isFalse();

      // when
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, marker);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, marker);

      // then
      assertThat(legacy).isEmpty();
      assertThat(streaming).contains(new RestoreChain(backups, marker).partitionRestore());
      assertEveryRestorePointRestores(partition);
    }
  }

  /**
   * Restores every chain of backups the backup metadata of a layout considers restorable, and
   * resolves every checkpoint as a time range from and to its timestamp in both layouts, restoring
   * what it resolves to unless that was restored already. Every backup resolves in both layouts,
   * and every marker between two backups of one range of a layout's metadata resolves in that
   * layout, even if the other layout records those backups in separate ranges. A checkpoint the
   * legacy layout resolves is resolved alike in the streaming layout, unless the streaming metadata
   * does not record those backups in one range, as when the log between them was never uploaded or
   * a backup was not verified to continue the previous one; then the streaming layout does not
   * resolve it. A marker after the last backup is only resolved in the streaming layout, and only
   * if the restore validation finds that the uploaded log holds every entry from that backup's
   * checkpoint record on; it then restores. Otherwise the validation withholds the log, even if it
   * physically continues the backup, as it cannot tell entries without records between them from
   * none; and a restore forced up to the marker fails rather than leave a gap if the log does not
   * continue the backup.
   */
  private static void assertEveryRestorePointRestores(final BackedUpPartition partition) {
    final var restored = new EnumMap<Layout, Set<PartitionRestore>>(Layout.class);
    for (final var layout : Layout.values()) {
      final var chains = partition.restorableChains(layout);
      Statistics.label("restorable chains in the " + layout + " layout").collect(chains.size());
      for (final var chain : chains) {
        assertRestoredUpTo(partition, layout, chain.partitionRestore(), chain.restorePoint());
      }
      restored.put(
          layout, chains.stream().map(RestoreChain::partitionRestore).collect(Collectors.toSet()));
    }

    for (final var checkpoint : partition.checkpoints()) {
      final var legacy = partition.resolveTimeRange(Layout.LEGACY, checkpoint);
      final var streaming = partition.resolveTimeRange(Layout.STREAMING, checkpoint);
      if (checkpoint.isBackup()) {
        // a backup restores on its own, so a time range at it always resolves
        assertThat(legacy).describedAs("legacy resolution of %s", checkpoint).isPresent();
        assertThat(streaming).describedAs("streaming resolution of %s", checkpoint).isPresent();
      } else {
        // the backups of a range hold its log without a gap up to its last backup: legacy ones in
        // their files, streaming ones in the uploaded log they were verified to continue
        if (partition.isInsideMetadataRange(Layout.LEGACY, checkpoint)) {
          assertThat(legacy)
              .describedAs("legacy resolution of %s inside a backup range", checkpoint)
              .isPresent();
        }
        if (partition.isInsideMetadataRange(Layout.STREAMING, checkpoint)) {
          assertThat(streaming)
              .describedAs("streaming resolution of %s inside a backup range", checkpoint)
              .isPresent();
        }
      }
      if (partition.isMarkerAfterTheLastBackup(checkpoint)) {
        final var lastBackup = partition.backups().getLast();
        assertThat(legacy).describedAs("legacy resolution of %s", checkpoint).isEmpty();
        if (partition.validationCoversUploadedLogAfter(lastBackup)) {
          Statistics.label("time ranges").collect("marker after the last backup");
          assertThat(streaming)
              .describedAs("streaming resolution of %s", checkpoint)
              .contains(restoreUpTo(checkpoint, lastBackup));
          assertRestoredUpTo(partition, Layout.STREAMING, streaming.orElseThrow(), checkpoint);
        } else if (partition.uploadedLogContinues(lastBackup)) {
          Statistics.label("time ranges")
              .collect("marker after the last backup, without its checkpoint uploaded");
          assertThat(streaming).describedAs("streaming resolution of %s", checkpoint).isEmpty();
        } else {
          Statistics.label("time ranges")
              .collect("marker after the last backup, not continued by the uploaded log");
          assertThat(streaming).describedAs("streaming resolution of %s", checkpoint).isEmpty();
          assertThatThrownBy(
                  () -> partition.restore(Layout.STREAMING, restoreUpTo(checkpoint, lastBackup)))
              .describedAs("restore of %s without the log after %s", checkpoint, lastBackup)
              .isInstanceOf(IllegalStateException.class);
        }
      } else if (legacy.isPresent() && !partition.connects(Layout.STREAMING, legacy.get())) {
        // backups the streaming metadata records in separate ranges, such as ones joined by legacy
        // backups that hold log the streaming backups never uploaded
        Statistics.label("time ranges").collect("resolved in the legacy layout only");
        assertThat(streaming).describedAs("streaming resolution of %s", checkpoint).isEmpty();
        assertThat(legacy.get().checkpointPosition()).hasValue(checkpoint.position());
        if (!restored.get(Layout.LEGACY).contains(legacy.get())) {
          assertRestoredUpTo(partition, Layout.LEGACY, legacy.get(), checkpoint);
        }
      } else if (legacy.isPresent()) {
        Statistics.label("time ranges").collect("resolved in both layouts");
        assertThat(streaming)
            .describedAs("streaming resolution of %s", checkpoint)
            .isEqualTo(legacy);
        assertThat(legacy.get().checkpointPosition()).hasValue(checkpoint.position());
        for (final var layout : Layout.values()) {
          if (!restored.get(layout).contains(legacy.get())) {
            assertRestoredUpTo(partition, layout, legacy.get(), checkpoint);
          }
        }
      } else if (streaming.isPresent()) {
        // backups the uploaded log was verified to connect, although a legacy log has a gap
        Statistics.label("time ranges").collect("resolved in the streaming layout only");
        assertThat(streaming.get().checkpointPosition()).hasValue(checkpoint.position());
        if (!restored.get(Layout.STREAMING).contains(streaming.get())) {
          assertRestoredUpTo(partition, Layout.STREAMING, streaming.get(), checkpoint);
        }
      } else {
        Statistics.label("time ranges").collect("resolved in neither layout");
      }
    }
  }

  private static void assertRestoredUpTo(
      final BackedUpPartition partition,
      final Layout layout,
      final PartitionRestore restore,
      final CheckpointRecord restorePoint) {
    final var description =
        "restore of backups %s in the %s layout up to %s"
            .formatted(restore.backupIds(), layout, restorePoint);
    final Restored restored;
    try {
      restored = partition.restore(layout, restore);
    } catch (final Exception e) {
      throw new AssertionError(
          "Expected the %s to succeed, but it failed".formatted(description), e);
    }

    final var snapshotId =
        partition
            .descriptor(layout, partition.checkpoint(restore.backupIds().first()))
            .snapshotId();
    assertThat(restored.snapshots())
        .describedAs("restored snapshot files of %s", description)
        .isEqualTo(snapshotId.map(id -> Map.of(id, partition.snapshotFiles(id))).orElse(Map.of()));
    final long snapshotIndex = snapshotId.map(partition::snapshotIndex).orElse(0L);
    assertThat(restored.entries()).describedAs("restored journal of %s", description).isNotEmpty();
    assertThat(restored.entries().getFirst().index())
        .describedAs("first restored index of %s", description)
        .isLessThanOrEqualTo(snapshotIndex + 1);
    assertThat(restored.entries().getLast().index())
        .describedAs("last restored index of %s", description)
        .isEqualTo(restorePoint.index());
    assertThat(restored.entries())
        .describedAs("restored entries of %s", description)
        .containsExactlyElementsOf(
            partition.written(restored.entries().getFirst().index(), restorePoint.index()));
  }

  private static PartitionRestore restoreUpTo(
      final CheckpointRecord restorePoint, final CheckpointRecord lastBackup) {
    return new PartitionRestore(
        new TreeSet<>(Set.of(lastBackup.checkpointId())), OptionalLong.of(restorePoint.position()));
  }

  @Provide
  Arbitrary<History> histories() {
    final var entry =
        Combinators.combine(
                Arbitraries.integers().between(1, 3),
                Arbitraries.frequency(Tuple.of(9, true), Tuple.of(1, false)))
            .as(Entry::new);
    final var append = entry.list().ofMinSize(1).ofMaxSize(8).map(Append::new);
    final var checkpoint =
        Arbitraries.frequency(Tuple.of(2, true), Tuple.of(1, false)).map(Checkpoint::new);
    final var snapshot = Arbitraries.integers().between(0, 10).map(TakeSnapshot::new);
    final var deletion = Arbitraries.integers().between(0, 20).map(DeleteBackup::new);
    final var operations =
        Arbitraries.frequencyOf(
                Tuple.of(10, append.map(Operation.class::cast)),
                Tuple.of(6, checkpoint.map(Operation.class::cast)),
                Tuple.of(4, snapshot.map(Operation.class::cast)),
                Tuple.of(2, Arbitraries.just(compact())),
                Tuple.of(2, Arbitraries.just(uploadLog())),
                Tuple.of(1, deletion.map(Operation.class::cast)))
            .list()
            .ofMinSize(10)
            .ofMaxSize(50)
            .withSizeDistribution(RandomDistribution.uniform());
    return operations.flatMap(
        history ->
            Combinators.combine(
                    Arbitraries.frequencyOf(
                        Tuple.of(2, Arbitraries.just(0)),
                        Tuple.of(1, Arbitraries.integers().between(1, history.size()))),
                    Arbitraries.of(SwitchoverSnapshot.class))
                .as(
                    (logUploadsStartAt, switchoverSnapshot) ->
                        new History(logUploadsStartAt, history, switchoverSnapshot)));
  }

  /** Appends one entry per value: a batch of that many records, or one without records for 0. */
  private static Append append(final int... records) {
    final var entries = new ArrayList<Entry>();
    for (final var count : records) {
      entries.add(new Entry(Math.max(count, 1), count > 0));
    }
    return new Append(entries);
  }

  private static Checkpoint backup() {
    return new Checkpoint(true);
  }

  private static Checkpoint marker() {
    return new Checkpoint(false);
  }

  private static TakeSnapshot snapshot(final int entriesBeforeEnd) {
    return new TakeSnapshot(entriesBeforeEnd);
  }

  private static Compact compact() {
    return new Compact();
  }

  private static UploadLog uploadLog() {
    return new UploadLog();
  }

  /** How a backup is stored. */
  enum Layout {
    /** Every backup holds the files of its snapshot and of the segments after it. */
    LEGACY,
    /**
     * Backups taken after log uploads started refer to the uploaded log and an archived snapshot;
     * those taken before are in the legacy layout.
     */
    STREAMING
  }

  /**
   * Which snapshot a partition that starts uploading its log after legacy backups archives first,
   * which the next streaming backup restores from.
   */
  enum SwitchoverSnapshot {
    /** One taken right before the latest backup's checkpoint record, where uploads start. */
    TAKEN_AT_LATEST_BACKUP,
    /**
     * The latest snapshot the partition already has, which can be much older: like a broker,
     * uploads start right after it, unless the latest backup's checkpoint record or the journal's
     * first entry comes later.
     */
    KEPT
  }

  /**
   * The operations applied to the partition, which starts uploading its log before the operation at
   * {@code logUploadsStartAt}, or after the last one, and starts from the {@code
   * switchoverSnapshot} if it took backups before. Only histories in which the partition still
   * holds the latest backup's checkpoint record then are generated, as the uploaded log starts at
   * it at the latest, or else starts a new range (see {@link
   * #shouldStartLogUploadsAfterACompactedBackupAsANewRange()}).
   */
  record History(
      int logUploadsStartAt, List<Operation> operations, SwitchoverSnapshot switchoverSnapshot) {

    History(final int logUploadsStartAt, final List<Operation> operations) {
      this(logUploadsStartAt, operations, SwitchoverSnapshot.TAKEN_AT_LATEST_BACKUP);
    }

    void applyTo(final BackedUpPartition partition) {
      for (int i = 0; i < operations.size(); i++) {
        if (i == logUploadsStartAt) {
          startLogUploads(partition, switchoverSnapshot);
        }
        partition.apply(operations.get(i));
      }
      if (logUploadsStartAt == operations.size()) {
        startLogUploads(partition, switchoverSnapshot);
      }
      // the periodic upload holds the log up to the end before the partition is lost
      partition.apply(uploadLog());
    }

    private static void startLogUploads(
        final BackedUpPartition partition, final SwitchoverSnapshot switchoverSnapshot) {
      Assume.that(partition.holdsLatestBackupCheckpoint());
      partition.startLogUploads(switchoverSnapshot);
    }
  }

  sealed interface Operation
      permits Append, Checkpoint, TakeSnapshot, Compact, UploadLog, DeleteBackup {}

  /** Appends entries to the journal. */
  record Append(List<Entry> entries) implements Operation {}

  /**
   * A Raft entry: an application entry holding a batch of records, or a configuration entry without
   * records and thus without an application sequence number.
   */
  record Entry(int records, boolean application) {}

  /** Appends a checkpoint record and, for a backup checkpoint, takes a backup at it. */
  record Checkpoint(boolean backup) implements Operation {}

  /** Takes a snapshot some entries before the end of the journal, capped as in production. */
  record TakeSnapshot(int entriesBeforeEnd) implements Operation {}

  /** Deletes the segments before the latest snapshot, but none whose log was not uploaded yet. */
  record Compact() implements Operation {}

  /** Uploads the log up to its end, as the log uploader does periodically once started. */
  record UploadLog() implements Operation {}

  /** Deletes one of the backups taken so far, in both layouts. */
  record DeleteBackup(int backupSelector) implements Operation {}

  /** An entry of a journal, with its serialized Raft entry in hex. */
  record JournalEntry(long index, long asqn, String data) {}

  /**
   * A checkpoint record in the journal; a backup checkpoint carries what its legacy backup holds.
   */
  record CheckpointRecord(
      long checkpointId,
      long index,
      long position,
      @Nullable Long firstLogPosition,
      @Nullable Long snapshotIndex) {

    boolean isBackup() {
      return firstLogPosition != null;
    }

    Instant timestamp() {
      return Instant.EPOCH.plusSeconds(checkpointId);
    }

    @Override
    public String toString() {
      return isBackup()
          ? "backup %d at index %d, position %d (first log position %d, snapshot index %s)"
              .formatted(checkpointId, index, position, firstLogPosition, snapshotIndex)
          : "marker %d at index %d, position %d".formatted(checkpointId, index, position);
    }
  }

  /**
   * Backups restored up to a restore point: the backups are consecutive and gap free by the rule
   * the backup metadata uses, and the last is the first backup at or after the restore point.
   */
  record RestoreChain(List<CheckpointRecord> backups, CheckpointRecord restorePoint) {

    PartitionRestore partitionRestore() {
      final var ids = new TreeSet<Long>();
      backups.forEach(backup -> ids.add(backup.checkpointId()));
      return new PartitionRestore(ids, OptionalLong.of(restorePoint.position()));
    }

    @Override
    public String toString() {
      return "restore of %s up to %s".formatted(backups, restorePoint);
    }
  }

  /**
   * A restored partition: its journal and the files of its snapshots, by snapshot ID and file name.
   */
  record Restored(List<JournalEntry> entries, Map<String, Map<String, String>> snapshots) {}

  /**
   * What the streaming partition uploads once its log uploads started.
   *
   * @param uploadStartIndex the index the uploaded log starts at: the checkpoint record of the
   *     latest backup when uploads started, or the entry after an older snapshot, or the start of
   *     the journal
   */
  private record LogUploads(
      LogUploader logUploader,
      FileUploadProgress uploadProgress,
      SnapshotUploader snapshotUploader,
      StreamingBackupCoordinator coordinator,
      long uploadStartIndex) {

    long uploadedIndex() {
      return uploadProgress.current().map(UploadedPosition::index).orElse(0L);
    }
  }

  /**
   * A partition's journal and snapshot store, the backup service and store of each layout, the
   * uploaders of the streaming layout, and the checkpoints taken.
   */
  private static final class BackedUpPartition implements AutoCloseable {
    // a streaming backup that waits for the snapshot store's actor is prepared within a few rounds
    private static final int MAX_PREPARATION_ROUNDS = 100;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ControlledActorSchedulerExtension scheduler =
        new ControlledActorSchedulerExtension();
    private final ExecutorService preparationWorker = Executors.newSingleThreadExecutor();
    private final BackupCompressor compressor =
        BackupCompressor.create(
            BackupCompressionBudget.withConcurrency(1), () -> null, 1, "round-trip-compressor-");
    private final InMemoryObjectStore objectStore = new InMemoryObjectStore();
    private final Map<Layout, TestRestorableBackupStore> backupStores = new EnumMap<>(Layout.class);
    private final Map<Layout, BackupService> backupServices = new EnumMap<>(Layout.class);
    private final Map<Layout, BackupConfirmationRecorder> confirmations =
        new EnumMap<>(Layout.class);
    private final Map<Layout, BackupMetadataModel> metadata = new EnumMap<>(Layout.class);
    private final Path root;
    private final Path dataDirectory;
    private final SegmentedJournal journal;
    private final FileBasedSnapshotStore snapshotStore;
    private final TreeMap<Long, JournalEntry> written = new TreeMap<>();
    private final List<CheckpointRecord> checkpoints = new ArrayList<>();
    private final Map<String, Long> snapshotIndexes = new HashMap<>();
    private final Map<String, Map<String, String>> snapshotFiles = new HashMap<>();
    private @Nullable LogUploads logUploads;
    private long lastPosition;
    private long lastSnapshotIndex;
    private long checkpointId;
    private int restores;

    BackedUpPartition() throws Exception {
      root = Files.createTempDirectory("backup-round-trip");
      try {
        dataDirectory = Files.createDirectories(root.resolve("data"));
        scheduler.beforeEach(null);
        journal =
            SegmentedJournal.builder(meterRegistry)
                .withDirectory(dataDirectory.toFile())
                .withName(raftPartition(dataDirectory).name())
                .withMaxSegmentSize(MAX_SEGMENT_SIZE)
                .withMetaStore(new JournalMetaStore.InMemory())
                .build();
        snapshotStore =
            new FileBasedSnapshotStore(
                NODE_ID,
                PARTITION_ID,
                dataDirectory,
                path -> SnapshotFilesInfo.none(),
                meterRegistry);
        await(scheduler.submitActor(snapshotStore));
        for (final var layout : Layout.values()) {
          final var backupStore =
              new TestRestorableBackupStore(
                  Files.createDirectories(root.resolve("backup-store-" + layout)));
          final var streamingSupport =
              layout == Layout.LEGACY
                  ? StreamingBackupSupport.disabled()
                  : new StreamingBackupSupport(
                      () -> logUploads != null,
                      HISTORY,
                      this::coordinator,
                      () -> CompletableFuture.completedFuture(null));
          if (layout == Layout.STREAMING) {
            backupStore.objectStore = objectStore;
          }
          final var confirmationRecorder = new BackupConfirmationRecorder();
          final var backupService =
              new BackupService(
                  BrokerMemberId.from(NODE_ID),
                  new PartitionId("raft", PARTITION_ID),
                  backupStore,
                  snapshotStore,
                  dataDirectory,
                  index -> CompletableFuture.completedFuture(journal.getTailSegments(index)),
                  meterRegistry,
                  confirmationRecorder,
                  null,
                  null,
                  streamingSupport);
          await(scheduler.submitActor(backupService));
          backupStores.put(layout, backupStore);
          backupServices.put(layout, backupService);
          confirmations.put(layout, confirmationRecorder);
          metadata.put(layout, new BackupMetadataModel(PARTITION_ID));
        }
      } catch (final Exception e) {
        FileUtil.deleteFolder(root);
        throw e;
      }
    }

    void apply(final Operation operation) {
      switch (operation) {
        case final Append append -> append.entries().forEach(this::append);
        case final Checkpoint checkpoint -> checkpoint(checkpoint.backup());
        case final TakeSnapshot snapshot -> takeSnapshot(snapshot.entriesBeforeEnd());
        case final Compact ignored -> compact();
        case final UploadLog ignored -> uploadLog();
        case final DeleteBackup deletion -> deleteBackup(deletion.backupSelector());
      }
    }

    void startLogUploads() {
      startLogUploads(SwitchoverSnapshot.TAKEN_AT_LATEST_BACKUP);
    }

    /**
     * Starts uploading the log as a broker does once its log upload interval is set, and archiving
     * every snapshot from the latest one on. The next backup needs an archived snapshot that the
     * uploaded log continues: with {@link SwitchoverSnapshot#TAKEN_AT_LATEST_BACKUP}, the partition
     * takes one right before the latest backup's checkpoint record, as late as the snapshot cap
     * allows, and uploads from that record on; with {@link SwitchoverSnapshot#KEPT}, it keeps its
     * latest snapshot and, like {@code InitialUploadStartIndex}, uploads from the entry after it,
     * but not before the journal's first entry nor after that checkpoint record.
     */
    void startLogUploads(final SwitchoverSnapshot switchoverSnapshot) {
      if (logUploads != null) {
        return;
      }
      final var backups = backups();
      final long startIndex;
      if (backups.isEmpty()) {
        startIndex = InitialUploadStart.FROM_HEAD.uploadStartIndex();
      } else if (switchoverSnapshot == SwitchoverSnapshot.TAKEN_AT_LATEST_BACKUP) {
        startIndex = backups.getLast().index();
        takeSnapshotAt(startIndex - 1);
      } else {
        final long snapshotTailStart = Math.max(journal.getFirstIndex(), lastSnapshotIndex + 1);
        startIndex = Math.min(backups.getLast().index(), snapshotTailStart);
      }
      // like the uploader, which starts a new range at the journal's first entry if compaction
      // removed the entry to start at
      final long uploadStartIndex = Math.max(journal.getFirstIndex(), startIndex);
      try {
        final var uploadProgress = FileUploadProgress.open(dataDirectory);
        final var logUploader =
            new LogUploader(
                PARTITION_ID,
                objectStore,
                journal::openReader,
                uploadProgress,
                uploaded -> {},
                HISTORY,
                () -> initialUploadStart(startIndex),
                compressor,
                Files.createDirectories(root.resolve("upload-scratch")),
                new LogUploadMetrics(meterRegistry, InstantSource.system()),
                LogUploader.Options.DEFAULT.withMaxObjectBytes(MAX_UPLOADED_OBJECT_BYTES),
                OpenTelemetry.noop());
        final var archive = new SnapshotArchive(objectStore);
        final var snapshotUploader =
            new SnapshotUploader(
                PARTITION_ID,
                archive,
                HISTORY,
                BackupFormatGate.alwaysNewLayout(),
                SnapshotUploadPolicy.uploadEverySnapshot(),
                Runnable::run,
                InstantSource.system(),
                new SnapshotUploadMetrics(meterRegistry, InstantSource.system()));
        await(snapshotStore.addSnapshotListener(snapshotUploader));
        snapshotStore.getLatestSnapshot().ifPresent(snapshotUploader::onNewSnapshot);
        scheduler.workUntilDone();
        final var coordinator =
            new StreamingBackupCoordinator(
                PARTITION_ID,
                objectStore,
                archive,
                snapshotStore,
                HISTORY,
                uploadProgress,
                position -> CompletableFuture.completedFuture(journal.getLastIndex()),
                target -> CompletableActorFuture.completed(logUploader.uploadUpTo(target)),
                snapshotUploader,
                preparationWorker);
        logUploads =
            new LogUploads(
                logUploader, uploadProgress, snapshotUploader, coordinator, uploadStartIndex);
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    // Deleting a backup changes the confirmed predecessor, not where this history began uploading.
    private InitialUploadStart initialUploadStart(final long uploadStartIndex) {
      final var backups = backups();
      if (backups.isEmpty()) {
        return new InitialUploadStart(uploadStartIndex, 0L, 0L);
      }
      final var latest = backups.getLast();
      return new InitialUploadStart(
          uploadStartIndex,
          latest.index(),
          descriptor(Layout.STREAMING, latest).checkpointPosition());
    }

    /**
     * Whether the journal still holds the checkpoint record of the latest backup, at which log
     * uploads start, or there is no backup yet.
     */
    boolean holdsLatestBackupCheckpoint() {
      final var backups = backups();
      return backups.isEmpty() || backups.getLast().index() >= journal.getFirstIndex();
    }

    /**
     * Whether the uploaded log continues the given backup: it holds the entry after the backup's
     * checkpoint record, from which a restore continues the backup's journal.
     */
    boolean uploadedLogContinues(final CheckpointRecord backup) {
      return logUploads != null && backup.index() + 1 >= logUploads.uploadStartIndex();
    }

    /**
     * Whether the uploaded log holds the given backup's checkpoint record, from which alone the
     * streaming backup coordinator proves that a later backup continues it: by positions, an
     * uploaded log starting right after the record could still miss entries without records.
     */
    boolean uploadedLogHoldsCheckpointOf(final CheckpointRecord backup) {
      return logUploads != null && backup.index() >= logUploads.uploadStartIndex();
    }

    /**
     * Whether the restore validation restores the uploaded log past the given backup: it holds
     * every entry from the backup's checkpoint record on, as the uploaded objects do once they
     * start at or before that record. Unlike {@link #uploadedLogContinues}, a log starting right
     * after the record does not do, as the validation cannot tell from positions alone whether
     * entries without records follow the checkpoint.
     */
    boolean validationCoversUploadedLogAfter(final CheckpointRecord backup) {
      return uploadedLogHoldsCheckpointOf(backup);
    }

    List<CheckpointRecord> checkpoints() {
      return List.copyOf(checkpoints);
    }

    /** The index the uploaded log starts at; see {@link LogUploads#uploadStartIndex()}. */
    long uploadStartIndex() {
      return Objects.requireNonNull(logUploads, "log uploads started").uploadStartIndex();
    }

    /** Whether the layout's metadata records the backup as verified to continue its predecessor. */
    boolean isConfirmedContinuation(final Layout layout, final CheckpointRecord backup) {
      return metadata.get(layout).metadata().checkpoints().stream()
          .filter(entry -> entry.checkpointId() == backup.checkpointId())
          .findFirst()
          .orElseThrow()
          .isExplicitlyContiguous();
    }

    List<CheckpointRecord> backups() {
      return checkpoints.stream().filter(CheckpointRecord::isBackup).toList();
    }

    CheckpointRecord checkpoint(final long checkpointId) {
      return checkpoints.stream()
          .filter(checkpoint -> checkpoint.checkpointId() == checkpointId)
          .findFirst()
          .orElseThrow();
    }

    BackupDescriptor descriptor(final Layout layout, final CheckpointRecord backup) {
      return backupStores
          .get(layout)
          .backups
          .get(new BackupIdentifierImpl(NODE_ID, PARTITION_ID, backup.checkpointId()))
          .descriptor();
    }

    boolean isMarkerAfterTheLastBackup(final CheckpointRecord checkpoint) {
      final var backups = backups();
      return logUploads != null
          && !checkpoint.isBackup()
          && !backups.isEmpty()
          && checkpoint.checkpointId() > backups.getLast().checkpointId();
    }

    /**
     * Every chain of backups that restores a checkpoint, by the rules of the backup metadata: a
     * backup continues the previous one if its log includes the previous checkpoint, or, for a
     * backup referring to the uploaded log, if that log continues the previous one; and a restore
     * point lies after the second to last backup, or is the only backup itself.
     */
    List<RestoreChain> restorableChains(final Layout layout) {
      final var backups = backups();
      final var chains = new ArrayList<RestoreChain>();
      for (final var restorePoint : checkpoints) {
        final var last =
            backups.stream()
                .filter(backup -> backup.checkpointId() >= restorePoint.checkpointId())
                .findFirst();
        if (last.isEmpty()) {
          continue;
        }
        final var lastIndex = backups.indexOf(last.get());
        for (int first = lastIndex; first >= 0; first--) {
          if (first < lastIndex && !continues(layout, backups.get(first), backups.get(first + 1))) {
            break;
          }
          final var chain = backups.subList(first, lastIndex + 1);
          final var endsAtRestorePoint =
              chain.size() == 1
                  ? chain.getFirst() == restorePoint
                  : restorePoint.position() > chain.get(chain.size() - 2).position();
          if (endsAtRestorePoint) {
            chains.add(new RestoreChain(List.copyOf(chain), restorePoint));
          }
        }
      }
      return chains;
    }

    /**
     * Whether the checkpoint lies between the first and the last backup of a range the backup
     * metadata of the given layout records.
     */
    boolean isInsideMetadataRange(final Layout layout, final CheckpointRecord checkpoint) {
      final long checkpointId = checkpoint.checkpointId();
      return metadata.get(layout).metadata().ranges().stream()
          .anyMatch(range -> range.start() < checkpointId && checkpointId < range.end());
    }

    /**
     * Whether the backup metadata of the given layout records every backup of the restore in one
     * range, which a time range restore needs to restore them together. Unlike {@link
     * #restorableChains}, which joins backups whose logs continue each other, the ranges follow
     * what the checkpoint appliers recorded: a streaming backup not verified to continue the latest
     * backup when it was confirmed starts a new range, even if a deleted backup in between held the
     * log that continued it.
     */
    boolean connects(final Layout layout, final PartitionRestore restore) {
      final long first = restore.backupIds().first();
      final long last = restore.backupIds().last();
      return metadata.get(layout).metadata().ranges().stream()
          .anyMatch(range -> range.start() <= first && last <= range.end());
    }

    private boolean continues(
        final Layout layout, final CheckpointRecord previous, final CheckpointRecord next) {
      if (layout == Layout.STREAMING && descriptor(layout, next).historyId().isPresent()) {
        return uploadedLogContinues(previous);
      }
      return next.firstLogPosition() <= previous.position();
    }

    /** Stores each layout's backup metadata, as the backup metadata syncer does. */
    private void storeBackupMetadata() {
      for (final var layout : Layout.values()) {
        final var recorded = metadata.get(layout).metadata();
        // only a broker uploading its log names the cluster and tenant its log is uploaded under
        final var stored =
            layout == Layout.LEGACY
                ? recorded
                : new BackupMetadata(
                    recorded.version(),
                    recorded.partitionId(),
                    recorded.lastUpdated(),
                    recorded.checkpoints(),
                    recorded.ranges(),
                    Optional.of(CLUSTER_ID),
                    Optional.of(TENANT_ID));
        try {
          backupStores
              .get(layout)
              .storeBackupMetadata(PARTITION_ID, MAPPER.writeValueAsBytes(stored))
              .join();
        } catch (final IOException e) {
          throw new UncheckedIOException(e);
        }
      }
    }

    /**
     * Resolves a time range from and to the checkpoint's timestamp as the restore of a cluster
     * without secondary storage does, or empty if the backups do not cover it. Any other failure
     * fails the property, as the generated backups are consistent and the store is reachable.
     */
    Optional<PartitionRestore> resolveTimeRange(
        final Layout layout, final CheckpointRecord checkpoint) {
      storeBackupMetadata();
      final var time = checkpoint.timestamp().toString();
      final var result =
          new RestoreValidator(PARTITION_COUNT, backupStores.get(layout), null)
              .validate(
                  new RestoreRequest(
                      "default",
                      new TenantRestoreArguments(
                          new RestoreParameters(List.of(), time, time), "none", true),
                      false));
      if (result.isLeft()) {
        if (result.getLeft() instanceof final RestoreFailure failure
            && failure.reason() == Reason.RESTORE_POINT_UNAVAILABLE) {
          return Optional.empty();
        }
        throw new AssertionError(
            "Expected the %s layout to resolve %s or find it unavailable"
                .formatted(layout, checkpoint),
            result.getLeft());
      }
      return Optional.of(result.get().partitions().get(PARTITION_ID));
    }

    Restored restore(final Layout layout, final PartitionRestore restore)
        throws IOException, FlushException {
      final var directory = Files.createDirectories(root.resolve("restore-" + restores++));
      try {
        final var raftPartition = raftPartition(directory);
        new PartitionRestoreService(
                backupStores.get(layout),
                raftPartition,
                NODE_ID,
                path -> SnapshotFilesInfo.none(),
                meterRegistry,
                // the property covers the restored journal, not the Raft members
                RaftMembersSource.BACKED_UP_LOG)
            .restore(restore, BackupValidator.none());

        final var entries = new ArrayList<JournalEntry>();
        try (final var restoredJournal =
                SegmentedJournal.builder(meterRegistry)
                    .withDirectory(directory.toFile())
                    .withName(raftPartition.name())
                    // the journal prepares its next segment, which needs no space when reading
                    .withMaxSegmentSize(MAX_SEGMENT_SIZE)
                    .withMetaStore(new JournalMetaStore.InMemory())
                    .build();
            final var reader = restoredJournal.openReader()) {
          while (reader.hasNext()) {
            final var record = reader.next();
            final var data = new byte[record.data().capacity()];
            record.data().getBytes(0, data);
            entries.add(new JournalEntry(record.index(), record.asqn(), hex(data)));
          }
        }
        final var snapshots = new HashMap<String, Map<String, String>>();
        final var snapshotsDirectory = directory.resolve("snapshots");
        if (Files.exists(snapshotsDirectory)) {
          try (final var files = Files.list(snapshotsDirectory)) {
            for (final var snapshot : files.filter(Files::isDirectory).toList()) {
              snapshots.put(snapshot.getFileName().toString(), filesOf(snapshot));
            }
          }
        }
        return new Restored(entries, snapshots);
      } finally {
        FileUtil.deleteFolder(directory);
      }
    }

    List<JournalEntry> written(final long fromIndex, final long toIndex) {
      return List.copyOf(written.subMap(fromIndex, true, toIndex, true).values());
    }

    Map<String, String> snapshotFiles(final String snapshotId) {
      return snapshotFiles.get(snapshotId);
    }

    long snapshotIndex(final String snapshotId) {
      return snapshotIndexes.get(snapshotId);
    }

    private @Nullable StreamingBackupCoordinator coordinator() {
      return logUploads == null ? null : logUploads.coordinator();
    }

    private void append(final Entry entry) {
      if (entry.application()) {
        final var asqn = lastPosition + 1;
        lastPosition += entry.records();
        write(asqn, TestRaftEntries.applicationEntry(asqn, entry.records()));
      } else {
        write(SegmentedJournal.ASQN_IGNORE, TestRaftEntries.configurationEntry());
      }
    }

    private long write(final long asqn, final byte[] data) {
      final var record = journal.append(asqn, new DirectBufferWriter(new UnsafeBuffer(data)));
      written.put(record.index(), new JournalEntry(record.index(), asqn, hex(data)));
      return record.index();
    }

    private PreparedBackup prepareProposal() throws Exception {
      final long id = ++checkpointId;
      final long position = ++lastPosition;
      final long index = write(position, TestRaftEntries.applicationEntry(position, 1));
      final var proposal =
          Objects.requireNonNull(coordinator())
              .prepare(
                  new BackupIdentifierImpl(NODE_ID, PARTITION_ID, id),
                  new BackupDescriptorImpl(
                      position,
                      PARTITION_COUNT,
                      "test",
                      Instant.EPOCH.plusSeconds(id),
                      CheckpointType.SCHEDULED_BACKUP));
      for (int round = 0; round < MAX_PREPARATION_ROUNDS && !proposal.isDone(); round++) {
        scheduler.workUntilDone();
        awaitPreparationWorker();
      }
      final var prepared = proposal.get(5, TimeUnit.SECONDS);
      checkpoints.add(
          new CheckpointRecord(
              id, index, position, prepared.firstLogPosition(), prepared.snapshotIndex()));
      return prepared;
    }

    private void checkpoint(final boolean backup) {
      checkpointId++;
      final var position = ++lastPosition;
      final var index = write(position, TestRaftEntries.applicationEntry(position, 1));
      final var timestamp = Instant.EPOCH.plusSeconds(checkpointId);
      if (!backup) {
        checkpoints.add(new CheckpointRecord(checkpointId, index, position, null, null));
        // the broker records the partition count it took the marker with
        final var marker =
            new CheckpointEntry(
                checkpointId,
                position,
                timestamp,
                CheckpointType.MARKER,
                OptionalLong.empty(),
                Optional.empty(),
                OptionalInt.of(PARTITION_COUNT));
        metadata.values().forEach(layout -> layout.record(marker));
        return;
      }

      final var backups = backups();
      final var previous = backups.isEmpty() ? null : backups.getLast();
      // a backup records the position of the latest backup it continues
      final var descriptor =
          new BackupDescriptorImpl(
              Optional.empty(),
              OptionalLong.of(previous == null ? -1 : previous.position()),
              position,
              PARTITION_COUNT,
              "test",
              timestamp,
              CheckpointType.SCHEDULED_BACKUP);
      final var legacy = takeBackup(Layout.LEGACY, descriptor);
      final var streaming = takeBackup(Layout.STREAMING, descriptor);
      final var firstLogPosition = legacy.descriptor().firstLogPosition().orElseThrow();
      final var snapshotId = legacy.descriptor().snapshotId().orElse(null);
      final var record =
          new CheckpointRecord(
              checkpointId,
              index,
              position,
              firstLogPosition,
              snapshotId == null ? null : snapshotIndexes.get(snapshotId));
      final var streamed = streaming.descriptor().historyId().isPresent();
      recordConfirmedBackup(Layout.LEGACY, position, timestamp, false);
      recordConfirmedBackup(
          Layout.STREAMING,
          position,
          timestamp,
          streamed && previous != null && uploadedLogHoldsCheckpointOf(previous));
      checkpoints.add(record);
    }

    /**
     * Records the backup in the layout's metadata as the checkpoint appliers do with its
     * confirmation: it is explicitly contiguous if it was verified to continue the latest backup,
     * and starts a new range if it was verified not to. That must be what the test expects of the
     * layout: a streaming backup continues the previous one if the uploaded log holds its
     * checkpoint record, a legacy backup is never verified.
     */
    private void recordConfirmedBackup(
        final Layout layout,
        final long position,
        final Instant timestamp,
        final boolean expectedContiguous) {
      final var confirmation = confirmations.get(layout).confirmation(checkpointId).orElseThrow();
      final var model = metadata.get(layout);
      final var contiguous =
          model.isVerifiedContinuation(confirmation.contiguousWithBackupPosition(), position);
      assertThat(contiguous)
          .describedAs(
              "backup %d in the %s layout confirmed as continuing the backup at position %d",
              checkpointId, layout, confirmation.contiguousWithBackupPosition())
          .isEqualTo(expectedContiguous);
      model.recordConfirmedBackup(
          new CheckpointEntry(
              checkpointId,
              position,
              timestamp,
              CheckpointType.SCHEDULED_BACKUP,
              OptionalLong.of(confirmation.firstLogPosition())),
          confirmation.contiguousWithBackupPosition());
    }

    private Backup takeBackup(final Layout layout, final BackupDescriptor descriptor) {
      final var saved =
          backupStores
              .get(layout)
              .waitForBackup(new BackupIdentifierImpl(NODE_ID, PARTITION_ID, checkpointId));
      backupServices.get(layout).takeBackup(checkpointId, descriptor);
      // a streaming backup is prepared on a worker thread, which can wait for an actor
      for (int round = 0; round < MAX_PREPARATION_ROUNDS && !saved.isDone(); round++) {
        scheduler.workUntilDone();
        awaitPreparationWorker();
      }
      assertThat(saved).describedAs("backup %d in the %s layout", checkpointId, layout).isDone();
      return saved.join();
    }

    private void awaitPreparationWorker() {
      try {
        preparationWorker.submit(() -> {}).get(100, TimeUnit.MILLISECONDS);
      } catch (final TimeoutException e) {
        // the worker waits for an actor, which the next round runs
      } catch (final InterruptedException | ExecutionException e) {
        throw new IllegalStateException(e);
      }
    }

    /**
     * Takes a snapshot as a partition with continuous backups does: at most at the entry before the
     * latest backup's checkpoint record, and not at all before the first backup, so that the log a
     * later backup needs is never compacted.
     */
    private void takeSnapshot(final int entriesBeforeEnd) {
      final var backups = backups();
      if (backups.isEmpty()) {
        return;
      }
      takeSnapshotAt(
          Math.min(journal.getLastIndex() - entriesBeforeEnd, backups.getLast().index() - 1));
    }

    void takeSnapshotPastTheLatestBackup() {
      takeSnapshotAt(journal.getLastIndex());
    }

    private void takeSnapshotAt(final long index) {
      if (index <= lastSnapshotIndex || index < journal.getFirstIndex()) {
        return;
      }
      // the last record up to the snapshot, as positions are contiguous: the one right before the
      // first record after it, or the last record of all
      final var firstRecordAfter =
          written.tailMap(index, false).values().stream()
              .mapToLong(JournalEntry::asqn)
              .filter(asqn -> asqn != SegmentedJournal.ASQN_IGNORE)
              .findFirst();
      final long processed =
          firstRecordAfter.isPresent() ? firstRecordAfter.getAsLong() - 1 : lastPosition;
      final var transientSnapshot =
          snapshotStore.newTransientSnapshot(index, 1, processed, processed, false).get();
      transientSnapshot.take(
          path -> {
            try {
              FileUtil.ensureDirectoryExists(path);
              Files.writeString(path.resolve("state"), "state at " + index);
            } catch (final IOException e) {
              throw new UncheckedIOException(e);
            }
          });
      final var persisted =
          await(
              transientSnapshot
                  .withLastFollowupEventPosition(processed)
                  .withMaxExportedPosition(processed)
                  .persist());
      snapshotIndexes.put(persisted.getId(), index);
      try {
        snapshotFiles.put(persisted.getId(), filesOf(persisted.getPath()));
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
      lastSnapshotIndex = index;
    }

    private void compact() {
      final long compactableIndex =
          logUploads == null
              ? lastSnapshotIndex
              : Math.min(lastSnapshotIndex, logUploads.uploadedIndex() + 1);
      journal.deleteUntil(compactableIndex);
    }

    private void uploadLog() {
      if (logUploads != null) {
        logUploads.logUploader().uploadUpTo(journal.getLastIndex());
      }
    }

    private void deleteBackup(final int backupSelector) {
      final var backups = backups();
      if (backups.isEmpty()) {
        return;
      }
      final var deleted = backups.get(backupSelector % backups.size());
      checkpoints.remove(deleted);
      for (final var layout : Layout.values()) {
        backupStores
            .get(layout)
            .delete(new BackupIdentifierImpl(NODE_ID, PARTITION_ID, deleted.checkpointId()))
            .join();
        metadata.get(layout).deleteBackup(deleted.checkpointId());
      }
    }

    private <T> T await(final ActorFuture<T> future) {
      scheduler.workUntilDone();
      assertThat((Future<T>) future).describedAs("actor future after running all actors").isDone();
      return future.join();
    }

    private RaftPartition raftPartition(final Path directory) {
      final var metadata =
          new PartitionMetadata(
              new PartitionId("raft", PARTITION_ID), Set.of(), Map.of(), 1, new MemberId("1"));
      return new RaftPartition(metadata, null, directory.toFile(), meterRegistry);
    }

    private static Map<String, String> filesOf(final Path directory) throws IOException {
      try (final var files = Files.list(directory)) {
        return files
            .filter(Files::isRegularFile)
            .collect(
                Collectors.toMap(
                    file -> file.getFileName().toString(),
                    file -> {
                      try {
                        return hex(Files.readAllBytes(file));
                      } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                      }
                    }));
      }
    }

    private static String hex(final byte[] bytes) {
      return HexFormat.of().formatHex(bytes);
    }

    @Override
    public void close() throws Exception {
      try {
        if (logUploads != null) {
          logUploads.snapshotUploader().closeAsync();
        }
        backupServices.values().forEach(BackupService::closeAsync);
        snapshotStore.closeAsync();
        scheduler.workUntilDone();
        scheduler.afterEach(null);
        preparationWorker.shutdownNow();
        journal.close();
        meterRegistry.close();
      } finally {
        compressor.close();
        FileUtil.deleteFolder(root);
      }
    }
  }
}

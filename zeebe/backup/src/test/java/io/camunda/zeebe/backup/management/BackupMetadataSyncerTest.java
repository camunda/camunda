/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.metrics.BackupMetadataSyncerMetricsDoc;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class BackupMetadataSyncerTest {

  @Mock private BackupStore backupStore;

  private BackupMetadataSyncer syncer;

  @BeforeEach
  void setUp() {
    syncer = new BackupMetadataSyncer(backupStore, new SimpleMeterRegistry());
  }

  @Test
  void shouldSerializeCheckpointsAndRanges() throws Exception {
    // given
    final var checkpointEntry =
        new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 10L, 1000L, 100L, 50L);
    final var range = new BackupRange(10L, 20L);

    final var contentCaptor = ArgumentCaptor.forClass(byte[].class);
    when(backupStore.storeBackupMetadata(eq(1), contentCaptor.capture()))
        .thenReturn(CompletableFuture.completedFuture(null));

    // when
    syncer.store(1, List.of(checkpointEntry), List.of(range)).join();

    // then - verify the content is valid JSON that deserializes correctly
    final var manifest =
        BackupMetadataSyncer.MAPPER.readValue(contentCaptor.getValue(), BackupMetadata.class);
    assertThat(manifest.partitionId()).isOne();
    assertThat(manifest.checkpoints()).hasSize(1);
    assertThat(manifest.checkpoints().getFirst().checkpointId()).isEqualTo(10L);
    assertThat(manifest.checkpoints().getFirst().checkpointPosition()).isEqualTo(100L);
    assertThat(manifest.checkpoints().getFirst().checkpointType())
        .isEqualTo(CheckpointType.SCHEDULED_BACKUP);
    assertThat(manifest.checkpoints().getFirst().firstLogPosition())
        .isEqualTo(OptionalLong.of(50L));
    assertThat(manifest.ranges()).hasSize(1);
    assertThat(manifest.ranges().getFirst().start()).isEqualTo(10L);
    assertThat(manifest.ranges().getFirst().end()).isEqualTo(20L);
  }

  @Test
  void shouldReturnEmptyWhenMissingFromStore() {
    // given
    when(backupStore.loadBackupMetadata(1))
        .thenReturn(CompletableFuture.completedFuture(Optional.empty()));

    // when
    final var result = syncer.load(1).join();

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldLoadManifestWithCheckpointsAndRanges() {
    // given
    final var checkpoints =
        List.of(
            new BackupMetadata.CheckpointEntry(
                1L,
                100L,
                Instant.ofEpochMilli(1000),
                CheckpointType.SCHEDULED_BACKUP,
                OptionalLong.of(50L)),
            new BackupMetadata.CheckpointEntry(
                2L,
                200L,
                Instant.ofEpochMilli(2000),
                CheckpointType.MANUAL_BACKUP,
                OptionalLong.of(150L)));
    final var ranges = List.of(new RangeEntry(1L, 2L));
    final var manifest =
        new BackupMetadata(BackupMetadata.VERSION, 1, Instant.now(), checkpoints, ranges);
    final var bytes = serializeManifest(manifest);

    when(backupStore.loadBackupMetadata(1))
        .thenReturn(CompletableFuture.completedFuture(Optional.of(bytes)));

    // when
    final var result = syncer.load(1).join();

    // then
    assertThat(result).isPresent();
    final var loaded = result.get();
    assertThat(loaded.checkpoints()).hasSize(2);
    assertThat(loaded.checkpoints().get(0).checkpointId()).isEqualTo(1L);
    assertThat(loaded.checkpoints().get(1).checkpointId()).isEqualTo(2L);
    assertThat(loaded.ranges()).hasSize(1);
    assertThat(loaded.ranges().getFirst().start()).isEqualTo(1L);
    assertThat(loaded.ranges().getFirst().end()).isEqualTo(2L);
  }

  @Test
  void shouldSerializeMarkerWithoutFirstLogPosition() throws IOException {
    // given
    final var checkpointEntry = new Checkpoint(CheckpointType.MARKER, 10L, 1000L, 100L, -1L);
    final var range = new BackupRange(10L, 20L);

    final var contentCaptor = ArgumentCaptor.forClass(byte[].class);
    when(backupStore.storeBackupMetadata(eq(1), contentCaptor.capture()))
        .thenReturn(CompletableFuture.completedFuture(null));

    // when
    syncer.store(1, List.of(checkpointEntry), List.of(range)).join();

    // then - verify the content is valid JSON that deserializes correctly
    final var manifest =
        BackupMetadataSyncer.MAPPER.readValue(contentCaptor.getValue(), BackupMetadata.class);
    assertThat(manifest.partitionId()).isOne();
    assertThat(manifest.checkpoints()).hasSize(1);
    assertThat(manifest.checkpoints().getFirst().checkpointId()).isEqualTo(10L);
    assertThat(manifest.checkpoints().getFirst().checkpointPosition()).isEqualTo(100L);
    assertThat(manifest.checkpoints().getFirst().checkpointType()).isEqualTo(CheckpointType.MARKER);
    assertThat(manifest.checkpoints().getFirst().firstLogPosition()).isEmpty();

    assertThat(manifest.ranges()).hasSize(1);
    assertThat(manifest.ranges().getFirst().start()).isEqualTo(10L);
    assertThat(manifest.ranges().getFirst().end()).isEqualTo(20L);
  }

  @Test
  void shouldParseMetadataWithoutFirstLogPositionOnMarker() {
    // given
    final var metadata =
        """
        {
            "version": 1,
            "partitionId": 1,
            "lastUpdated": "2026-02-27T06:00:29.349354439Z",
            "checkpoints": [
                {
                    "checkpointId": 1772172018889,
                    "checkpointPosition": 744,
                    "checkpointTimestamp": "2026-02-27T06:00:18.889Z",
                    "checkpointType": "MARKER"
                },
                {
                    "checkpointId": 1772172029318,
                    "checkpointPosition": 752,
                    "checkpointTimestamp": "2026-02-27T06:00:29.346Z",
                    "checkpointType": "SCHEDULED_BACKUP",
                    "firstLogPosition": 1
                }
            ],
            "ranges": [
                {
                    "start": 1772172029318,
                    "end": 1772172029318
                }
            ]
        }
        """;

    final BackupStore store = mock(BackupStore.class);
    final BackupMetadataSyncer syncer = new BackupMetadataSyncer(store, new SimpleMeterRegistry());
    when(store.loadBackupMetadata(anyInt()))
        .thenReturn(CompletableFuture.completedFuture(Optional.of(metadata.getBytes())));

    // when
    final var loadedMetadata = syncer.load(1).join();

    // then
    assertThat(loadedMetadata.isPresent());
    assertThat(loadedMetadata.get().checkpoints().size() == 2);
    final var cp =
        loadedMetadata.get().checkpoints().stream()
            .filter(f -> f.checkpointType() == CheckpointType.MARKER)
            .findFirst();
    assertThat(cp).isPresent();
    assertThat(cp.get().firstLogPosition()).isEmpty();

    final var marker =
        loadedMetadata.get().checkpoints().stream()
            .filter(f -> f.checkpointType() == CheckpointType.SCHEDULED_BACKUP)
            .findFirst();
    assertThat(marker).isPresent();
    assertThat(marker.get().firstLogPosition()).isEqualTo(OptionalLong.of(1L));
  }

  private static byte[] serializeManifest(final BackupMetadata manifest) {
    try {
      return BackupMetadataSyncer.MAPPER.writeValueAsBytes(manifest);
    } catch (final Exception e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Round trip from the checkpoint state a partition keeps to the metadata a restore reads: the
   * explicit continuity flag and the history identity must survive syncing, and legacy entries must
   * keep serializing without the fields older readers do not know.
   */
  @Nested
  final class CheckpointStateRoundTripTest {

    private static final int PARTITION_ID = 1;

    @TempDir Path database;
    private ZeebeDb<ZbColumnFamilies> zeebeDb;
    private DbCheckpointMetadataState checkpoints;
    private DbBackupRangeState ranges;
    private final AtomicReference<byte @Nullable []> storedMetadata = new AtomicReference<>();
    private final BackupStore store = mock(BackupStore.class);

    @BeforeEach
    void setUp() {
      zeebeDb =
          new ZeebeRocksDbFactory<ZbColumnFamilies>(
                  new RocksDbConfiguration(),
                  new ConsistencyChecksSettings(true, true),
                  new AccessMetricsConfiguration(Kind.NONE),
                  SimpleMeterRegistry::new)
              .createDb(database.toFile());
      checkpoints = new DbCheckpointMetadataState(zeebeDb, zeebeDb.createContext());
      ranges = new DbBackupRangeState(zeebeDb, zeebeDb.createContext());
      when(store.storeBackupMetadata(eq(PARTITION_ID), any()))
          .thenAnswer(
              call -> {
                storedMetadata.set(call.getArgument(1));
                return CompletableFuture.completedFuture(null);
              });
      when(store.loadBackupMetadata(PARTITION_ID))
          .thenAnswer(
              call -> CompletableFuture.completedFuture(Optional.ofNullable(storedMetadata.get())));
    }

    @AfterEach
    void tearDown() throws Exception {
      zeebeDb.close();
    }

    @Test
    void shouldRoundTripExplicitContinuityAndLegacyEntries() throws IOException {
      // given - a legacy backup followed by a streaming backup whose continuity was verified
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, false);
      checkpoints.addBackupCheckpoint(2L, 500L, 2000L, CheckpointType.SCHEDULED_BACKUP, 400L, true);
      ranges.startNewRange(1L);
      ranges.updateRangeEnd(1L, 2L);
      final var syncer = new BackupMetadataSyncer(store, new SimpleMeterRegistry());

      // when
      syncer.store(PARTITION_ID, checkpoints.getAllCheckpoints(), ranges.getAllRanges()).join();
      final var loaded = syncer.load(PARTITION_ID).join().orElseThrow();

      // then - only the verified backup carries the flag; the legacy entry omits the field
      assertThat(loaded.checkpoints())
          .extracting(CheckpointEntry::checkpointId, CheckpointEntry::isExplicitlyContiguous)
          .containsExactly(tuple(1L, false), tuple(2L, true));
      final var serializedCheckpoints = storedJson().get("checkpoints");
      assertThat(serializedCheckpoints.get(0).has("contiguous")).isFalse();
      assertThat(serializedCheckpoints.get(1).get("contiguous").asBoolean()).isTrue();
      assertThat(loaded.ranges()).containsExactly(new RangeEntry(1L, 2L));
    }

    @Test
    void shouldStampKnownHistoryIdentity() throws IOException {
      // given
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, true);
      final var history =
          new HistoryInfo("cluster-a", "tenant-b", UUID.randomUUID(), Instant.ofEpochMilli(1));
      final var syncer =
          new BackupMetadataSyncer(store, new SimpleMeterRegistry(), () -> Optional.of(history));

      // when
      syncer.store(PARTITION_ID, checkpoints.getAllCheckpoints(), ranges.getAllRanges()).join();
      final var loaded = syncer.load(PARTITION_ID).join().orElseThrow();

      // then
      assertThat(loaded.clusterId()).contains("cluster-a");
      assertThat(loaded.tenantId()).contains("tenant-b");
    }

    @Test
    void shouldOmitUnknownHistoryIdentity() throws IOException {
      // given
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, true);
      final var syncer =
          new BackupMetadataSyncer(store, new SimpleMeterRegistry(), Optional::empty);

      // when
      syncer.store(PARTITION_ID, checkpoints.getAllCheckpoints(), ranges.getAllRanges()).join();
      final var loaded = syncer.load(PARTITION_ID).join().orElseThrow();

      // then
      assertThat(loaded.clusterId()).isEmpty();
      assertThat(loaded.tenantId()).isEmpty();
      assertThat(storedJson().has("clusterId")).isFalse();
      assertThat(storedJson().has("tenantId")).isFalse();
    }

    private JsonNode storedJson() throws IOException {
      return BackupMetadataSyncer.MAPPER.readTree(storedMetadata.get());
    }
  }

  @Nested
  final class MetricsTest {

    private static final int PARTITION_ID = 1;

    @Mock private BackupStore backupStore;

    private SimpleMeterRegistry registry;
    private BackupMetadataSyncer syncer;

    @BeforeEach
    void setUp() {
      registry = new SimpleMeterRegistry();
      syncer = new BackupMetadataSyncer(backupStore, registry);
    }

    @Test
    void shouldIncrementCompletedCounterOnSuccess() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.completedFuture(null));

      // when
      syncer.store(PARTITION_ID, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

      // then
      final var counter =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_TOTAL.getName())
              .tag("result", "completed")
              .tag("partition", String.valueOf(PARTITION_ID))
              .counter();
      assertThat(counter).isNotNull();
      assertThat(counter.count()).isEqualTo(1);
    }

    @Test
    void shouldRecordUploadDurationOnSuccess() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.completedFuture(null));

      // when
      syncer.store(PARTITION_ID, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

      // then
      final var timer =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_DURATION.getName())
              .tag("partition", String.valueOf(PARTITION_ID))
              .timer();
      assertThat(timer).isNotNull();
      assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    void shouldRecordSerializedSizeOnSuccess() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.completedFuture(null));

      // when
      syncer.store(PARTITION_ID, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

      // then
      final var gauge =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_SERIALIZED_SIZE.getName())
              .tag("partition", String.valueOf(PARTITION_ID))
              .gauge();
      assertThat(gauge).isNotNull();
      assertThat(gauge.value()).isGreaterThan(0);
    }

    @Test
    void shouldIncrementFailedCounterOnUploadFailure() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("upload error")));

      // when
      syncer
          .store(PARTITION_ID, List.of(sampleCheckpoint()), List.of(sampleRange()))
          .exceptionally(e -> null)
          .join();

      // then
      final var failedCounter =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_TOTAL.getName())
              .tag("result", "failed")
              .tag("partition", String.valueOf(PARTITION_ID))
              .counter();
      assertThat(failedCounter).isNotNull();
      assertThat(failedCounter.count()).isEqualTo(1);

      // and no completed counter was recorded
      final var completedCounter =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_TOTAL.getName())
              .tag("result", "completed")
              .counter();
      assertThat(completedCounter).isNull();
    }

    @Test
    void shouldRecordDurationOnUploadFailure() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("upload error")));

      // when
      syncer
          .store(PARTITION_ID, List.of(sampleCheckpoint()), List.of(sampleRange()))
          .exceptionally(e -> null)
          .join();

      // then
      final var timer =
          registry
              .find(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_DURATION.getName())
              .tag("partition", String.valueOf(PARTITION_ID))
              .timer();
      assertThat(timer).isNotNull();
      assertThat(timer.count()).isEqualTo(1);
    }

    private Checkpoint sampleCheckpoint() {
      return new Checkpoint(CheckpointType.SCHEDULED_BACKUP, 10L, 1000L, 100L, 50L);
    }

    private BackupRange sampleRange() {
      return new BackupRange(10L, 20L);
    }
  }
}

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
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.metrics.BackupMetadataSyncerMetricsDoc;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.ScheduledTimer;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class BackupMetadataSyncerTest {

  @Mock private BackupStore backupStore;

  private BackupMetadataSyncer syncer;
  private long revision;

  @BeforeEach
  void setUp() {
    syncer = newSyncer(backupStore, new SimpleMeterRegistry(), new TestConcurrencyControl(true));
  }

  /** Stores the given state as the next revision, as the stream processor commits it. */
  private CompletableFuture<BackupMetadataSnapshot> store(
      final BackupMetadataSyncer syncer,
      final List<Checkpoint> checkpoints,
      final List<BackupRange> ranges) {
    return syncer.store(new BackupMetadataSnapshot(++revision, checkpoints, ranges));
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
    store(syncer, List.of(checkpointEntry), List.of(range)).join();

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
    final var result = BackupMetadataSyncer.load(backupStore, 1, Runnable::run).join();

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldReturnEmptyWhenStoredMetadataIsJsonNull() {
    // given
    when(backupStore.loadBackupMetadata(1))
        .thenReturn(
            CompletableFuture.completedFuture(
                Optional.of("null".getBytes(StandardCharsets.UTF_8))));

    // when
    final var result = BackupMetadataSyncer.load(backupStore, 1, Runnable::run);

    // then
    assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(Optional.empty());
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
    final var result = BackupMetadataSyncer.load(backupStore, 1, Runnable::run).join();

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
    store(syncer, List.of(checkpointEntry), List.of(range)).join();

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
    when(store.loadBackupMetadata(anyInt()))
        .thenReturn(CompletableFuture.completedFuture(Optional.of(metadata.getBytes())));

    // when
    final var loadedMetadata = BackupMetadataSyncer.load(store, 1, Runnable::run).join();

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

  private static BackupMetadataSyncer newSyncer(
      final BackupStore store,
      final MeterRegistry registry,
      final ConcurrencyControl concurrencyControl) {
    return new BackupMetadataSyncer(1, store, registry, Optional::empty, concurrencyControl);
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
      final var syncer = newRoundTripSyncer(Optional::empty);

      // when
      syncer
          .store(
              new BackupMetadataSnapshot(
                  1, checkpoints.getAllCheckpoints(), List.copyOf(ranges.getAllRanges())))
          .join();
      final var loaded =
          BackupMetadataSyncer.load(store, PARTITION_ID, Runnable::run).join().orElseThrow();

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
    void shouldRoundTripTheNumberOfPartitionsOfMarkersThatRecordedIt() throws IOException {
      // given - a marker taken while the group had three partitions, and one that did not record
      // it, as during scaling or on an older broker
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, false);
      checkpoints.addMarkerCheckpoint(2L, 200L, 2000L, 3);
      checkpoints.addMarkerCheckpoint(3L, 300L, 3000L);
      ranges.startNewRange(1L);
      final var syncer = newRoundTripSyncer(Optional::empty);

      // when
      syncer
          .store(
              new BackupMetadataSnapshot(
                  1, checkpoints.getAllCheckpoints(), List.copyOf(ranges.getAllRanges())))
          .join();
      final var loaded =
          BackupMetadataSyncer.load(store, PARTITION_ID, Runnable::run).join().orElseThrow();

      // then - only the marker that recorded it carries the count; the others omit the field
      assertThat(loaded.checkpoints())
          .extracting(CheckpointEntry::checkpointId, CheckpointEntry::numberOfPartitions)
          .containsExactly(
              tuple(1L, OptionalInt.empty()),
              tuple(2L, OptionalInt.of(3)),
              tuple(3L, OptionalInt.empty()));
      final var serializedCheckpoints = storedJson().get("checkpoints");
      assertThat(serializedCheckpoints.get(0).has("numberOfPartitions")).isFalse();
      assertThat(serializedCheckpoints.get(1).get("numberOfPartitions").asInt()).isEqualTo(3);
      assertThat(serializedCheckpoints.get(2).has("numberOfPartitions")).isFalse();
    }

    @Test
    void shouldStampKnownHistoryIdentity() throws IOException {
      // given
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, true);
      final var history =
          new HistoryInfo("cluster-a", "tenant-b", UUID.randomUUID(), Instant.ofEpochMilli(1));
      final var syncer = newRoundTripSyncer(() -> Optional.of(history));

      // when
      syncer
          .store(
              new BackupMetadataSnapshot(
                  1, checkpoints.getAllCheckpoints(), List.copyOf(ranges.getAllRanges())))
          .join();
      final var loaded =
          BackupMetadataSyncer.load(store, PARTITION_ID, Runnable::run).join().orElseThrow();

      // then
      assertThat(loaded.clusterId()).contains("cluster-a");
      assertThat(loaded.tenantId()).contains("tenant-b");
    }

    @Test
    void shouldOmitUnknownHistoryIdentity() throws IOException {
      // given
      checkpoints.addBackupCheckpoint(1L, 100L, 1000L, CheckpointType.SCHEDULED_BACKUP, 50L, true);
      final var syncer = newRoundTripSyncer(Optional::empty);

      // when
      syncer
          .store(
              new BackupMetadataSnapshot(
                  1, checkpoints.getAllCheckpoints(), List.copyOf(ranges.getAllRanges())))
          .join();
      final var loaded =
          BackupMetadataSyncer.load(store, PARTITION_ID, Runnable::run).join().orElseThrow();

      // then
      assertThat(loaded.clusterId()).isEmpty();
      assertThat(loaded.tenantId()).isEmpty();
      assertThat(storedJson().has("clusterId")).isFalse();
      assertThat(storedJson().has("tenantId")).isFalse();
    }

    private BackupMetadataSyncer newRoundTripSyncer(final HistorySupplier historySupplier) {
      return new BackupMetadataSyncer(
          PARTITION_ID,
          store,
          new SimpleMeterRegistry(),
          historySupplier,
          new TestConcurrencyControl(true));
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
      syncer = newSyncer(backupStore, registry, new TestConcurrencyControl(true));
    }

    @Test
    void shouldIncrementCompletedCounterOnSuccess() {
      // given
      when(backupStore.storeBackupMetadata(anyInt(), any()))
          .thenReturn(CompletableFuture.completedFuture(null));

      // when
      store(syncer, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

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
      store(syncer, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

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
      store(syncer, List.of(sampleCheckpoint()), List.of(sampleRange())).join();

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
      store(syncer, List.of(sampleCheckpoint()), List.of(sampleRange()))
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
      store(syncer, List.of(sampleCheckpoint()), List.of(sampleRange()))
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

  /**
   * Drives the syncer against a store whose writes the test completes by hand, on a concurrency
   * control whose retry timers only fire on {@link TestConcurrencyControl#runAll()}.
   */
  @Nested
  final class DurabilityTest {

    private static final int WARNED_PARTITION = 4711;

    private final List<Write> writes = new ArrayList<>();
    private final List<Long> retryDelays = new ArrayList<>();
    private final List<Runnable> retryCallbacks = new ArrayList<>();
    private final List<Runnable> stallChecks = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    private final TestConcurrencyControl concurrencyControl =
        new TestConcurrencyControl(true) {
          @Override
          public ScheduledTimer schedule(final long delayMs, final Runnable runnable) {
            if (delayMs == BackupMetadataSyncer.STALLED_WRITE_THRESHOLD.toMillis()) {
              // stall checks only fire when a test fires them, not on runAll()
              stallChecks.add(runnable);
              return () -> stallChecks.remove(runnable);
            }
            retryDelays.add(delayMs);
            retryCallbacks.add(runnable);
            return super.schedule(delayMs, runnable);
          }
        };
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final BackupStore store = mock(BackupStore.class);
    private BackupMetadataSyncer syncer;
    private BackupMetadataSyncer warnedSyncer;
    private byte @Nullable [] storedContent;

    @BeforeEach
    void setUp() {
      lenient()
          .when(store.storeBackupMetadata(anyInt(), any()))
          .thenAnswer(
              invocation -> {
                final var write = new Write(invocation.getArgument(1), new CompletableFuture<>());
                writes.add(write);
                return write.result();
              });
      syncer = newSyncer(store, registry, concurrencyControl);
      // its own partition, so warnings of syncers in tests running concurrently are told apart
      warnedSyncer =
          new BackupMetadataSyncer(
              WARNED_PARTITION,
              store,
              registry,
              Optional::empty,
              concurrencyControl,
              now::get,
              BackupMetadataSyncer.STALLED_WRITE_THRESHOLD,
              BackupMetadataSyncer.OUTAGE_WARN_INTERVAL);
    }

    @Test
    void shouldReportAStalledWriteAsBehindAndWarnOnceUntilItCompletes() throws IOException {
      try (final var logs = LogCapturer.capturing(BackupMetadataSyncer.class, Level.WARN)) {
        // given - a write the store neither completes nor fails
        store(warnedSyncer, state(1), List.of());
        now.set(Instant.EPOCH.plus(BackupMetadataSyncer.STALLED_WRITE_THRESHOLD));

        // when - its stall check fires
        stallChecks.removeFirst().run();

        // then - nothing failed, but the stored metadata is behind
        assertThat(behind(WARNED_PARTITION)).isOne();
        assertThat(warnings(logs)).singleElement(STRING).contains("has not completed after PT1M");

        // when - the write finally completes
        succeed(writes.getFirst());

        // then
        assertThat(behind(WARNED_PARTITION)).isZero();
        assertThat(warnings(logs)).hasSize(1);
        assertThat(checkpointIds(storedContent)).containsExactly(1L);
      }
    }

    @Test
    void shouldIgnoreTheStallCheckOfAWriteThatCompleted() {
      try (final var logs = LogCapturer.capturing(BackupMetadataSyncer.class, Level.WARN)) {
        // given - a write completes right when its stall check fires
        store(warnedSyncer, state(1), List.of());
        final var firedCheck = stallChecks.getFirst();
        succeed(writes.getFirst());

        // when
        firedCheck.run();

        // then - the completed write cancelled its check, and the fired one does nothing
        assertThat(stallChecks).isEmpty();
        assertThat(behind(WARNED_PARTITION)).isZero();
        assertThat(warnings(logs)).isEmpty();
      }
    }

    @Test
    void shouldWarnAgainWhileAnOutageLastsAndStartOverAfterRecovering() {
      try (final var logs = LogCapturer.capturing(BackupMetadataSyncer.class, Level.WARN)) {
        // given - an outage starts
        store(warnedSyncer, state(1), List.of());
        fail(writes.getFirst());

        // when - retries keep failing within the warning interval
        now.set(Instant.EPOCH.plus(BackupMetadataSyncer.OUTAGE_WARN_INTERVAL.minusMillis(1)));
        concurrencyControl.runAll();
        fail(writes.get(1));

        // then - only the start of the outage was logged as a warning
        assertThat(warnings(logs)).hasSize(1);

        // when - a retry fails once the interval elapsed
        now.set(Instant.EPOCH.plus(BackupMetadataSyncer.OUTAGE_WARN_INTERVAL));
        concurrencyControl.runAll();
        fail(writes.get(2));

        // then
        assertThat(warnings(logs))
            .hasSize(2)
            .last(STRING)
            .contains("Still failing", "after PT10M (3 consecutive failures)");

        // when - the store recovers, and a later outage lasts shorter than the interval
        concurrencyControl.runAll();
        succeed(writes.get(3));
        final var laterOutage = Instant.EPOCH.plus(Duration.ofHours(1));
        now.set(laterOutage);
        store(warnedSyncer, state(1, 2), List.of());
        fail(writes.get(4));
        now.set(laterOutage.plus(BackupMetadataSyncer.OUTAGE_WARN_INTERVAL.minusMillis(1)));
        concurrencyControl.runAll();
        fail(writes.get(5));

        // then - the later outage warns on its start, timed from it rather than the first outage
        assertThat(warnings(logs)).hasSize(3).last(STRING).startsWith("Failed to write");
      }
    }

    @Test
    void shouldLeaveStoredMetadataBehindAndReportItWhenAWriteFails() {
      // given
      store(syncer, state(1), List.of());
      succeed(writes.getFirst());
      final var previouslyStored = storedContent;

      // when
      final var stored = store(syncer, state(2), List.of());
      fail(writes.get(1));

      // then
      assertThat(stored).isCompletedExceptionally();
      assertThat(storedContent).isSameAs(previouslyStored);
      assertThat(behind()).isOne();
    }

    @Test
    void shouldRetryAFailedWriteUntilItSucceeds() throws IOException {
      // given
      store(syncer, state(1), List.of());
      fail(writes.getFirst());

      // when
      concurrencyControl.runAll();
      fail(writes.get(1));
      concurrencyControl.runAll();
      succeed(writes.get(2));

      // then
      for (final var write : writes) {
        assertThat(checkpointIds(write.content())).containsExactly(1L);
      }
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertJitteredRetryDelays(500, 1000);
      assertThat(behind()).isZero();
      assertThat(concurrencyControl.scheduledTasks()).isZero();
    }

    @Test
    void shouldFailTheCallerOfAFailedWriteWhileRetryingInTheBackground() throws IOException {
      // given
      final var stored = store(syncer, state(1), List.of());

      // when
      fail(writes.getFirst());

      // then - the caller learns about the failure without waiting for the retry
      assertThat(stored).isCompletedExceptionally();
      assertThat(concurrencyControl.scheduledTasks()).isOne();

      // when
      concurrencyControl.runAll();
      succeed(writes.get(1));

      // then
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldCoalesceUpdatesWhileAWriteIsInFlight() throws IOException {
      // given
      final var first = store(syncer, state(1), List.of());

      // when
      final var second = store(syncer, state(1, 2), List.of());
      final var third = store(syncer, state(1, 2, 3), List.of());

      // then - one write at a time; the newest state replaces the one that never started
      assertThat(writes).hasSize(1);
      succeed(writes.getFirst());
      assertThat(first).isCompleted();
      assertThat(writes).hasSize(2);
      assertThat(checkpointIds(writes.get(1).content())).containsExactly(1L, 2L, 3L);
      assertThat(second).isNotDone();

      // when
      succeed(writes.get(1));

      // then
      assertThat(second).isCompleted();
      assertThat(third).isCompleted();
      assertThat(writes).hasSize(2);
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L, 3L);
    }

    @Test
    void shouldNotResetTheBackoffWhenUpdatesArriveWhileBackingOff() throws IOException {
      // given
      store(syncer, state(1), List.of());
      fail(writes.getFirst());

      // when - an update arrives while backing off
      final var second = store(syncer, state(1, 2), List.of());

      // then - it waits for the scheduled retry instead of writing or rescheduling
      assertThat(writes).hasSize(1);
      assertJitteredRetryDelays(500);

      // when - the retry writes the newest state and fails again, and another update arrives
      concurrencyControl.runAll();
      assertThat(checkpointIds(writes.get(1).content())).containsExactly(1L, 2L);
      fail(writes.get(1));
      final var third = store(syncer, state(1, 2, 3), List.of());

      // then
      assertThat(second).isCompletedExceptionally();
      assertJitteredRetryDelays(500, 1000);

      // when
      concurrencyControl.runAll();
      succeed(writes.get(2));

      // then
      assertThat(third).isCompleted();
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L, 3L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldRetryWithTheSnapshotRecordedWhileBackingOff() throws IOException {
      // given
      final var stored = store(syncer, state(1), List.of());
      fail(writes.getFirst());

      // when - a marker is only recorded while the failed write backs off
      syncer.record(new BackupMetadataSnapshot(++revision, state(1, 2), List.of()));
      concurrencyControl.runAll();
      succeed(writes.get(1));

      // then - the retry writes the recorded marker before reporting the metadata caught up
      assertThat(stored).isCompletedExceptionally();
      assertThat(checkpointIds(writes.get(1).content())).containsExactly(1L, 2L);
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldCatchUpWithASnapshotRecordedDuringTheRetryWrite() throws IOException {
      // given - the retry of a failed write is in flight
      store(syncer, state(1), List.of());
      fail(writes.getFirst());
      concurrencyControl.runAll();

      // when - a marker is only recorded while the retry writes
      syncer.record(new BackupMetadataSnapshot(++revision, state(1, 2), List.of()));
      succeed(writes.get(1));

      // then - the stored metadata is still behind, so the marker is written next
      assertThat(checkpointIds(writes.get(1).content())).containsExactly(1L);
      assertThat(writes).hasSize(3);
      assertThat(behind()).isOne();

      // when
      succeed(writes.get(2));

      // then
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L);
      assertThat(behind()).isZero();
      assertThat(writes).hasSize(3);
    }

    @Test
    void shouldOnlyRecordASnapshotRecordedDuringAWriteThatSucceeds() throws IOException {
      // given
      store(syncer, state(1), List.of());

      // when - a marker is only recorded while the write is in flight, which succeeds
      syncer.record(new BackupMetadataSnapshot(++revision, state(1, 2), List.of()));
      succeed(writes.getFirst());

      // then - nothing failed, so the marker waits for the next store
      assertThat(writes).hasSize(1);
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldRetryAWriteThatThrowsImmediately() {
      // given
      doThrow(new IllegalStateException("store closed"))
          .doReturn(CompletableFuture.completedFuture(null))
          .when(store)
          .storeBackupMetadata(eq(1), any());

      // when
      final var stored = store(syncer, state(1), List.of());

      // then
      assertThat(stored).isCompletedExceptionally();
      assertThat(behind()).isOne();

      // when
      concurrencyControl.runAll();

      // then
      assertThat(behind()).isZero();
    }

    @Test
    void shouldStopRetryingAndFailWaitingCallersOnClose() {
      // given
      store(syncer, state(1), List.of());
      fail(writes.getFirst());
      final var waiting = store(syncer, state(1, 2), List.of());

      // when
      syncer.close();

      // then
      assertThat(waiting)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class)
          .withMessageContaining("BackupMetadataSyncer is closed");
      assertThat(concurrencyControl.scheduledTasks()).isZero();
      concurrencyControl.runAll();
      assertThat(writes).hasSize(1);
    }

    @Test
    void shouldFailTheCallersOfAnInFlightWriteOnClose() {
      // given
      final var inFlight = store(syncer, state(1), List.of());

      // when
      syncer.close();
      succeed(writes.getFirst());

      // then
      assertThat(inFlight).isCompletedExceptionally();
      assertThat(store(syncer, state(1, 2), List.of())).isCompletedExceptionally();
      assertThat(writes).hasSize(1);
    }

    @Test
    void shouldWriteTheNewestSnapshotInsteadOfAnOlderOneArrivingLater() throws IOException {
      // given - a manual sync wrote revision 2 before the post-commit write of revision 1 arrived
      final var newer = syncer.store(new BackupMetadataSnapshot(2, state(1, 2), List.of()));
      succeed(writes.getFirst());

      // when
      final var older = syncer.store(new BackupMetadataSnapshot(1, state(1), List.of()));
      succeed(writes.get(1));

      // then
      assertThat(newer).isCompleted();
      assertThat(older).isCompletedWithValueMatching(written -> written.revision() == 2);
      assertThat(writes)
          .extracting(write -> checkpointIds(write.content()))
          .containsOnly(List.of(1L, 2L));
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L);
    }

    @Test
    void shouldWriteBackgroundStoresOnlyAfterAStalledWriteCompletes() throws IOException {
      // given - a write that stalls
      syncer.storeInBackground(new BackupMetadataSnapshot(++revision, state(1), List.of()));

      // when - many markers are stored in the background while it stalls
      for (long checkpointId = 2; checkpointId <= 1_000; checkpointId++) {
        syncer.storeInBackground(
            new BackupMetadataSnapshot(
                ++revision, state(LongStream.rangeClosed(1, checkpointId).toArray()), List.of()));
      }

      // then - nothing overtakes the stalled write
      assertThat(writes).hasSize(1);

      // when - the stalled write finally lands
      succeed(writes.getFirst());

      // then - one more write replaces it with the newest marker, so it cannot be overwritten
      assertThat(writes).hasSize(2);
      succeed(writes.get(1));
      assertThat(checkpointIds(storedContent)).hasSize(1_000).endsWith(1_000L);
      assertThat(writes).hasSize(2);
      assertThat(concurrencyControl.scheduledTasks()).isZero();
    }

    @Test
    void shouldRetryAFailedBackgroundStoreUntilItSucceeds() throws IOException {
      // given
      syncer.storeInBackground(new BackupMetadataSnapshot(++revision, state(1), List.of()));

      // when
      fail(writes.getFirst());

      // then
      assertThat(behind()).isOne();

      // when
      concurrencyControl.runAll();
      succeed(writes.get(1));

      // then
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldRewriteTheLatestRecordedSnapshot() throws IOException {
      // given
      syncer.record(new BackupMetadataSnapshot(1, state(1), List.of()));
      syncer.record(new BackupMetadataSnapshot(3, state(1, 2, 3), List.of()));
      syncer.record(new BackupMetadataSnapshot(2, state(1, 2), List.of()));

      // when
      final var synced = syncer.storeLatest();
      succeed(writes.getFirst());

      // then
      assertThat(synced).isCompletedWithValueMatching(written -> written.revision() == 3);
      assertThat(writes).hasSize(1);
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L, 3L);
    }

    @Test
    void shouldWriteAtOnceWhenSyncedManuallyWhileBackingOff() throws IOException {
      // given
      store(syncer, state(1), List.of());
      fail(writes.getFirst());

      // when
      final var synced = syncer.storeLatest();

      // then - the manual sync does not wait for the scheduled retry
      assertThat(writes).hasSize(2);
      assertThat(concurrencyControl.scheduledTasks()).isZero();

      // when - its write fails, too
      fail(writes.get(1));

      // then - the backoff continues where it was
      assertThat(synced).isCompletedExceptionally();
      assertJitteredRetryDelays(500, 1000);

      // when
      final var retried = syncer.storeLatest();
      succeed(writes.get(2));

      // then
      assertThat(retried).isCompleted();
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
      assertThat(concurrencyControl.scheduledTasks()).isZero();
    }

    @Test
    void shouldIgnoreARetryTimerThatFiredBeforeAManualSyncCancelledIt() throws IOException {
      // given - a failed write backs off, and its retry timer fires right when a manual sync
      // cancels it, so the timer's callback is already queued
      store(syncer, state(1), List.of());
      fail(writes.getFirst());
      final var firedRetry = retryCallbacks.getFirst();
      final var synced = syncer.storeLatest();
      final var queued = store(syncer, state(1, 2), List.of());

      // when - the queued callback runs while the manual sync writes
      firedRetry.run();

      // then - it does not start a second write next to the manual sync's
      assertThat(writes).hasSize(2);

      // when
      succeed(writes.get(1));
      succeed(writes.get(2));

      // then
      assertThat(synced).isCompleted();
      assertThat(queued).isCompleted();
      assertThat(writes).hasSize(3);
      assertThat(checkpointIds(storedContent)).containsExactly(1L, 2L);
    }

    @Test
    void shouldKeepBackingOffWhenACancelledRetryTimerFiresAfterTheNextFailure() {
      // given - a manual sync cancels a retry timer that already fired, and its write fails, too
      store(syncer, state(1), List.of());
      fail(writes.getFirst());
      final var firedRetry = retryCallbacks.getFirst();
      syncer.storeLatest();
      fail(writes.get(1));

      // when - the queued callback of the cancelled timer runs
      firedRetry.run();

      // then - the write waits for the timer of the new backoff
      assertThat(writes).hasSize(2);
      assertJitteredRetryDelays(500, 1000);

      // when
      concurrencyControl.runAll();

      // then
      assertThat(writes).hasSize(3);
    }

    @Test
    void shouldWriteAManualSyncAtOnceWhenTheRetryItWaitedForFails() throws IOException {
      // given - a background retry of a failed write is in flight
      syncer.storeInBackground(new BackupMetadataSnapshot(++revision, state(1), List.of()));
      fail(writes.getFirst());
      concurrencyControl.runAll();
      assertThat(writes).hasSize(2);

      // when - a manual sync waits behind the retry, which fails
      final var synced = syncer.storeLatest();
      fail(writes.get(1));

      // then - the manual sync is written at once instead of after the backoff
      assertThat(writes).hasSize(3);
      assertThat(concurrencyControl.scheduledTasks()).isZero();
      assertThat(synced).isNotDone();

      // when
      succeed(writes.get(2));

      // then
      assertThat(synced).isCompleted();
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldBackOffAfterAFailedWriteWithOnlyBackgroundStoresQueued() {
      // given - a background store waits behind a write
      syncer.storeInBackground(new BackupMetadataSnapshot(++revision, state(1), List.of()));
      syncer.storeInBackground(new BackupMetadataSnapshot(++revision, state(1, 2), List.of()));

      // when
      fail(writes.getFirst());

      // then - nobody waits for it, so it is retried after the backoff
      assertThat(writes).hasSize(1);
      assertJitteredRetryDelays(500);
    }

    @Test
    void shouldFailToRewriteTheLatestSnapshotBeforeAnyWasRecorded() {
      // when
      final var synced = syncer.storeLatest();

      // then
      assertThat(synced)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .withMessageContaining("the stream processor has not recorded any yet");
      assertThat(writes).isEmpty();
    }

    @Test
    void shouldRetryWhenReadingTheHistoryToSerializeFails() throws IOException {
      // given - reading the history fails once
      final var historyReads = new AtomicInteger();
      final var historyFailingOnce =
          new BackupMetadataSyncer(
              1,
              store,
              registry,
              () -> {
                if (historyReads.incrementAndGet() == 1) {
                  throw new IllegalStateException("history unavailable");
                }
                return Optional.empty();
              },
              concurrencyControl);

      // when
      final var stored =
          historyFailingOnce.store(new BackupMetadataSnapshot(++revision, state(1), List.of()));

      // then - the caller fails at once, and the snapshot is retried after the backoff
      assertThat(stored)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .withMessageContaining("history unavailable");
      assertThat(writes).isEmpty();
      assertThat(failedSyncs()).isOne();
      assertThat(behind()).isOne();
      assertJitteredRetryDelays(500);

      // when
      concurrencyControl.runAll();
      succeed(writes.getFirst());

      // then
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    @Test
    void shouldRetryWithANewerSnapshotWhenSerializingTheLatestFails() throws IOException {
      // given - a snapshot whose checkpoints cannot be read
      final var unreadable = mock(BackupMetadataSnapshot.class);
      when(unreadable.revision()).thenReturn(++revision);
      when(unreadable.checkpoints()).thenThrow(new IllegalStateException("unreadable"));
      final var failed = syncer.store(unreadable);

      // when - a newer snapshot arrives during the backoff
      final var stored = syncer.store(new BackupMetadataSnapshot(++revision, state(1), List.of()));
      concurrencyControl.runAll();
      succeed(writes.getFirst());

      // then
      assertThat(failed).isCompletedExceptionally();
      assertThat(failedSyncs()).isOne();
      assertThat(stored).isCompleted();
      assertThat(writes).hasSize(1);
      assertThat(checkpointIds(storedContent)).containsExactly(1L);
      assertThat(behind()).isZero();
    }

    private void assertJitteredRetryDelays(final long... nominalMillis) {
      assertThat(retryDelays).hasSize(nominalMillis.length);
      final long max = BackupMetadataSyncer.MAX_RETRY_DELAY.toMillis();
      for (int i = 0; i < nominalMillis.length; i++) {
        final long base = nominalMillis[i];
        final long jitter = base / 5;
        assertThat(retryDelays.get(i)).isBetween(base - jitter, Math.min(base + jitter, max));
      }
    }

    private double failedSyncs() {
      return registry
          .get(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_TOTAL.getName())
          .tag("result", "failed")
          .tag("partition", "1")
          .counter()
          .count();
    }

    private void succeed(final Write write) {
      storedContent = write.content();
      write.result().complete(null);
    }

    private static void fail(final Write write) {
      write.result().completeExceptionally(new IOException("store unavailable"));
    }

    private double behind() {
      return behind(1);
    }

    private double behind(final int partitionId) {
      return registry
          .get(BackupMetadataSyncerMetricsDoc.METADATA_SYNC_BEHIND.getName())
          .tag("partition", String.valueOf(partitionId))
          .gauge()
          .value();
    }

    /** The warnings logged for {@link #WARNED_PARTITION}, in order. */
    private static List<String> warnings(final LogCapturer logs) {
      return logs.messagesAt(Level.WARN).stream()
          .filter(message -> message.contains("partition " + WARNED_PARTITION))
          .toList();
    }

    private static List<Checkpoint> state(final long... checkpointIds) {
      return LongStream.of(checkpointIds)
          .mapToObj(id -> new Checkpoint(CheckpointType.MARKER, id, id * 10, id * 1000, -1L))
          .toList();
    }

    private static List<Long> checkpointIds(final byte @Nullable [] content) throws IOException {
      return BackupMetadataSyncer.MAPPER
          .readValue(content, BackupMetadata.class)
          .checkpoints()
          .stream()
          .map(BackupMetadata.CheckpointEntry::checkpointId)
          .toList();
    }

    private record Write(byte[] content, CompletableFuture<Void> result) {}
  }

  /**
   * Queues the syncer's actor jobs until the test runs them, so the syncer can close before them,
   * like an actor that drops the jobs queued while it closes.
   */
  @Nested
  final class SubmissionTest {

    private final List<Runnable> actorJobs = new ArrayList<>();
    private final BackupStore store = mock(BackupStore.class);
    private final BackupMetadataSyncer syncer =
        newSyncer(
            store,
            new SimpleMeterRegistry(),
            new TestConcurrencyControl(true) {
              @Override
              public void run(final Runnable action) {
                actorJobs.add(action);
              }
            });

    @BeforeEach
    void setUp() {
      lenient()
          .when(store.storeBackupMetadata(eq(1), any()))
          .thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void shouldFailAStoreWhoseJobHasNotRunWhenClosing() {
      // given
      final var stored = syncer.store(new BackupMetadataSnapshot(1, List.of(), List.of()));

      // when - the closing actor drops the queued job
      syncer.close();
      actorJobs.clear();

      // then
      assertThat(stored)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .withMessageContaining("BackupMetadataSyncer is closed");
    }

    @Test
    void shouldFailASyncOfTheLatestSnapshotWhoseJobHasNotRunWhenClosing() {
      // given
      syncer.record(new BackupMetadataSnapshot(1, List.of(), List.of()));
      runActorJobs();
      final var synced = syncer.storeLatest();

      // when - the closing actor drops the queued job
      syncer.close();
      actorJobs.clear();

      // then
      assertThat(synced)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .withMessageContaining("BackupMetadataSyncer is closed");
    }

    @Test
    void shouldFailAStoreAfterClosingWithoutQueueingIt() {
      // given
      syncer.close();

      // when
      final var stored = syncer.store(new BackupMetadataSnapshot(1, List.of(), List.of()));
      final var synced = syncer.storeLatest();

      // then
      assertThat(stored).isCompletedExceptionally();
      assertThat(synced).isCompletedExceptionally();
      assertThat(actorJobs).isEmpty();
    }

    private void runActorJobs() {
      while (!actorJobs.isEmpty()) {
        actorJobs.removeFirst().run();
      }
    }
  }

  /** Runs the syncer on a real actor, which rejects calls it makes to itself. */
  @Nested
  final class OwningActorTest {

    @RegisterExtension
    final ControlledActorSchedulerExtension actorScheduler =
        new ControlledActorSchedulerExtension();

    private final BackupStore store = mock(BackupStore.class);

    @Test
    void shouldStoreWhenCalledOnTheOwningActor() {
      // given
      when(store.storeBackupMetadata(eq(1), any()))
          .thenReturn(CompletableFuture.completedFuture(null));
      final var owner = new Actor() {};
      actorScheduler.submitActor(owner);
      actorScheduler.workUntilDone();
      final var syncer = newSyncer(store, new SimpleMeterRegistry(), owner);
      final List<CompletableFuture<BackupMetadataSnapshot>> futures = new ArrayList<>();

      // when
      owner.run(
          () -> futures.add(syncer.store(new BackupMetadataSnapshot(1, List.of(), List.of()))));
      actorScheduler.workUntilDone();
      owner.run(() -> futures.add(syncer.storeLatest()));
      actorScheduler.workUntilDone();

      // then
      assertThat(futures)
          .hasSize(2)
          .allSatisfy(
              future ->
                  assertThat(future)
                      .isCompletedWithValueMatching(stored -> stored.revision() == 1));
    }
  }

  /** Runs the syncer's actor jobs only when the test drains them, like a separate actor thread. */
  @Nested
  final class SerializationTest {

    private final List<Runnable> actorJobs = new ArrayList<>();
    private final List<String> serializingThreads = new ArrayList<>();
    private final List<CompletableFuture<Void>> writes = new ArrayList<>();
    private final BackupStore store = mock(BackupStore.class);
    private final BackupMetadataSyncer syncer =
        new BackupMetadataSyncer(
            1,
            store,
            new SimpleMeterRegistry(),
            () -> {
              serializingThreads.add(Thread.currentThread().getName());
              return Optional.empty();
            },
            new TestConcurrencyControl(true) {
              @Override
              public void run(final Runnable action) {
                actorJobs.add(action);
              }
            });

    @BeforeEach
    void setUp() {
      lenient()
          .when(store.storeBackupMetadata(eq(1), any()))
          .thenAnswer(
              invocation -> {
                final var write = new CompletableFuture<Void>();
                writes.add(write);
                return write;
              });
    }

    @Test
    void shouldSerializeOnlyOnTheActorWhenAWriteStarts() throws Exception {
      // when - the stream processor hands over three snapshots
      syncer.store(new BackupMetadataSnapshot(1, List.of(), List.of()));
      syncer.store(new BackupMetadataSnapshot(2, List.of(), List.of()));
      syncer.store(new BackupMetadataSnapshot(3, List.of(), List.of()));

      // then - nothing is serialized on the calling thread
      assertThat(serializingThreads).isEmpty();

      // when - the actor runs the first job, which starts writing, then the others, which coalesce
      final var actor =
          Thread.ofPlatform().name("backup-actor").start(() -> drain(actorJobs.size()));
      actor.join();
      writes.getFirst().complete(null);
      final var completion = Thread.ofPlatform().name("backup-actor").start(this::drainAll);
      completion.join();

      // then - the first and the newest snapshot are serialized, each once and on the actor
      assertThat(serializingThreads).containsExactly("backup-actor", "backup-actor");
      assertThat(writes).hasSize(2);
    }

    private void drain(final int jobs) {
      final var pending = new ArrayList<>(actorJobs.subList(0, jobs));
      actorJobs.subList(0, jobs).clear();
      pending.forEach(Runnable::run);
    }

    private void drainAll() {
      while (!actorJobs.isEmpty()) {
        drain(actorJobs.size());
      }
    }
  }
}

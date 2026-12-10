/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.UploadGapException;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LogUploadPartitionTransitionStepTest {

  private ActorScheduler scheduler;
  private BackupCompressor compressor;
  private TestPartitionTransitionContext context;
  private LogUploadPartitionTransitionStep step;

  @BeforeEach
  void setUp(@TempDir final Path partitionDir) {
    scheduler = ActorScheduler.newActorScheduler().build();
    scheduler.start();
    compressor =
        BackupCompressor.create(
            BackupCompressionBudget.withConcurrency(1), () -> null, 1, "test-step-compress-");

    final var raftPartition = mock(RaftPartition.class);
    final var raftServer = mock(RaftPartitionServer.class);
    final var raftReader = mock(RaftLogReader.class);
    when(raftPartition.dataDirectory()).thenReturn(partitionDir.toFile());
    when(raftPartition.getServer()).thenReturn(raftServer);
    when(raftServer.openReader()).thenReturn(raftReader);
    when(raftReader.reset()).thenReturn(1L);
    when(raftReader.hasNext()).thenReturn(false);

    context = new TestPartitionTransitionContext();
    context.setBrokerCfg(new BrokerCfg());
    context.setActorSchedulingService(scheduler);
    context.setConcurrencyControl(new TestConcurrencyControl());
    context.setRaftPartition(raftPartition);
    context.setUploadProgress(UploadProgress.empty());
    context.setBackupCompressor(compressor);
    context.setPartitionTransitionMeterRegistry(new SimpleMeterRegistry());

    step = new LogUploadPartitionTransitionStep(BackupReadRateLimiter.unlimited());
  }

  @AfterEach
  void tearDown() throws Exception {
    if (context.getLogUploadService() != null) {
      context.getLogUploadService().closeAsync().join(5, TimeUnit.SECONDS);
    }
    compressor.close();
    scheduler.stop().get(10, TimeUnit.SECONDS);
  }

  @Test
  void shouldSkipWhenLogUploadIntervalIsDisabled() {
    // given - logUploadInterval is null by default
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore()).thenReturn(mock(ObjectStore.class));
    context.setBackupStore(backupStore);

    // when
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then
    assertThat(context.getLogUploadService()).isNull();
  }

  @Test
  void shouldSkipWhenRoleIsNotLeader() {
    // given
    final var backupStore = mock(BackupStore.class);
    when(backupStore.objectStore()).thenReturn(mock(ObjectStore.class));
    context.setBackupStore(backupStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));

    // when
    step.transitionTo(context, 1L, Role.FOLLOWER).join();

    // then
    assertThat(context.getLogUploadService()).isNull();
  }

  @Test
  void shouldInstallOnLeaderCleanStaleScratchAndCloseOnStepDown() throws Exception {
    // given
    final var backupStore = mock(BackupStore.class);
    final var rawObjectStore = mock(ObjectStore.class);
    when(backupStore.objectStore()).thenReturn(rawObjectStore);
    when(backupStore.objectStore(any()))
        .thenAnswer(call -> call.<ObjectStoreLayer>getArgument(0).wrap(rawObjectStore));
    final var scopedStore =
        new PartitionScopedBackupStore(backupStore, new PartitionBackupCoordinator());
    context.setBackupStore(scopedStore);
    context.getBrokerCfg().getData().getBackup().setLogUploadInterval(Duration.ofSeconds(10));
    final Path scratchDir =
        context
            .getRaftPartition()
            .dataDirectory()
            .toPath()
            .resolve(LogUploadPartitionTransitionStep.SCRATCH_DIR_NAME);
    Files.createDirectories(scratchDir);
    final Path stale =
        Files.createFile(
            scratchDir.resolve(
                LogUploader.STAGING_FILE_PREFIX + "stale" + LogUploader.STAGING_FILE_SUFFIX));
    final Path unrelated = Files.createFile(scratchDir.resolve("keep-me.txt"));

    // when - transition to LEADER
    step.transitionTo(context, 1L, Role.LEADER).join();

    // then - installs service, forwards objectStore, removes stale spill only
    assertThat(scopedStore.objectStore()).isSameAs(rawObjectStore);
    assertThat(context.getLogUploadService()).isNotNull();
    assertThat(stale).doesNotExist();
    assertThat(unrelated).exists();

    // when - step down to FOLLOWER
    step.onNewRaftRole(context, Role.FOLLOWER);
    step.prepareTransition(context, 2L, Role.FOLLOWER).join();

    // then - service closed and cleared
    assertThat(context.getLogUploadService()).isNull();

    // when / then - closed PartitionScopedBackupStore rejects objectStore() access
    scopedStore.closeAsync().join();
    assertThatThrownBy(scopedStore::objectStore).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldFailWithUploadGapWhenInitialBackupCheckpointWasCompacted(@TempDir final Path dir) {
    // given - journal compacted to index 50; position 100 is before retained entries (500+)
    final var records = List.of(stubRecord(50L, -1L), stubRecord(51L, 500L), stubRecord(52L, 510L));
    final long startIndex =
        LogUploadPartitionTransitionStep.resolveInitialStartIndex(
            100L, () -> new StubJournalReader(records));
    final var emptyStore = mock(ObjectStore.class);
    when(emptyStore.list(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(List.of());
    final var uploader =
        new LogUploader(
            1,
            emptyStore,
            () -> new StubJournalReader(records),
            FileUploadProgress.open(dir.resolve("progress")),
            ignored -> {},
            new DeterministicHistorySupplier("cluster-1", "default"),
            () -> startIndex,
            compressor,
            dir.resolve("scratch"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            LogUploader.Options.DEFAULT);

    // when / then
    assertThat(startIndex).isEqualTo(49L);
    assertThatThrownBy(() -> uploader.uploadUpTo(52L)).isInstanceOf(UploadGapException.class);
  }

  @Test
  void shouldIgnoreCompactedInitialCheckpointWhenUploadProgressAlreadyAdvanced(
      @TempDir final Path dir) {
    // given - normal leader failover after UploadProgress already advanced to index 52
    final var records = List.of(stubRecord(50L, -1L), stubRecord(51L, 500L), stubRecord(52L, 510L));
    final long startIndex =
        LogUploadPartitionTransitionStep.resolveInitialStartIndex(
            100L, () -> new StubJournalReader(records));
    final var emptyStore = mock(ObjectStore.class);
    when(emptyStore.list(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(List.of());
    final var historyId =
        new DeterministicHistorySupplier("cluster-1", "default")
            .current()
            .orElseThrow()
            .historyId()
            .toString();
    final var alreadyAdvanced = FileUploadProgress.open(dir.resolve("progress-advanced"));
    alreadyAdvanced.advance(new UploadedPosition(historyId, 52L, OptionalLong.of(510L), true));
    final var failoverUploader =
        new LogUploader(
            1,
            emptyStore,
            () -> new StubJournalReader(records),
            alreadyAdvanced,
            ignored -> {},
            new DeterministicHistorySupplier("cluster-1", "default"),
            () -> startIndex,
            compressor,
            dir.resolve("scratch-failover"),
            new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system()),
            LogUploader.Options.DEFAULT);

    // when
    final var result = failoverUploader.uploadUpTo(52L);

    // then
    assertThat(result).isEqualTo(new LogUploader.UploadResult.UpToDate(52L));
  }

  @Test
  void shouldReturnRetainedCheckpointIndexWhenApplicationEntryCoversInitialBackupPosition() {
    // given
    final var records = List.of(stubRecord(10L, -1L), stubRecord(11L, 95L), stubRecord(12L, 120L));

    // when
    final long startIndex =
        LogUploadPartitionTransitionStep.resolveInitialStartIndex(
            100L, () -> new StubJournalReader(records));

    // then
    assertThat(startIndex).isEqualTo(11L);
  }

  private static JournalRecord stubRecord(final long index, final long asqn) {
    final var buf = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder
        .wrapAndApplyHeader(buf, 0, header)
        .term(1L)
        .type(asqn >= 0L ? EntryType.ApplicationEntry : EntryType.InitialEntry);
    int len = header.encodedLength() + raftEncoder.encodedLength();
    if (asqn >= 0L) {
      final var appEncoder = new ApplicationEntryEncoder();
      appEncoder.wrapAndApplyHeader(buf, len, header).lowestAsqn(asqn).highestAsqn(asqn);
      appEncoder.putApplicationData(new byte[0], 0, 0);
      len += header.encodedLength() + appEncoder.encodedLength();
    }
    final byte[] payload = new byte[len];
    buf.getBytes(0, payload);
    final DirectBuffer data = new UnsafeBuffer(payload);
    return new JournalRecord() {
      @Override
      public long index() {
        return index;
      }

      @Override
      public long asqn() {
        return asqn;
      }

      @Override
      public long checksum() {
        return 0L;
      }

      @Override
      public DirectBuffer data() {
        return data;
      }

      @Override
      public DirectBuffer serializedRecord() {
        return data;
      }

      @Override
      public int size() {
        return payload.length;
      }
    };
  }

  private static final class StubJournalReader implements JournalReader {
    private final List<JournalRecord> records;
    private int cursor;

    private StubJournalReader(final List<JournalRecord> records) {
      this.records = records;
    }

    @Override
    public long seek(final long index) {
      for (int i = 0; i < records.size(); i++) {
        if (records.get(i).index() >= index) {
          cursor = i;
          return records.get(i).index();
        }
      }
      cursor = records.size();
      return records.isEmpty() ? 1L : records.getLast().index() + 1L;
    }

    @Override
    public long seekToFirst() {
      cursor = 0;
      return records.isEmpty() ? 1L : records.getFirst().index();
    }

    @Override
    public long seekToLast() {
      cursor = Math.max(0, records.size() - 1);
      return records.isEmpty() ? 0L : records.getLast().index();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      int best = -1;
      for (int i = 0; i < records.size(); i++) {
        final long recAsqn = records.get(i).asqn();
        if (recAsqn >= 0L && recAsqn <= asqn) {
          best = i;
        }
      }
      cursor = best >= 0 ? best : 0;
      return records.isEmpty() ? 1L : records.get(cursor).index();
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return seekToAsqn(asqn);
    }

    @Override
    public long getNextIndex() {
      return cursor < records.size()
          ? records.get(cursor).index()
          : (records.isEmpty() ? 1L : records.getLast().index() + 1L);
    }

    @Override
    public long bytesUntilEnd() {
      return (records.size() - cursor) * 16L;
    }

    @Override
    public boolean hasNext() {
      return cursor < records.size();
    }

    @Override
    public JournalRecord next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return records.get(cursor++);
    }

    @Override
    public void close() {}
  }
}

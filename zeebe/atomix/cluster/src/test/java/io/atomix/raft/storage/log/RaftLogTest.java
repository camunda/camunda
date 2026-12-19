/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.storage.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.metrics.RaftLogMetrics;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.RaftLogFlusher.DirectFlusher;
import io.atomix.raft.storage.log.RaftLogFlusher.NoopFlusher;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.zeebe.journal.CheckedJournalException;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RaftLogTest {
  private static final long DEFAULT_APPLICATION_ENTRY_LENGTH = 2L;
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final InitialEntry initialEntry = new InitialEntry();
  private final ConfigurationEntry configurationEntry =
      new ConfigurationEntry(
          1234L,
          Set.of(
              new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, Instant.ofEpochSecond(1234))));
  private final ByteBuffer data =
      ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 123456);
  private final ApplicationEntry firstApplicationEntry = createApplicationEntry(1);
  private RaftLog raftlog;
  private JournalMetaStore metaStore;
  private RaftLogReader reader;

  @BeforeEach
  void setup(@TempDir final File directory) {
    metaStore = new InMemory();
    raftlog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory)
            .withName("test")
            .withMetaStore(metaStore)
            .build();
    reader = raftlog.openUncommittedReader();
  }

  @AfterEach
  void tearDown() {
    reader.close();
    raftlog.close();
  }

  @Test
  void shouldAppendInitialEntry() {
    // given
    final RaftLogEntry entry = new RaftLogEntry(1, initialEntry);
    // when
    final var appended = raftlog.append(entry);

    // then
    assertThat(reader.hasNext()).isTrue();
    final var entryRead = reader.next();
    assertThat(entryRead.term()).isEqualTo(1);
    assertThat(entryRead.entry()).isInstanceOf(InitialEntry.class);
    assertThat(appended).isEqualTo(entryRead);
  }

  @Test
  void shouldAppendConfigurationEntry() {
    // given
    final RaftLogEntry entry = new RaftLogEntry(1, configurationEntry);
    // when
    raftlog.append(entry);

    // then
    assertThat(reader.hasNext()).isTrue();
    final var entryRead = reader.next();
    assertThat(entryRead.term()).isEqualTo(1);
    assertThat(entryRead.entry()).isInstanceOf(ConfigurationEntry.class);
    final var configurationRead = (ConfigurationEntry) entryRead.entry();
    assertThat(configurationRead.newMembers())
        .containsExactlyInAnyOrderElementsOf(configurationEntry.newMembers());
    assertThat(configurationRead.timestamp()).isEqualTo(configurationEntry.timestamp());
  }

  @Test
  void shouldAppendApplicationEntry() {
    // given
    final RaftLogEntry entry = new RaftLogEntry(1, firstApplicationEntry);
    // when
    final var appended = raftlog.append(entry);

    // then
    assertThat(reader.hasNext()).isTrue();
    final var entryRead = reader.next();
    assertThat(entryRead.term()).isEqualTo(1);
    assertThat(entryRead.isApplicationEntry()).isTrue();
    assertThat(entryRead.getApplicationEntry().lowestPosition()).isEqualTo(1);
    assertThat(entryRead.getApplicationEntry().highestPosition()).isEqualTo(2);
    assertThat(((SerializedApplicationEntry) entryRead.getApplicationEntry()).data())
        .isEqualTo(new UnsafeBuffer(data));
    assertThat(appended).isEqualTo(entryRead);
  }

  @Test
  void shouldUpdateLastAppendedEntry() {
    // given
    final RaftLogEntry entry = new RaftLogEntry(1, firstApplicationEntry);
    // when
    final var appended = raftlog.append(entry);

    // then
    assertThat(raftlog.getLastEntry()).isEqualTo(appended);
  }

  @Test
  void shouldAppendReplicatableJournalRecord(@TempDir final File directory) {
    // given
    final RaftLogEntry entry = new RaftLogEntry(1, firstApplicationEntry);
    final var persistedRaftRecord = raftlog.append(entry).getReplicatableJournalRecord();
    final var raftlogFollower =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory)
            .withName("test-follower")
            .withMetaStore(new InMemory())
            .build();

    // when
    final var appended = raftlogFollower.append(persistedRaftRecord);

    // then
    assertThat(raftlogFollower.getLastEntry()).isEqualTo(appended);
    assertThat(appended.index()).isEqualTo(1);
    assertThat(appended.entry()).isEqualTo(firstApplicationEntry);
    assertThat(appended.getPersistedRaftRecord().asqn())
        .isEqualTo(firstApplicationEntry.lowestPosition());

    raftlogFollower.close();
  }

  @Test
  void shouldDeleteAfter() throws CheckedJournalException {
    // given
    raftlog.append(new RaftLogEntry(1, firstApplicationEntry));
    final var secondEntry =
        raftlog.append(new RaftLogEntry(1, createApplicationEntryAfter(firstApplicationEntry)));
    raftlog.append(
        new RaftLogEntry(1, createApplicationEntryAfter(secondEntry.getApplicationEntry())));

    // when
    raftlog.deleteAfter(secondEntry.index());

    // then
    assertThat(raftlog.getLastIndex()).isEqualTo(secondEntry.index());
    assertThat(raftlog.getLastEntry()).isEqualTo(secondEntry);
    assertThat(metaStore.loadLastFlushedIndex()).isEqualTo(secondEntry.index());
  }

  @Test
  void shouldNotDeleteCommittedEntries() {
    // given
    raftlog.append(new RaftLogEntry(1, firstApplicationEntry));
    final ApplicationEntry secondApplicationEntry =
        createApplicationEntryAfter(firstApplicationEntry);
    final var deleteIndex = raftlog.append(new RaftLogEntry(1, secondApplicationEntry)).index();
    final var commitIndex =
        raftlog
            .append(new RaftLogEntry(1, createApplicationEntryAfter(secondApplicationEntry)))
            .index();

    // when
    raftlog.setCommitIndex(commitIndex);

    // then
    assertThatThrownBy(() -> raftlog.deleteAfter(deleteIndex))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldCloseTheFlushContextWhenOpeningTheJournalFails(@TempDir final File directory) {
    // given
    final var context = mock(ThreadContext.class);
    final var storage =
        RaftStorage.builder(meterRegistry)
            .withDirectory(directory)
            .withFlusherFactory(factory -> new CoalescedFlusher(factory.createContext()))
            .withSegmentAllocator(
                (channel, fd, size) -> {
                  throw new JournalException.OutOfDiskSpace("no space");
                })
            .build();

    // when
    try (final var meta = storage.openMetaStore()) {
      assertThatThrownBy(() -> storage.openLog(meta, () -> context))
          .isInstanceOf(JournalException.OutOfDiskSpace.class);
    }

    // then
    verify(context).close();
  }

  @Test
  void shouldCloseTheOpenedLogWhenTheSnapshotDoesNotCoverItsPrefix(@TempDir final File directory) {
    // given - a nonempty log starting at 5 requires a snapshot, but none is available
    final var snapshots = mock(ReceivableSnapshotStore.class);
    final var cleanupFailure = new IllegalStateException("snapshot store stopped");
    when(snapshots.removeSnapshotListener(any())).thenThrow(cleanupFailure);
    final var builder =
        RaftStorage.builder(meterRegistry).withDirectory(directory).withSnapshotStore(snapshots);
    final var storage = builder.build();
    try (final var meta = storage.openMetaStore();
        final var log = storage.openLog(meta, null)) {
      log.reset(5);
      log.append(new RaftLogEntry(1, initialEntry));
    }
    final var worker = mock(ThreadContext.class);
    final var server = mock(ThreadContext.class);
    final var raft =
        RaftServer.builder(MemberId.from("1"))
            .withMeterRegistry(meterRegistry)
            .withMembershipService(mock(ClusterMembershipService.class))
            .withProtocol(mock(RaftServerProtocol.class))
            .withThreadContextFactory((factory, onFailure) -> server)
            .withStorage(
                builder.withFlusherFactory(ignored -> new CoalescedFlusher(worker)).build());

    // when
    assertThatThrownBy(raft::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("expected to find a snapshot")
        .hasSuppressedException(cleanupFailure);

    // then - no server was returned to own these resources
    verify(worker).close();
    verify(server).close();
    verify(snapshots, never()).close();
  }

  @Test
  void shouldForceTruncationEvenIfTheRetainedIndexIsDurable() throws FlushException {
    // given
    final var journal = mock(Journal.class);
    when(journal.getLastFlushedIndex()).thenReturn(2L);
    final var flusher = new CoalescedFlusher(mock(ThreadContext.class));
    final var log = new RaftLog(journal, flusher, new RaftLogMetrics(meterRegistry));

    // when
    log.deleteAfter(2);

    // then
    final var order = org.mockito.Mockito.inOrder(journal);
    order.verify(journal).deleteAfter(2);
    order.verify(journal).flush();
  }

  @Test
  void shouldNotifyFlusherOfTruncations() throws CheckedJournalException {
    // given
    final var journal = mock(Journal.class);
    final var flusher = mock(RaftLogFlusher.class);
    when(flusher.flush(journal, 2L)).thenReturn(CompletableFuture.completedFuture(null));
    final var log = new RaftLog(journal, flusher, new RaftLogMetrics(meterRegistry));

    // when
    log.deleteAfter(2);
    log.reset(5);

    // then
    verify(flusher).onLogTruncation(2);
    verify(flusher).onLogTruncation(4);
  }

  @Test
  void shouldReset() {
    // given
    raftlog.append(new RaftLogEntry(1, firstApplicationEntry));
    final IndexedRaftLogEntry secondEntry =
        raftlog.append(new RaftLogEntry(1, createApplicationEntryAfter(firstApplicationEntry)));
    raftlog.append(
        new RaftLogEntry(1, createApplicationEntryAfter(secondEntry.getApplicationEntry())));

    // when
    raftlog.reset(10);

    // then
    assertThat(raftlog.getLastIndex()).isEqualTo(9);
    assertThat(raftlog.getLastEntry()).isNull();
    assertThat(raftlog.getFirstIndex()).isEqualTo(10);
  }

  @Test
  void shouldReadLastEntryFromJournalAfterFailedReset(@TempDir final File directory) {
    // given - a reset that deletes the newest segments, then fails, leaving a prefix of the log
    final var journal =
        spy(
            SegmentedJournal.builder(meterRegistry)
                .withDirectory(directory)
                .withName("reset")
                .withMetaStore(new InMemory())
                .build());
    final var log = new RaftLog(journal, new DirectFlusher(), new RaftLogMetrics(meterRegistry));
    final var first = log.append(new RaftLogEntry(1, firstApplicationEntry));
    final var second =
        log.append(new RaftLogEntry(1, createApplicationEntryAfter(first.getApplicationEntry())));
    log.append(new RaftLogEntry(1, createApplicationEntryAfter(second.getApplicationEntry())));
    doAnswer(
            call -> {
              journal.deleteAfter(first.index());
              throw new JournalException("Injected: failed to delete a segment");
            })
        .when(journal)
        .reset(10);

    try {
      // when
      assertThatThrownBy(() -> log.reset(10)).isInstanceOf(JournalException.class);

      // then - the last entry is the one the journal still holds, which a new leader continues
      assertThat(log.getLastEntry().index()).isEqualTo(first.index());
    } finally {
      log.close();
    }
  }

  @Test
  void shouldSetCommitIndex() {
    // when
    raftlog.setCommitIndex(10);

    // then
    assertThat(raftlog.getCommitIndex()).isEqualTo(10);
  }

  private ApplicationEntry createApplicationEntryAfter(final ApplicationEntry applicationEntry) {
    return createApplicationEntry(applicationEntry.highestPosition() + 1);
  }

  private ApplicationEntry createApplicationEntry(final long lowestPosition) {
    // -1 on highest position as the lowestPosition is inclusive
    return new SerializedApplicationEntry(
        lowestPosition, lowestPosition + DEFAULT_APPLICATION_ENTRY_LENGTH - 1, data);
  }

  @Nested
  final class FlushTest {
    @Test
    void shouldUseFlusher() {
      // given
      final var journal = mock(Journal.class);
      final var flusher = mock(RaftLogFlusher.class);
      final var log = new RaftLog(journal, flusher, new RaftLogMetrics(meterRegistry));

      // when
      log.flush(3L);

      // then
      verify(flusher, times(1)).flush(journal, 3L);
    }

    @Test
    void shouldThrowWhenSyncFlushFails() throws CheckedJournalException {
      // given
      final var journal = mock(Journal.class);
      final var failure = new FlushException(new IOException("failed to sync"));
      doThrow(failure).when(journal).flush();
      final var log = new RaftLog(journal, new DirectFlusher(), new RaftLogMetrics(meterRegistry));

      // when - then
      assertThatThrownBy(() -> log.flushSync(3L)).isSameAs(failure);
    }

    @Test
    void shouldForceFlush() throws CheckedJournalException {
      final var journal = mock(Journal.class);
      final var flusher = mock(RaftLogFlusher.class);
      final var log = new RaftLog(journal, flusher, new RaftLogMetrics(meterRegistry));
      when(journal.getLastIndex()).thenReturn(3L);

      // when
      log.forceFlush();

      // then
      verify(journal, times(1)).flush();
    }

    @Test
    void shouldFlushDirectly() throws CheckedJournalException {
      // given
      final var journal = mock(Journal.class);
      final var log = new RaftLog(journal, new DirectFlusher(), new RaftLogMetrics(meterRegistry));
      when(journal.getLastIndex()).thenReturn(3L);

      // when
      log.flush(3L);

      // then
      verify(journal, times(1)).flush();
    }

    @Test
    void shouldDisableFlush() throws CheckedJournalException {
      // given
      final var journal = mock(Journal.class);
      final var flusher = spy(new NoopFlusher());
      final var log = new RaftLog(journal, flusher, new RaftLogMetrics(meterRegistry));

      // when
      log.flush(3L);

      // then
      verify(flusher, times(1)).flush(journal, 3L);
      verify(journal, never()).flush();
    }
  }
}

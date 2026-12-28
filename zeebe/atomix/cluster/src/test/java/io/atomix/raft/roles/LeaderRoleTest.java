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
package io.atomix.raft.roles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.answerVoid;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.raft.DeterministicSingleThreadContext;
import io.atomix.raft.RaftException;
import io.atomix.raft.RaftException.NoLeader;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.cluster.impl.RaftClusterContext;
import io.atomix.raft.impl.LogCompactor;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.metrics.RaftReplicationMetrics;
import io.atomix.raft.protocol.PersistedRaftRecord;
import io.atomix.raft.protocol.ReplicatableJournalRecord;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.RaftEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.zeebe.EntryValidator.ValidationResult;
import io.atomix.raft.zeebe.ZeebeLogAppender.AppendListener;
import io.atomix.raft.zeebe.util.TestAppender;
import io.atomix.utils.concurrent.SingleThreadContext;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

public class LeaderRoleTest {

  @AutoClose SingleThreadContext threadContext;
  private LeaderRole leaderRole;
  private RaftContext context;
  private RaftLog log;
  private LogCompactor logCompactor;
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  @BeforeEach
  public void setup() {
    context = Mockito.mock(RaftContext.class, RETURNS_DEEP_STUBS);
    logCompactor = mock(LogCompactor.class);

    // Avoid lazy deep stubbing of getCluster() on the Raft thread during concurrent appends.
    when(context.getCluster()).thenReturn(mock(RaftClusterContext.class));
    when(context.getName()).thenReturn("leader");
    when(context.getElectionTimeout()).thenReturn(Duration.ofMillis(100));
    when(context.getHeartbeatInterval()).thenReturn(Duration.ofMillis(100));
    when(context.getReplicationMetrics()).thenReturn(mock(RaftReplicationMetrics.class));
    when(context.getLogCompactor()).thenReturn(logCompactor);

    threadContext = new SingleThreadContext("leader");
    when(context.getThreadContext()).thenReturn(threadContext);

    log = mock(RaftLog.class);
    when(log.getLastIndex()).thenReturn(1L);
    when(log.append(any(RaftLogEntry.class)))
        .then(
            i -> {
              final RaftLogEntry raftEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftEntry.getApplicationEntry());
            });
    when(context.getLog()).thenReturn(log);

    final ReceivableSnapshotStore persistedSnapshotStore = mock(ReceivableSnapshotStore.class);
    when(persistedSnapshotStore.abortPendingSnapshots())
        .thenReturn(CompletableActorFuture.completed(null));
    when(context.getPersistedSnapshotStore()).thenReturn(persistedSnapshotStore);
    when(context.getEntryValidator()).thenReturn((a, b) -> ValidationResult.ok());
    when(context.getStorage())
        .thenReturn(RaftStorage.builder(meterRegistry).withMaxSegmentSize(1024).build());

    leaderRole = new LeaderRole(context);
    // since we mock RaftContext we should simulate leader close on transition
    doAnswer(answerVoid(ignored -> leaderRole.stop().join()))
        .when(context)
        .transition(Role.FOLLOWER);
    when(context.getMembershipService()).thenReturn(mock(ClusterMembershipService.class));
    when(context.getLeader())
        .thenReturn(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, Instant.now()));
  }

  @Test
  public void shouldAppendEntry() throws InterruptedException {
    // given
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(latch.getCount()).isZero();
  }

  @Test
  public void shouldRetryAppendEntryOnIOException() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class)))
        .thenThrow(new JournalException(new IOException()))
        .thenThrow(new JournalException(new IOException()))
        .then(
            i -> {
              final RaftLogEntry raftLogEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftLogEntry.getApplicationEntry());
            });

    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(log, timeout(1000).atLeast(3)).append(any(RaftLogEntry.class));
  }

  @Test
  public void shouldStopRetryAppendEntryAfterMaxRetries() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class))).thenThrow(new JournalException(new IOException()));

    final AtomicReference<Throwable> caughtError = new AtomicReference<>();
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            caughtError.set(error);
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(log, timeout(1000).atLeast(5)).append(any(RaftLogEntry.class));
    verify(context, timeout(1000)).transition(Role.FOLLOWER);
    assertThat(caughtError.get()).isInstanceOf(IOException.class);
  }

  @Test
  public void shouldCompactOnOutOfDiskSpace() throws InterruptedException {
    // given - fail once with OOD then accept the next entry
    when(log.append(any(RaftLogEntry.class)))
        .thenThrow(new JournalException.OutOfDiskSpace("Boom file out"))
        .then(
            i -> {
              final RaftLogEntry raftLogEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftLogEntry.getApplicationEntry());
            });
    // make sure we report something was deleted, otherwise the leader would step down
    when(logCompactor.compactIgnoringReplicationThreshold())
        .thenReturn(CompletableFuture.completedFuture(true));

    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(logCompactor, times(1)).compactIgnoringReplicationThreshold();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldStopAppendEntryOnOutOfDisk(final boolean deferred) throws Exception {
    // given - fail once with OOD then accept the next entry
    when(log.append(any(RaftLogEntry.class)))
        .thenThrow(new JournalException.OutOfDiskSpace("Boom file out"))
        .then(
            i -> {
              final RaftLogEntry raftLogEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftLogEntry.getApplicationEntry());
            });
    // make sure we report nothing was deleted, otherwise the leader would retry
    final var reclaimed =
        deferred ? new CompletableFuture<Boolean>() : CompletableFuture.completedFuture(false);
    when(logCompactor.compactIgnoringReplicationThreshold()).thenReturn(reclaimed);

    final AtomicReference<Throwable> caughtError = new AtomicReference<>();
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            caughtError.set(error);
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);
    if (deferred) {
      CompletableFuture.runAsync(() -> reclaimed.complete(false), threadContext)
          .get(5, TimeUnit.SECONDS);
    }

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(caughtError.get()).isInstanceOf(JournalException.OutOfDiskSpace.class);
    verify(logCompactor, times(1)).compactIgnoringReplicationThreshold();
    verify(context, timeout(1000)).transition(Role.FOLLOWER);
    verify(log, timeout(1000)).append(any(RaftLogEntry.class));
  }

  @Test
  public void shouldTransitionToFollowerWhenAppendEntryException() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class))).thenThrow(new RuntimeException("expected"));

    final AtomicReference<Throwable> caughtError = new AtomicReference<>();
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var listener =
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            caughtError.set(error);
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(2, 3, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(log, timeout(1000)).append(any(RaftLogEntry.class));
    verify(context, timeout(1000)).transition(Role.FOLLOWER);

    assertThat(caughtError.get()).isInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldNotTimeOutACompletedFlushWhileItsCallbackIsQueued() {
    // given
    when(context.getThreadContext())
        .thenReturn(DeterministicSingleThreadContext.createContext(MemberId.from("0")));
    when(log.flushesAsynchronously()).thenReturn(true);
    final var flush = new CompletableFuture<Void>();
    when(log.flush(2L)).thenReturn(flush);
    when(context.getMaxQuorumResponseTimeout()).thenReturn(Duration.ofSeconds(5));
    final var appender = new LeaderAppender(leaderRole);
    appender.appendEntries(2);
    flush.complete(null);

    // when - the heartbeat was queued before the disk completion callback
    appender.stepDownIfStalled(System.currentTimeMillis() + 5001);

    // then
    verify(context, Mockito.never()).stepDownUntilFlushed(flush);
    appender.close();
  }

  @Test
  void shouldStepDownIfLocalPersistenceStallsEvenWithReachableVoters() {
    // given
    when(log.flushesAsynchronously()).thenReturn(true);
    final var flush = new CompletableFuture<Void>();
    when(log.flush(2L)).thenReturn(flush);
    when(context.getMaxQuorumResponseTimeout()).thenReturn(Duration.ofSeconds(5));
    when(context.getCluster().getReplicationTargets()).thenReturn(Set.of());
    final var appender = new LeaderAppender(leaderRole);
    final var pending = appender.appendEntries(2);

    // when - the heartbeat check runs after the quorum timeout, with the disk still blocked
    appender.stepDownIfStalled(System.currentTimeMillis() + 5001);

    // then
    verify(context).stepDownUntilFlushed(flush);
    appender.close();
    assertThat(pending).isCompletedExceptionally();
  }

  @Test
  public void shouldCallOnCommitErrorWhenSteppingDown() throws InterruptedException {
    // given
    final AtomicReference<Throwable> caughtError = new AtomicReference<>();
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);
    final var writeLatch = new CountDownLatch(1);
    // because RETURN_DEEP_STUBS is set on the context, it returns a default value
    // each of these methods must be stubbed
    when(context.getCommitIndex()).thenReturn(0L);
    when(context.getCluster().getReplicationTargets()).thenReturn(Set.of());
    final var listener =
        new AppendListener() {
          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            writeLatch.countDown();
          }

          @Override
          public void onCommitError(final long index, final Throwable error) {

            caughtError.set(error);
            latch.countDown();
          }
        };
    leaderRole.appendEntry(2, 3, data, listener);
    // wait before the event has been written before stopping
    assertThat(writeLatch.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    leaderRole.stop().join();

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(caughtError.get()).isInstanceOf(RaftException.class);
  }

  @Test
  public void shouldLogEntryIndexWhenReplicationFails() throws InterruptedException {
    // given
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger(LeaderRole.class);
    recorder.start();
    logger.addAppender(recorder);
    try {
      final var latch = new CountDownLatch(1);
      final var writeLatch = new CountDownLatch(1);
      when(context.getCommitIndex()).thenReturn(0L);
      when(context.getCluster().getReplicationTargets()).thenReturn(Set.of());
      final var listener =
          new AppendListener() {
            @Override
            public void onWrite(final IndexedRaftLogEntry indexed) {
              writeLatch.countDown();
            }

            @Override
            public void onCommitError(final long index, final Throwable error) {
              latch.countDown();
            }
          };
      leaderRole.appendEntry(2, 3, ByteBuffer.allocate(Integer.BYTES).putInt(0, 1), listener);
      assertThat(writeLatch.await(10, TimeUnit.SECONDS)).isTrue();

      // when
      leaderRole.stop().join();

      // then
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
      Awaitility.await()
          .untilAsserted(
              () ->
                  assertThat(recorder.getAppendedEvents())
                      .filteredOn(e -> e.getLevel() == Level.WARN)
                      .extracting(e -> e.getMessage().getFormattedMessage())
                      .contains("Failed to replicate entry: 1"));
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
  }

  @Test
  public void shouldNotAppendFollowingEntryOnException() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class))).thenThrow(new RuntimeException("expected"));

    final AtomicReference<Throwable> caughtError = new AtomicReference<>();
    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(1);

    // when
    leaderRole.appendEntry(0, 1, data, new AppendListener() {});
    leaderRole.appendEntry(
        2,
        3,
        data,
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            caughtError.set(error);
            latch.countDown();
          }
        });

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(context, timeout(1000)).transition(Role.FOLLOWER);
    verify(log, timeout(1000)).append(any(RaftLogEntry.class));

    assertThat(caughtError.get())
        .isInstanceOf(NoLeader.class)
        .hasMessage("LeaderRole is closed and cannot be used as appender");
  }

  @Test
  public void shouldRetryAppendEntriesInOrder() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class)))
        .thenThrow(new JournalException(new IOException()))
        .thenThrow(new JournalException(new IOException()))
        .then(
            i -> {
              final RaftLogEntry raftEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftEntry.getApplicationEntry());
            });

    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final List<ApplicationEntry> entries = new CopyOnWriteArrayList<>();
    final var latch = new CountDownLatch(2);
    final var listener =
        new AppendListener() {
          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            entries.add(indexed.getApplicationEntry());
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(0, 1, data, listener);
    leaderRole.appendEntry(1, 2, data, listener);

    // then
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    verify(log, timeout(1000).atLeast(3)).append(any(RaftLogEntry.class));

    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).highestPosition()).isOne();
    assertThat(entries.get(1).highestPosition()).isEqualTo(2);
  }

  @Test
  public void shouldDetectInconsistencyWithLastEntry() throws InterruptedException {
    // given
    when(log.append(any(RaftLogEntry.class)))
        .then(
            i -> {
              final RaftLogEntry raftLogEntry = i.getArgument(0);
              return new TestIndexedRaftLogEntry(1, 1, raftLogEntry.getApplicationEntry());
            });

    final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).putInt(0, 1);
    final var latch = new CountDownLatch(2);
    when(context.getEntryValidator())
        .thenReturn(
            (lastEntry, entry) -> {
              if (lastEntry != null) {
                assertThat(lastEntry.highestPosition()).isEqualTo(7);
                assertThat(entry.lowestPosition()).isEqualTo(9);
                assertThat(entry.highestPosition()).isEqualTo(9);
                latch.countDown();
                return ValidationResult.failure("expected");
              }
              return ValidationResult.ok();
            });
    leaderRole = new LeaderRole(context);

    final var listener =
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            latch.countDown();
          }
        };

    // when
    leaderRole.appendEntry(6, 7, data, new TestAppender());
    leaderRole.appendEntry(9, 9, data, listener);

    // then
    assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    verify(leaderRole.raft, timeout(2000).atLeast(1)).transition(Role.FOLLOWER);
  }

  private record TestIndexedRaftLogEntry(long index, long term, RaftEntry entry)
      implements IndexedRaftLogEntry {

    @Override
    public boolean isApplicationEntry() {
      return true;
    }

    @Override
    public ApplicationEntry getApplicationEntry() {
      return (ApplicationEntry) entry;
    }

    @Override
    public PersistedRaftRecord getPersistedRaftRecord() {
      return null;
    }

    @Override
    public ReplicatableJournalRecord getReplicatableJournalRecord() {
      return null;
    }

    @Override
    public int size() {
      return 0;
    }
  }
}

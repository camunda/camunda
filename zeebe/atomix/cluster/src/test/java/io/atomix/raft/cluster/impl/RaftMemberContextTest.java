/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftMemberContextTest {

  private @TempDir Path directory;
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private RaftLog raftLog;
  private long zeroFrom;
  private long zeroUntil;

  @Test
  void shouldStartWithZeroLogReplicationLag() {
    // given / then
    assertThat(newContext().getLogReplicationLag()).isZero();
  }

  @Test
  void shouldIncrementLogLagOnRecordAppend() {
    // given
    final var context = newContext();

    // when
    context.recordAppendedBytes(250);
    context.recordAppendedBytes(100);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(350);
  }

  @Test
  void shouldSubtractInFlightBatchBytesOnAcknowledgement() {
    // given
    final var context = newContext();
    context.recordAppendedBytes(500);
    final long appendWatermark = context.recordInFlightAppend(200);

    // when
    context.acknowledgeInFlightAppends(appendWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(300);
  }

  @Test
  void shouldNotSubtractTwiceWhenAcknowledgingSameWatermark() {
    // given
    final var context = newContext();
    context.recordAppendedBytes(500);
    final long appendWatermark = context.recordInFlightAppend(200);
    context.acknowledgeInFlightAppends(appendWatermark);

    // when
    context.acknowledgeInFlightAppends(appendWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(300);
  }

  @Test
  void shouldAcknowledgeTimedOutBatchWhenALaterBatchSucceeds() {
    // given
    final var context = newContext();
    context.recordAppendedBytes(350);
    final long batchAWatermark = context.recordInFlightAppend(200);
    final long batchBWatermark = context.recordInFlightAppend(150);

    // when
    context.acknowledgeInFlightAppends(batchBWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isZero();

    // when
    context.acknowledgeInFlightAppends(batchAWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isZero();
  }

  @Test
  void shouldRecalibrateLogLagFromReaderOnReset() {
    // given
    final var reader = mock(RaftLogReader.class);
    when(reader.hasNext()).thenReturn(false);
    when(reader.seek(anyLong())).thenAnswer(invocation -> invocation.getArgument(0));
    when(reader.bytesUntilEnd()).thenReturn(4321L);
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReader()).thenReturn(reader);

    final var context = newContext();
    context.openReplicationContext(log);
    context.recordAppendedBytes(99); // seed drift

    // when
    context.reset(100);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(4321L);
  }

  @Test
  void shouldIgnoreAppendCallbackFromBeforeReset() {
    // given
    final var reader = mock(RaftLogReader.class);
    when(reader.hasNext()).thenReturn(false);
    when(reader.seek(anyLong())).thenAnswer(invocation -> invocation.getArgument(0));
    when(reader.bytesUntilEnd()).thenReturn(500L);
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReader()).thenReturn(reader);

    final var context = newContext();
    context.openReplicationContext(log);
    context.recordAppendedBytes(200);
    final long appendWatermark = context.recordInFlightAppend(200);
    context.reset(100);

    // when
    context.acknowledgeInFlightAppends(appendWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(500L);
  }

  @Test
  void shouldBeginSnapshotInstallWithoutMovingReplicationReader() {
    // given
    final var replicationReader = mock(RaftLogReader.class);
    final var lagReader = mock(RaftLogReader.class);
    final var currentEntry = mock(IndexedRaftLogEntry.class);
    when(replicationReader.hasNext()).thenReturn(true);
    when(replicationReader.next()).thenReturn(currentEntry);
    when(lagReader.bytesUntilEnd()).thenReturn(42L);
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReader()).thenReturn(replicationReader, lagReader);
    final var snapshot = mock(PersistedSnapshot.class);
    when(snapshot.getIndex()).thenReturn(10L);
    when(snapshot.getTotalSizeInBytes()).thenReturn(1_000L);

    final var context = newContext();
    context.openReplicationContext(log);
    context.recordAppendedBytes(9_999);
    context.setNextSnapshotChunkId(ByteBuffer.allocate(1));
    final var replicationPosition = context.getCurrentEntry();

    // when
    context.beginSnapshotInstall(log, snapshot);

    // then
    assertThat(context.getNextSnapshotIndex()).isEqualTo(10L);
    assertThat(context.getNextSnapshotChunk()).isNull();
    assertThat(context.getSnapshotReplicationLag()).isEqualTo(1_000L);
    assertThat(context.getLogReplicationLag()).isEqualTo(42L);
    assertThat(context.getCurrentEntry()).isSameAs(replicationPosition);
    verify(lagReader).seek(11L);
    verify(lagReader).close();
    verify(replicationReader, never()).reset();
    verify(replicationReader, never()).seek(11L);
  }

  @Test
  void shouldIgnoreAppendAcknowledgementsFromBeforeSnapshotInstallBegins() {
    // given
    final var replicationReader = mock(RaftLogReader.class);
    final var lagReader = mock(RaftLogReader.class);
    when(lagReader.bytesUntilEnd()).thenReturn(42L);
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReader()).thenReturn(replicationReader, lagReader);
    final var snapshot = mock(PersistedSnapshot.class);
    when(snapshot.getIndex()).thenReturn(10L);
    when(snapshot.getTotalSizeInBytes()).thenReturn(1_000L);

    final var context = newContext();
    context.openReplicationContext(log);
    final long staleWatermark = context.recordInFlightAppend(20L);

    // when
    context.beginSnapshotInstall(log, snapshot);
    context.acknowledgeInFlightAppends(staleWatermark);

    // then
    assertThat(context.getLogReplicationLag()).isEqualTo(42L);
  }

  @Test
  void shouldReportCombinedLogAndSnapshotLag() {
    // given
    final var context = newContext();

    // when
    context.recordAppendedBytes(700);
    context.setSnapshotReplicationLag(300);

    // then
    assertThat(context.getReplicationLagBytes()).isEqualTo(1000);
  }

  @Test
  void shouldClearBothCountersOnResetState() {
    // given
    final var log = mock(RaftLog.class);
    final var context = newContext();
    context.recordAppendedBytes(1234);
    context.setSnapshotReplicationLag(5678);

    // when
    context.resetState(log);

    // then
    assertThat(context.getLogReplicationLag()).isZero();
    assertThat(context.getSnapshotReplicationLag()).isZero();
    assertThat(context.getReplicationLagBytes()).isZero();
  }

  @Test
  void shouldStartWithZeroSnapshotReplicationLag() {
    // given
    final var context = newContext();

    // then
    assertThat(context.getSnapshotReplicationLag()).isZero();
    assertThat(context.getReplicationLagBytes()).isZero();
  }

  @Test
  void shouldSetAndSubtractSnapshotReplicationLag() {
    // given
    final var context = newContext();

    // when
    context.setSnapshotReplicationLag(1000);
    context.subtractSnapshotReplicationLag(300);

    // then
    assertThat(context.getSnapshotReplicationLag()).isEqualTo(700);
    assertThat(context.getReplicationLagBytes()).isEqualTo(700);
  }

  @Test
  void shouldFloorSnapshotReplicationLagAtZero() {
    // given
    final var context = newContext();
    context.setSnapshotReplicationLag(100);

    // when
    context.subtractSnapshotReplicationLag(500);

    // then
    assertThat(context.getSnapshotReplicationLag()).isZero();
    assertThat(context.getReplicationLagBytes()).isZero();
  }

  @Test
  void shouldRememberInFlightChunkBytes() {
    // given
    final var context = newContext();

    // when
    context.setSnapshotChunkBytesInFlight(512);

    // then
    assertThat(context.getSnapshotChunkBytesInFlight()).isEqualTo(512);
  }

  @Test
  void shouldClearSnapshotReplicationStateOnResetState() {
    // given
    final var log = mock(RaftLog.class);
    final var context = newContext();
    context.setSnapshotReplicationLag(5678);
    context.setSnapshotChunkBytesInFlight(512);

    // when
    context.resetState(log);

    // then
    assertThat(context.getSnapshotReplicationLag()).isZero();
    assertThat(context.getSnapshotChunkBytesInFlight()).isZero();
    assertThat(context.getReplicationLagBytes()).isZero();
  }

  @Test
  void shouldAllowAppendsAfterStateResetWithInFlightAppends() {
    // given - an append in flight while the member state is reset, e.g. because the member's type
    // changed when a configuration promoting it was appended
    final var log = mock(RaftLog.class);
    final var context = newContext();
    context.startAppend();
    context.resetState(log);

    // when - the response to the pre-reset append arrives
    context.completeAppend();

    // then - the in-flight bookkeeping has not gone negative and the member can still receive
    // heartbeats and appends
    assertThat(context.canHeartbeat()).isTrue();
    assertThat(context.canAppend()).isTrue();
  }

  @Test
  void shouldCloseSnapshotChunkReaderOnClose() {
    // given
    final var context = newContext();
    final var snapshotChunkReader = mock(SnapshotChunkReader.class);
    context.setSnapshotChunkReader(snapshotChunkReader);

    // when
    context.close();

    // then
    verify(snapshotChunkReader).close();
  }

  @Test
  void shouldNotHaveAckedAppendBeforeFirstSuccess() {
    // given / then
    assertThat(newContext().hasAckedAppend()).isFalse();
  }

  @Test
  void shouldMarkAckedAppendOnSuccess() {
    // given
    final var context = newContext();

    // when
    context.appendSucceeded();

    // then
    assertThat(context.hasAckedAppend()).isTrue();
  }

  @Test
  void shouldClearAckedAppendOnFailure() {
    // given
    final var context = newContext();
    context.appendSucceeded();

    // when
    context.appendFailed();

    // then
    assertThat(context.hasAckedAppend()).isFalse();
  }

  @Test
  void shouldClearAckedAppendWhenReplicationContextReopens() {
    // given
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReader()).thenReturn(mock(RaftLogReader.class));
    final var context = newContext();
    context.appendSucceeded();

    // when
    context.openReplicationContext(log);

    // then
    assertThat(context.hasAckedAppend()).isFalse();
  }

  @AfterEach
  void tearDown() {
    if (raftLog != null) {
      raftLog.close();
    }
  }

  /**
   * Regression test for https://github.com/camunda/camunda/issues/69499: committed entries of a
   * leader's journal that read back as zeros, after the leader's own readers already passed them,
   * look like the end of the log to the replication reader of a passive member.
   */
  @Test
  void shouldFailWhenACommittedEntryIsMissingForAPassiveMember() throws IOException {
    // given - the member's reader is positioned before entries 4 to 6, which then read back as
    // zeros while all of it is committed; the leader's own readers will not read 4 to 6 again
    setupLogWithZeroedRange();
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4); // the passive member receives entries from index 4 on
    zeroRange();

    // when / then - the corruption is reported while the leader reads for the passive member,
    // and the member is never silently told it is up to date at the gap
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("committed entry at index 4");
  }

  /**
   * The reader of an active member does not fail: entries after its position may be legitimately
   * absent, for example because they were truncated after a leader change. Whether the leader
   * itself can detect a gap in its uncommitted log is a separate concern.
   */
  @Test
  void shouldNotFailWhenAMissingEntryIsNotCommittedForAnActiveMember() throws IOException {
    // given - the same zeroed range, but only up to index 3 is committed
    setupLogWithZeroedRange();
    raftLog.setCommitIndex(3);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);
    zeroRange();

    // when / then
    assertThat(context.hasNextEntry()).isFalse();
  }

  /**
   * Appends entries 1 to 3 and 7 to 9, and remembers where entries 4 to 6 land in the segment file,
   * so a test can {@link #zeroRange()} them afterwards by writing through the segment file while
   * the log keeps its mapping, as after a lost writeback.
   */
  private void setupLogWithZeroedRange() throws IOException {
    raftLog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory.toFile())
            .withName("test")
            .withMaxSegmentSize(8 * 1024)
            .withMetaStore(new InMemory())
            .build();
    final var data = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(7);
    appendEntries(data, 3);
    final var segment = onlySegment();
    zeroFrom = endOfData(segment);
    appendEntries(data, 3);
    zeroUntil = endOfData(segment);
    appendEntries(data, 3);
  }

  /** Zeroes entries 4 to 6, whose byte range {@link #setupLogWithZeroedRange()} remembered. */
  private void zeroRange() throws IOException {
    zero(onlySegment(), zeroFrom, zeroUntil);
  }

  private void appendEntries(final ByteBuffer data, final int count) {
    for (int i = 0; i < count; i++) {
      final long position = raftLog.getLastIndex() + 1;
      data.rewind();
      final var applicationEntry = new SerializedApplicationEntry(position, position, data);
      raftLog.append(new RaftLogEntry(1, applicationEntry));
    }
  }

  private Path onlySegment() throws IOException {
    try (final var files = Files.list(directory)) {
      final var segments = files.filter(file -> file.toString().endsWith(".log")).toList();
      assertThat(segments).hasSize(1);
      return segments.getFirst();
    }
  }

  private static long endOfData(final Path segment) throws IOException {
    final byte[] bytes = Files.readAllBytes(segment);
    int end = bytes.length;
    while (end > 0 && bytes[end - 1] == 0) {
      end--;
    }
    return end;
  }

  private static void zero(final Path segment, final long from, final long until)
      throws IOException {
    try (final var channel = FileChannel.open(segment, StandardOpenOption.WRITE)) {
      final var zeros = ByteBuffer.allocate(Math.toIntExact(until - from));
      while (zeros.hasRemaining()) {
        channel.write(zeros, from + zeros.position());
      }
    }
  }

  private RaftMemberContext newContext() {
    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    return new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
  }
}

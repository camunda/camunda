/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster.impl;

import static org.assertj.core.api.Assertions.assertThat;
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
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftMemberContextTest {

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

  @Test
  void shouldInitializePassiveMemberReplicationLagFromFullJournalTail(@TempDir final File dir) {
    // given - PASSIVE members replicate through RaftLogCommittedReader; reset() initializes lag
    // from bytesUntilEnd() while acknowledgements subtract bytes from the full tail.
    final var registry = new SimpleMeterRegistry();
    final var data = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(42);
    try (final var log =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("passive-lag")
            .withMetaStore(new InMemory())
            .build()) {
      for (int i = 1; i <= 10; i++) {
        log.append(new RaftLogEntry(1, new SerializedApplicationEntry(i, i, data.duplicate())));
      }
      log.setCommitIndex(4L);

      final long fullTailBytes;
      final long committedBytes;
      try (final var uncommitted = log.openUncommittedReader();
          final var committed = log.openCommittedReader()) {
        uncommitted.reset();
        fullTailBytes = uncommitted.bytesUntilEnd();
        committed.reset();
        committedBytes = committed.committedBytesUntilEnd();
      }
      assertThat(committedBytes).isGreaterThan(0L).isLessThan(fullTailBytes);

      final var passiveMember =
          new DefaultRaftMember(MemberId.from("2"), Type.PASSIVE, Instant.now());
      final var context = new RaftMemberContext(passiveMember, mock(RaftClusterContext.class), 1);
      context.openReplicationContext(log);

      // when - reset at index 1 initializes lag via committed reader's bytesUntilEnd()
      context.reset(1L);

      // then - lag reflects full journal tail (including uncommitted entries) so acknowledging all
      // committed entries leaves the uncommitted tail bytes rather than prematurely clamping to 0.
      assertThat(context.getLogReplicationLag()).isEqualTo(fullTailBytes);
      final long watermark = context.recordInFlightAppend(committedBytes);
      context.acknowledgeInFlightAppends(watermark);
      assertThat(context.getLogReplicationLag()).isEqualTo(fullTailBytes - committedBytes);
      context.close();
    } finally {
      registry.close();
    }
  }

  private RaftMemberContext newContext() {
    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    return new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
  }
}

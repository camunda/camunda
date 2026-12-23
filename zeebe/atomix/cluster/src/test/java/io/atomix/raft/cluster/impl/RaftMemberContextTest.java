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
import io.camunda.zeebe.journal.CheckedJournalException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class RaftMemberContextTest {

  private @TempDir Path directory;
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private RaftLog raftLog;
  private long zeroFrom;
  private long zeroUntil;

  @AfterEach
  void tearDown() {
    if (raftLog != null) {
      raftLog.close();
    }
  }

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
    when(log.openUncommittedReplicationReader()).thenReturn(reader);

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
    when(log.openUncommittedReplicationReader()).thenReturn(reader);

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
    when(log.openUncommittedReplicationReader()).thenReturn(replicationReader);
    when(log.openUncommittedReader()).thenReturn(lagReader);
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
    when(log.openUncommittedReplicationReader()).thenReturn(replicationReader);
    when(log.openUncommittedReader()).thenReturn(lagReader);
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
  void shouldCloseTheLogReaderWhenReplicationContextReopensOrCloses() {
    // given
    final var firstReader = mock(RaftLogReader.class);
    final var secondReader = mock(RaftLogReader.class);
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReplicationReader()).thenReturn(firstReader, secondReader);
    final var context = newContext();
    context.openReplicationContext(log);

    // when
    context.openReplicationContext(log);
    context.close();

    // then
    verify(firstReader).close();
    verify(secondReader).close();
  }

  @Test
  void shouldClearAckedAppendWhenReplicationContextReopens() {
    // given
    final var log = mock(RaftLog.class);
    when(log.openUncommittedReplicationReader()).thenReturn(mock(RaftLogReader.class));
    final var context = newContext();
    context.appendSucceeded();

    // when
    context.openReplicationContext(log);

    // then
    assertThat(context.hasAckedAppend()).isFalse();
  }

  @Test
  void shouldFailWhenACommittedEntryIsMissingForAPassiveMember() throws IOException {
    // given - committed entries 4 to 6 read back as zeros after the reader was positioned
    setupLog();
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4); // the passive member receives entries from index 4 on
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
  }

  @Test
  void shouldNotFailForAPassiveMemberBeforeTheMissingEntryIsCommitted() throws IOException {
    // given - the same zeroed range, but only up to index 3 is committed, which is as far as the
    // committed reader of a PASSIVE member reads
    setupLog();
    raftLog.setCommitIndex(3);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);
    zeroRange();

    // when / then
    assertThat(context.hasNextEntry()).isFalse();

    raftLog.setCommitIndex(4);
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
  }

  @ParameterizedTest
  @EnumSource(names = {"ACTIVE", "PROMOTABLE", "PASSIVE"})
  void shouldContinueReplicatingWhenTheSegmentOfTheReaderIsCompacted(final Type type) {
    // given - a healthy log of several segments, all of it committed
    raftLog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory.toFile())
            .withName("test")
            .withMaxSegmentSize(8 * 1024)
            .withMetaStore(new InMemory())
            .build();
    final var data = ByteBuffer.allocate(3000);
    for (long index = 1; index <= 8; index++) {
      data.rewind();
      raftLog.append(new RaftLogEntry(1, new SerializedApplicationEntry(index, index, data)));
    }
    raftLog.setCommitIndex(8);

    final var member = new DefaultRaftMember(MemberId.from("1"), type, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(1);

    // the reader rests at the end of the first segment, which is then compacted away
    long lastRead;
    do {
      lastRead = context.nextEntry().index();
    } while (!raftLog.deleteUntil(lastRead + 1));

    // when / then - the next entry is read from the following segment
    assertThat(context.hasNextEntry()).isTrue();
    assertThat(context.nextEntry().index()).isEqualTo(lastRead + 1);
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isZero();
  }

  @ParameterizedTest
  @EnumSource(names = {"ACTIVE", "PROMOTABLE", "PASSIVE"})
  void shouldNotFailWhenTheEntriesAfterTheReaderAreCompacted(final Type type) {
    // given - a healthy log of several segments, all of it committed
    raftLog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory.toFile())
            .withName("test")
            .withMaxSegmentSize(8 * 1024)
            .withMetaStore(new InMemory())
            .build();
    final var data = ByteBuffer.allocate(3000);
    for (long index = 1; index <= 8; index++) {
      data.rewind();
      raftLog.append(new RaftLogEntry(1, new SerializedApplicationEntry(index, index, data)));
    }
    raftLog.setCommitIndex(8);

    final var member = new DefaultRaftMember(MemberId.from("1"), type, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(1);

    // the reader rests at the end of the first segment, and the log is compacted past its next
    // entry, which only a snapshot can replace now
    long lastRead;
    do {
      lastRead = context.nextEntry().index();
    } while (!raftLog.deleteUntil(lastRead + 1));
    long compactedUntil = lastRead + 1;
    while (raftLog.getFirstIndex() <= lastRead + 1) {
      raftLog.deleteUntil(++compactedUntil);
    }

    // when / then
    assertThat(context.hasNextEntry()).isFalse();
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isZero();
  }

  @Test
  void shouldFailReadingForAMemberAfterItsReaderFailedToSeek() throws IOException {
    // given - the member is reset beyond the commit index, across the zeroed committed entries
    setupLog();
    raftLog.setCommitIndex(6);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    zeroRange();
    assertThatThrownBy(() -> context.reset(9)).isInstanceOf(CorruptedJournalException.class);

    // when / then - the failure is not lost when the reset was called from a response handler
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isEqualTo(1);
  }

  @Test
  void shouldFailResetWhenTheEntryBeforeTheNextIndexIsMissing() throws IOException {
    // given - the reset seeks straight to the zeroed entry 4, without walking across it
    setupLog();
    raftLog.setCommitIndex(9);

    final var context = newContext();
    context.openReplicationContext(raftLog);
    zeroRange();

    // when / then
    assertThatThrownBy(() -> context.reset(5))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
    assertThatThrownBy(context::hasNextEntry).isInstanceOf(CorruptedJournalException.class);
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isEqualTo(1);
  }

  @Test
  void shouldFailResetForAPassiveMemberAcrossAMissingCommittedEntry() throws IOException {
    // given - the reset crosses a committed gap on its way beyond the commit index
    setupLog();
    raftLog.setCommitIndex(6);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    zeroRange();

    // when / then
    assertThatThrownBy(() -> context.reset(9))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
  }

  @Test
  void shouldFailForAPassiveMemberOnceTheCommitIndexReachesTheEntryItsResetStoppedAt()
      throws IOException {
    // given - the committed reader stops at the zeroed entry 4, which is not committed yet, while
    // the member is sent on to index 9
    setupLog();
    raftLog.setCommitIndex(3);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    zeroRange();
    context.reset(9);
    assertThat(context.hasNextEntry()).isFalse();

    // when
    raftLog.setCommitIndex(4);

    // then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
  }

  @Test
  void shouldFailResetAcrossAMissingEntryThatIsNotCommitted() throws IOException {
    // given - the member is reset beyond the zeroed entries 4 to 6, none of them committed: no
    // member can get them, so the commit index would never reach them
    setupLog();
    raftLog.setCommitIndex(3);

    final var context = newContext();
    context.openReplicationContext(raftLog);
    zeroRange();

    // when / then
    assertThatThrownBy(() -> context.reset(9))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("uncommitted entry at index 4");
    assertThatThrownBy(context::hasNextEntry).isInstanceOf(CorruptedJournalException.class);
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isZero();
  }

  @Test
  void shouldFailOpeningReplicationAcrossAMissingCommittedEntry() throws IOException {
    // given - the reader starts at the end of the log, beyond the zeroed committed entries
    setupLog();
    raftLog.setCommitIndex(6);
    zeroRange();
    final var context = newContext();

    // when
    assertThatThrownBy(() -> context.openReplicationContext(raftLog))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");

    // then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isEqualTo(1);
  }

  @Test
  void shouldFailOpeningReplicationAcrossAMissingEntryThatIsNotCommitted() throws IOException {
    // given
    setupLog();
    raftLog.setCommitIndex(3);
    zeroRange();
    final var context = newContext();

    // when
    assertThatThrownBy(() -> context.openReplicationContext(raftLog))
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("uncommitted entry at index 4");

    // then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("uncommitted entry at index 4");
  }

  @Test
  void shouldReadAgainAfterASuccessfulResetFollowingAFailedOne() throws IOException {
    // given
    setupLog();
    raftLog.setCommitIndex(6);

    final var context = newContext();
    context.openReplicationContext(raftLog);
    zeroRange();
    assertThatThrownBy(() -> context.reset(9)).isInstanceOf(CorruptedJournalException.class);

    // when
    context.reset(3);

    // then
    assertThat(context.hasNextEntry()).isTrue();
    assertThat(context.nextEntry().index()).isEqualTo(3);
  }

  @Test
  void shouldHaveNextEntryWhenTheReaderHasOne() throws IOException {
    // given
    setupLog();
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);

    // when / then
    assertThat(context.hasNextEntry()).isTrue();
    assertThat(context.nextEntry().index()).isEqualTo(4);
  }

  private void setupLog() throws IOException {
    setupLog(3, 6);
  }

  /** Appends 9 entries and remembers the byte range of the given ones for {@link #zeroRange()}. */
  private void setupLog(final int firstZeroed, final int lastZeroed) throws IOException {
    raftLog =
        RaftLog.builder(meterRegistry)
            .withDirectory(directory.toFile())
            .withName("test")
            .withMaxSegmentSize(8 * 1024)
            .withMetaStore(new InMemory())
            .build();
    final var data = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(7);
    appendEntries(data, firstZeroed);
    final var segment = onlySegment();
    zeroFrom = firstZeroed == 0 ? 0 : endOfData(segment);
    appendEntries(data, lastZeroed - firstZeroed);
    zeroUntil = endOfData(segment);
    appendEntries(data, 9 - lastZeroed);
  }

  /** Zeroes entries 4 to 6, whose byte range {@link #setupLog()} remembered. */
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

  @Test
  void shouldFailWhenTheNextCommittedEntryForAMemberIsMissingFromTheLog() throws IOException {
    // given - committed entries 4 to 6 read back as zeros, 7 to 9 are intact
    setupLog();
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4); // positions the reader on entry 3, so the member's next index is 4
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");

    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isEqualTo(1);
  }

  @Test
  void shouldFailWhenTheNextCommittedEntryIsTheCommitIndex() throws IOException {
    // given - the member's next index is the commit index, and its record reads back as zeros
    setupLog();
    raftLog.setCommitIndex(4);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 4");
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isEqualTo(1);
  }

  @Test
  void shouldFailWhenTheNextCommittedEntryIsTheFirstIndex() throws IOException {
    // given - the log's first records read back as zeros, and the member starts at the first
    setupLog(0, 3);
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(1);
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 1");
  }

  @Test
  void shouldFailWhenTheNextCommittedEntryIsTheLastIndex() throws IOException {
    // given - only the log's last record reads back as zeros, and the member is one entry behind
    setupLog(8, 9);
    raftLog.setCommitIndex(9);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(9);
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("read the committed entry at index 9");
  }

  @Test
  void shouldFailWhenTheNextEntryForAMemberIsMissingAndNotCommitted() throws IOException {
    // given - entries 4 to 6 read back as zeros before any follower got them, so the commit index
    // stays at 3 and only failing lets another member lead
    setupLog();
    raftLog.setCommitIndex(3);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);
    zeroRange();

    // when / then
    assertThatThrownBy(context::hasNextEntry)
        .isInstanceOf(CorruptedJournalException.class)
        .hasMessageContaining("uncommitted entry at index 4");
    assertThat(meterRegistry.get("zeebe.raft.log.missing.committed.entries").counter().count())
        .isZero();
  }

  @Test
  void shouldNotFailWhenTheLogWasResetToTheNextIndex()
      throws IOException, CheckedJournalException.FlushException {
    // given - a log reset to the commit index: it is empty at index 4, the member's next index
    setupLog();
    raftLog.deleteAfter(3);
    raftLog.reset(4);
    raftLog.setCommitIndex(4);

    final var member = new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now());
    final var context = new RaftMemberContext(member, mock(RaftClusterContext.class), 1);
    context.openReplicationContext(raftLog);
    context.reset(4);

    // when / then
    assertThat(context.hasNextEntry()).isFalse();
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.logstreams;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.camunda.zeebe.journal.record.SBESerializer;
import io.camunda.zeebe.log.format.JournalRecord;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.logstreams.impl.log.SequencedBatch;
import io.camunda.zeebe.logstreams.impl.serializer.SequencedBatchSerializer;
import io.camunda.zeebe.logstreams.util.TestEntry;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link JournalRecord}, {@link RaftEntry}, and {@link
 * io.camunda.zeebe.log.format.RawLogRecord} stay wire-compatible with the broker's real {@link
 * SequencedBatchSerializer}, {@link RaftEntrySBESerializer}, and journal {@link SBESerializer}.
 */
final class LogFormatSerializerCompatibilityTest {

  @Test
  void shouldDecodeRealSequencedBatchThroughRaftAndJournalSerializers() {
    // given
    final var entries = List.of(TestEntry.ofKey(1), TestEntry.ofKey(2));
    final var batch = new SequencedBatch(12345L, 10L, 9L, entries);
    final var appData = new UnsafeBuffer(SequencedBatchSerializer.serializeBatch(batch));

    final var raftBuffer = new ExpandableArrayBuffer();
    final int raftLen =
        new RaftEntrySBESerializer()
            .writeApplicationEntry(
                7L, new SerializedApplicationEntry(10L, 11L, appData), raftBuffer, 0);
    final var journalBytes = writeJournalRecord(42L, 10L, new UnsafeBuffer(raftBuffer, 0, raftLen));

    // when
    final var journal = JournalRecord.readFrom(journalBytes);
    final var raftEntry = journal.readRaftEntry();
    final var positions = new ArrayList<Long>();
    final var keys = new ArrayList<Long>();
    final var timestamps = new ArrayList<Long>();
    try (var cursor = raftEntry.records()) {
      for (RawLogRecord record; (record = cursor.next()) != null; ) {
        positions.add(record.position());
        keys.add(record.key());
        timestamps.add(record.timestamp());
      }
    }

    // then
    assertThat(journal.index()).isEqualTo(42L);
    assertThat(journal.asqn()).isEqualTo(10L);
    assertThat(raftEntry).isInstanceOf(RaftEntry.Application.class);
    final var app = (RaftEntry.Application) raftEntry;
    assertThat(app.term()).isEqualTo(7L);
    assertThat(app.lowestPosition()).isEqualTo(10L);
    assertThat(app.highestPosition()).isEqualTo(11L);
    assertThat(positions).containsExactly(10L, 11L);
    assertThat(keys).containsExactly(1L, 2L);
    assertThat(timestamps).containsExactly(12345L, 12345L);
  }

  @Test
  void shouldDecodeRealConfigurationEntryAndRejectEveryTruncation() {
    // given
    final var updated = Instant.ofEpochMilli(1_700_000_000_000L);
    final var configEntry =
        new ConfigurationEntry(
            1_700_000_000_123L,
            List.of(
                new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, updated),
                new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, updated)),
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, updated)));
    final var raftBuffer = new ExpandableArrayBuffer();
    final int raftLen =
        new RaftEntrySBESerializer().writeConfigurationEntry(8L, configEntry, raftBuffer, 0);
    final var raftBytes = new UnsafeBuffer(raftBuffer, 0, raftLen);
    final var journalBytes = writeJournalRecord(5L, -1L, raftBytes);

    // when, then
    assertThat(JournalRecord.readFrom(journalBytes).readRaftEntry())
        .isEqualTo(
            new RaftEntry.Configuration(
                8L,
                1_700_000_000_123L,
                List.of(
                    new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 1_700_000_000_000L, "0"),
                    new RaftEntry.Member(RaftEntry.MemberType.PASSIVE, 1_700_000_000_000L, "1")),
                List.of(
                    new RaftEntry.Member(RaftEntry.MemberType.ACTIVE, 1_700_000_000_000L, "0"))));

    for (int len = 0; len < raftBytes.capacity(); len++) {
      final var truncated = new UnsafeBuffer(raftBytes, 0, len);
      assertThatThrownBy(() -> RaftEntry.readFrom(truncated))
          .as("truncated real ConfigurationEntry len=%d/%d", len, raftBytes.capacity())
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldDecodeRealInitialEntry() {
    // given
    final var raftBuffer = new ExpandableArrayBuffer();
    final int raftLen =
        new RaftEntrySBESerializer().writeInitialEntry(3L, new InitialEntry(), raftBuffer, 0);
    final var journalBytes = writeJournalRecord(1L, -1L, new UnsafeBuffer(raftBuffer, 0, raftLen));

    // when, then
    assertThat(JournalRecord.readFrom(journalBytes).readRaftEntry())
        .isEqualTo(new RaftEntry.Initial(3L));
  }

  private static DirectBuffer writeJournalRecord(
      final long index, final long asqn, final DirectBuffer payload) {
    final var buffer = new UnsafeBuffer(new byte[payload.capacity() + 64]);
    final BufferWriter writer =
        new BufferWriter() {
          @Override
          public int getLength() {
            return payload.capacity();
          }

          @Override
          public int write(final MutableDirectBuffer target, final int offset) {
            target.putBytes(offset, payload, 0, payload.capacity());
            return payload.capacity();
          }
        };
    final int written = new SBESerializer().writeData(index, asqn, writer, buffer, 0).get();
    return new UnsafeBuffer(buffer, 0, written);
  }
}

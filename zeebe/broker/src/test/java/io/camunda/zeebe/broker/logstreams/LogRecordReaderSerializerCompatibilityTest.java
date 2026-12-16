/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.logstreams;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.camunda.zeebe.journal.record.SBESerializer;
import io.camunda.zeebe.log.format.JournalRecord;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.log.records.LogRecord;
import io.camunda.zeebe.log.records.LogRecordReader;
import io.camunda.zeebe.logstreams.impl.log.LoggedEventImpl;
import io.camunda.zeebe.logstreams.impl.log.SequencedBatch;
import io.camunda.zeebe.logstreams.impl.serializer.SequencedBatchSerializer;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.util.TestEntry;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.CopiedRecord;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.stream.impl.records.CopiedRecords;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link LogRecordReader} decodes records identically to {@link CopiedRecords} from
 * bytes written by the broker's real {@link SequencedBatchSerializer}, {@link
 * RaftEntrySBESerializer}, and journal {@link SBESerializer}.
 */
final class LogRecordReaderSerializerCompatibilityTest {

  private static final int PARTITION_ID = 2;

  @Test
  void shouldDecodeRealSequencedBatchThroughRaftAndJournalSerializers() {
    // given
    final var entries = List.of(variable(1, "a", "1"), variable(2, "b", "2"));
    final var batch = new SequencedBatch(12345L, 10L, 9L, entries);
    final var appData = new UnsafeBuffer(SequencedBatchSerializer.serializeBatch(batch));

    final var raftBuffer = new ExpandableArrayBuffer();
    final int raftLen =
        new RaftEntrySBESerializer()
            .writeApplicationEntry(
                7L, new SerializedApplicationEntry(10L, 11L, appData), raftBuffer, 0);
    final var raftEntryBytes = new UnsafeBuffer(raftBuffer, 0, raftLen);
    final var journalBytes = writeJournalRecord(42L, 10L, raftEntryBytes);

    // when
    final var fromJournal =
        LogRecordReader.readAll(
            PARTITION_ID, JournalRecord.readFrom(journalBytes).readRaftEntry().records());
    final var fromRaft =
        LogRecordReader.readAll(PARTITION_ID, RaftEntry.readFrom(raftEntryBytes).records());
    final var fromAppData = LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(appData));

    final var firstEvent = new LoggedEventImpl();
    firstEvent.wrap(appData, 0);
    final var expectedFirst = decodeIndependently(firstEvent);

    // then
    assertThat(fromJournal)
        .map(record -> ((LogRecord.Known) record).record())
        .extracting(
            Record::getPartitionId,
            Record::getPosition,
            Record::getSourceRecordPosition,
            Record::getKey,
            Record::getTimestamp,
            Record::getValue)
        .containsExactly(
            tuple(PARTITION_ID, 10L, 9L, 1L, 12345L, entries.get(0).recordValue()),
            tuple(PARTITION_ID, 11L, 9L, 2L, 12345L, entries.get(1).recordValue()));

    assertThat(json(fromJournal)).isEqualTo(json(fromRaft)).isEqualTo(json(fromAppData));
    assertThat(((LogRecord.Known) fromJournal.getFirst()).record().toJson())
        .isEqualTo(expectedFirst.toJson());
  }

  @Test
  void shouldCopyLoggedEventIdenticallyToIndependentBrokerDecode() {
    // given
    final var batch = new SequencedBatch(12345L, 10L, 9L, List.of(variable(1, "a", "1")));
    final var appData = new UnsafeBuffer(SequencedBatchSerializer.serializeBatch(batch));
    final var event = new LoggedEventImpl();
    event.wrap(appData, 0);

    // when
    final var copied = CopiedRecords.createCopiedRecord(PARTITION_ID, event);
    final var expected = decodeIndependently(event);

    // then
    assertThat(copied.toJson()).isEqualTo(expected.toJson());
  }

  private static CopiedRecord<?> decodeIndependently(final LoggedEventImpl event) {
    final var metadata = new RecordMetadata();
    event.readMetadata(metadata);
    final var value = UnifiedRecordValue.fromValueType(metadata.getValueType());
    event.readValue(value);
    return new CopiedRecord<>(
        value,
        metadata,
        event.getKey(),
        PARTITION_ID,
        event.getPosition(),
        event.getSourceEventPosition(),
        event.getTimestamp());
  }

  @Test
  void shouldReturnNoRecordsForRealInitialEntry() {
    final var raftBuffer = new ExpandableArrayBuffer();
    final int raftLen =
        new RaftEntrySBESerializer().writeInitialEntry(3L, new InitialEntry(), raftBuffer, 0);
    final var journalBytes = writeJournalRecord(1L, -1L, new UnsafeBuffer(raftBuffer, 0, raftLen));

    assertThat(
            LogRecordReader.readAll(
                PARTITION_ID, JournalRecord.readFrom(journalBytes).readRaftEntry().records()))
        .isEmpty();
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

  private static LogAppendEntry variable(final long key, final String name, final String value) {
    return TestEntry.builder()
        .withKey(key)
        .withRecordValue(
            new VariableRecord()
                .setName(wrapString(name))
                .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"" + value + "\"")))
                .setScopeKey(key)
                .setProcessInstanceKey(key)
                .setProcessDefinitionKey(key)
                .setBpmnProcessId(wrapString("process")))
        .withRecordMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED))
        .build();
  }

  private static List<String> json(final List<LogRecord> records) {
    return records.stream().map(r -> ((LogRecord.Known) r).record().toJson()).toList();
  }
}

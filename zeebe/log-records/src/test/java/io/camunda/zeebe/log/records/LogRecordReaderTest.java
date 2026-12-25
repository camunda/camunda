/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.records;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MemberType;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.journal.file.MessageHeaderEncoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.log.format.JournalRecord;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.log.format.RawLogRecordCursor;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.AgentInfo;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.InternalOperationReference;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.ChannelType;
import io.camunda.zeebe.protocol.record.InternalOperationType;
import io.camunda.zeebe.protocol.record.MessageHeaderDecoder;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

final class LogRecordReaderTest {

  private static final int PARTITION_ID = 3;
  private static final int UNKNOWN_VALUE_TYPE = 250;
  private static final int UNKNOWN_INTENT = 240;

  @Property(tries = 150)
  void shouldReadTheRecordsOfAJournalRecord(@ForAll("variables") final List<Variable> variables) {
    // given
    final var journalRecord =
        encodeJournalRecord(
            5,
            100,
            encodeApplicationEntry(
                4, 100, 100 + variables.size() - 1, applicationData(variables, 100)));

    // when
    final var records =
        LogRecordReader.readAll(
            PARTITION_ID, JournalRecord.readFrom(journalRecord).readRaftEntry().records());

    // then
    assertThat(records).hasSize(variables.size());
    for (int i = 0; i < variables.size(); i++) {
      final var variable = variables.get(i);
      final var logRecord = records.get(i);
      assertThat(logRecord.partitionId()).isEqualTo(PARTITION_ID);
      assertThat(logRecord.position()).isEqualTo(100 + i);
      assertThat(logRecord.sourceRecordPosition()).isEqualTo(variable.sourceEventPosition());
      assertThat(logRecord.key()).isEqualTo(variable.key());
      assertThat(logRecord.timestamp()).isEqualTo(variable.timestamp());

      final var record = ((LogRecord.Known) logRecord).record();
      assertThat(record.getPosition()).isEqualTo(100 + i);
      assertThat(record.getSourceRecordPosition()).isEqualTo(variable.sourceEventPosition());
      assertThat(record.getPartitionId()).isEqualTo(PARTITION_ID);
      assertThat(record.getKey()).isEqualTo(variable.key());
      assertThat(record.getTimestamp()).isEqualTo(variable.timestamp());
      assertThat(record.getRecordType()).isEqualTo(RecordType.EVENT);
      assertThat(record.getValueType()).isEqualTo(ValueType.VARIABLE);
      assertThat(record.getIntent()).isEqualTo(VariableIntent.CREATED);
      assertThat(record.getValue()).isEqualTo(variable.record());
    }
  }

  @Test
  void shouldReadTheSameRecordsFromEachLayerAndProduceSelfContainedCopies() {
    // given
    final var variables =
        List.of(new Variable(1, -1, 10, "a", "1"), new Variable(2, 1, 20, "b", "2"));
    final var appData = applicationData(variables, 1);
    final var raftEntry = encodeApplicationEntry(4, 1, 2, appData);
    final var journalRecord = encodeJournalRecord(5, 1, raftEntry);

    // when
    final var fromData = LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(appData));
    final var fromRaft =
        LogRecordReader.readAll(PARTITION_ID, RaftEntry.readFrom(raftEntry).records());
    final var fromJournal =
        LogRecordReader.readAll(
            PARTITION_ID, JournalRecord.readFrom(journalRecord).readRaftEntry().records());
    final var fromSingleDecode = new ArrayList<LogRecord>();
    try (var cursor = JournalRecord.readFrom(journalRecord).readRaftEntry().records()) {
      for (RawLogRecord raw; (raw = cursor.next()) != null; ) {
        fromSingleDecode.add(LogRecordReader.decode(PARTITION_ID, raw));
      }
    }
    final var fromRaftStream = new ArrayList<LogRecord>();
    try (var reader = LogRecordReader.open(PARTITION_ID, RaftEntry.readFrom(raftEntry).records())) {
      for (LogRecordView view; (view = reader.next()) != null; ) {
        fromRaftStream.add(view.decode());
      }
    }

    // overwrite backing buffers to verify returned records are copied, not views
    appData.setMemory(0, appData.capacity(), (byte) 0);
    raftEntry.setMemory(0, raftEntry.capacity(), (byte) 0);
    journalRecord.setMemory(0, journalRecord.capacity(), (byte) 0);

    // then
    assertThat(json(fromData))
        .hasSize(2)
        .isEqualTo(json(fromRaft))
        .isEqualTo(json(fromRaftStream))
        .isEqualTo(json(fromJournal))
        .isEqualTo(json(fromSingleDecode));
  }

  @Test
  void shouldDecodeDirectlyWhenMetadataAndValueSlicesStartAtZeroOffset() {
    // given: separate metadata and value buffers starting at byte offset 0
    final var meta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED)
                .brokerVersion(new VersionInfo(8, 11, 0)));
    final var variable = new Variable(1, -1, 10, "zero", "offset");
    final var val = encodeValue(variable.record());

    // when
    final var decoded =
        LogRecordReader.decode(
            PARTITION_ID,
            new StubRawLogRecord(
                new UnsafeBuffer(meta), 0, meta.length, new UnsafeBuffer(val), 0, val.length));

    // then
    final var record = ((LogRecord.Known) decoded).record();
    assertThat(record.getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(record.getPosition()).isEqualTo(1L);
    assertThat(record.getBrokerVersion()).isEqualTo("8.11.0");
    assertThat(record.getValue()).isEqualTo(variable.record());
  }

  @Test
  void shouldRoundTripRichMetadataFields() {
    // given
    final var metadata =
        new RecordMetadata()
            .recordType(RecordType.COMMAND_REJECTION)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED)
            .rejectionType(RejectionType.INVALID_STATE)
            .rejectionReason("not allowed")
            .operationReference(4242L)
            .batchOperationReference(9999L)
            .brokerVersion(new VersionInfo(8, 11, 2))
            .authorization(AuthInfo.ofClaims(Map.of("authorized_username", "alice")))
            .agent(new AgentInfo().setElementId("agent-task-1"))
            .requestChannelType(ChannelType.MCP)
            .requestToolName("my-tool")
            .internalOperation(InternalOperationReference.policyUpdate(7777L));
    final var variable = new Variable(7, 3, 555, "x", "val");
    final var buf = new ExpandableArrayBuffer();
    final int len =
        writeRawRecord(
            buf, 0, 10, 3, 7, 555, encodeMetadata(metadata), encodeValue(variable.record()));
    final var appData = new UnsafeBuffer(buf, 0, len);

    // when
    final var records = LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(appData));

    // then
    assertThat(records).hasSize(1);
    final var record = ((LogRecord.Known) records.getFirst()).record();
    assertThat(record.getRecordType()).isEqualTo(RecordType.COMMAND_REJECTION);
    assertThat(record.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(record.getRejectionReason()).isEqualTo("not allowed");
    assertThat(record.getOperationReference()).isEqualTo(4242L);
    assertThat(record.getBatchOperationReference()).isEqualTo(9999L);
    assertThat(record.getBrokerVersion()).isEqualTo("8.11.2");
    assertThat(record.getAuthorizations()).containsEntry("authorized_username", "alice");
    assertThat(record.getAgent()).isNotNull();
    assertThat(record.getAgent().getElementId()).isEqualTo("agent-task-1");
    assertThat(record.getRequestChannelType()).isEqualTo(ChannelType.MCP);
    assertThat(record.getRequestToolName()).isEqualTo("my-tool");
    assertThat(record.getInternalOperationReference()).isEqualTo(7777L);
    assertThat(record.getInternalOperationType())
        .isEqualTo(InternalOperationType.POLICY_UPDATE.code());
  }

  @Test
  void shouldFilterRecordsWithoutDecodingSkippedPayloads() {
    // given: record 1 is VARIABLE with corrupted MsgPack value, record 2 is JOB with valid value
    final var varMeta =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED)
            .brokerVersion(new VersionInfo(8, 11, 0));
    final var jobMeta =
        new RecordMetadata()
            .recordType(RecordType.COMMAND)
            .valueType(ValueType.JOB)
            .intent(JobIntent.COMPLETE)
            .brokerVersion(new VersionInfo(8, 11, 0));
    final var jobValue = new JobRecord().setType(wrapString("worker"));
    final var buffer = new ExpandableArrayBuffer();
    int off =
        writeRawRecord(
            buffer, 0, 10, -1, 1, 100, encodeMetadata(varMeta), new byte[] {(byte) 0xFF, 0x01});
    off +=
        writeRawRecord(buffer, off, 11, 10, 2, 200, encodeMetadata(jobMeta), encodeValue(jobValue));
    final var appData = new UnsafeBuffer(buffer, 0, off);
    final var journal = encodeJournalRecord(1, 10, encodeApplicationEntry(1, 10, 11, appData));

    // when: pull records and skip VARIABLE without calling decode()
    final var seenHeaders = new ArrayList<String>();
    final var decoded = new ArrayList<LogRecord>();
    try (var reader =
        LogRecordReader.open(
            PARTITION_ID, JournalRecord.readFrom(journal).readRaftEntry().records())) {
      for (LogRecordView view; (view = reader.next()) != null; ) {
        seenHeaders.add(
            "%d:%d:%d:%d:%d:%s:%s:%d:%d:%s:%s"
                .formatted(
                    view.partitionId(),
                    view.position(),
                    view.sourceRecordPosition(),
                    view.key(),
                    view.timestamp(),
                    view.recordType(),
                    view.valueType(),
                    view.rawValueType(),
                    view.rawIntent(),
                    view.brokerVersion(),
                    view.isKnownValueType()));
        if (view.valueType() == ValueType.JOB) {
          decoded.add(view.decode());
        }
      }
    }

    // then: VARIABLE was inspected without failing on its corrupt payload, and JOB decoded cleanly
    assertThat(seenHeaders)
        .containsExactly(
            "3:10:-1:1:100:EVENT:VARIABLE:%d:%d:8.11.0:true"
                .formatted(ValueType.VARIABLE.value(), VariableIntent.CREATED.value()),
            "3:11:10:2:200:COMMAND:JOB:%d:%d:8.11.0:true"
                .formatted(ValueType.JOB.value(), JobIntent.COMPLETE.value()));
    assertThat(decoded).hasSize(1);
    assertThat(((LogRecord.Known) decoded.getFirst()).record().getValueType())
        .isEqualTo(ValueType.JOB);

    // and eagerly decoding the same journal record DOES fail on the corrupted VARIABLE payload
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID, JournalRecord.readFrom(journal).readRaftEntry().records()))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasNoCause();
  }

  @Test
  void shouldReportRecordsOfUnknownValueTypesWithFullEnvelopeAndBrokerVersion() {
    // given: first record has unknown valueType (250) and non-MsgPack bytes, second is known
    final var meta1 =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED)
            .brokerVersion(new VersionInfo(8, 12, 3));
    final var meta1Bytes = encodeMetadata(meta1);
    meta1Bytes[
            MessageHeaderDecoder.ENCODED_LENGTH + RecordMetadataDecoder.valueTypeEncodingOffset()] =
        (byte) UNKNOWN_VALUE_TYPE;

    final var meta2 =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED)
            .brokerVersion(new VersionInfo(8, 11, 0));
    final var var2 = new Variable(2, 7, 20, "b", "2");

    final var buffer = new ExpandableArrayBuffer();
    int off = writeRawRecord(buffer, 0, 7, 5, 1, 10, meta1Bytes, new byte[] {0x01, 0x02, 0x03});
    off +=
        writeRawRecord(buffer, off, 8, 7, 2, 20, encodeMetadata(meta2), encodeValue(var2.record()));
    final var appData = new UnsafeBuffer(buffer, 0, off);

    // when
    final var records = LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(appData));

    // then
    assertThat(records.getFirst())
        .isEqualTo(
            new LogRecord.Unknown(
                PARTITION_ID,
                7L,
                5L,
                1L,
                10L,
                RecordType.EVENT,
                UNKNOWN_VALUE_TYPE,
                VariableIntent.CREATED.value(),
                "8.12.3",
                new UnsafeBuffer(new byte[] {0x01, 0x02, 0x03}),
                LogRecord.Unknown.Reason.UNKNOWN_VALUE_TYPE));
    assertThat(records.get(1)).isInstanceOf(LogRecord.Known.class);
    assertThat(records).extracting(LogRecord::position).containsExactly(7L, 8L);
  }

  @Test
  void shouldKeepUnknownValueAndDecodeNestedMapsAfterCursorClose() {
    final var fields = new HashMap<String, @Nullable Object>();
    fields.put("nested", Map.of("list", List.of("a", 42, true, 1.5)));
    fields.put("bytes", new byte[] {0, -1, 42});
    fields.put("nullable", null);
    final var value = MsgPackConverter.convertToMsgPack(fields);
    final var data = singleRecord(extendMetadataToV99(UNKNOWN_VALUE_TYPE), value);

    final LogRecord.Unknown unknown;
    final Map<String, @Nullable Object> decoded;
    try (var reader = LogRecordReader.open(PARTITION_ID, RawLogRecord.readFrom(data))) {
      final var view = reader.next();
      assertThat(view).isNotNull();
      decoded = view.asMap();
      assertThat(LogRecordReader.asMap(view.raw())).containsEntry("nullable", null);
      unknown = (LogRecord.Unknown) view.decode();
    }
    new UnsafeBuffer(data).setMemory(0, data.capacity(), (byte) 0);

    assertThat(unknown.rawValue()).isEqualTo(new UnsafeBuffer(value));
    assertThat(unknown.asMap()).usingRecursiveComparison().isEqualTo(fields);
    assertThat(decoded).usingRecursiveComparison().isEqualTo(fields);
  }

  @Test
  void shouldDecodeEmptyMapRegardlessOfValueType() {
    for (final int type : new int[] {ValueType.VARIABLE.value(), UNKNOWN_VALUE_TYPE}) {
      final var data = singleRecord(encodeV3EventMetadata(type, 1), new byte[] {(byte) 0x80});
      try (var cursor = RawLogRecord.readFrom(data)) {
        final var raw = cursor.next();
        assertThat(raw).isNotNull();
        assertThat(LogRecordReader.asMap(raw)).isEmpty();
      }
    }
  }

  @Test
  void shouldRejectInvalidMapsRegardlessOfValueType() {
    // given
    final var unknownMetadata = extendMetadataToV99(UNKNOWN_VALUE_TYPE);
    final var knownMetadata =
        encodeV3EventMetadata(ValueType.VARIABLE.value(), VariableIntent.CREATED.value());
    for (final var value :
        List.of(
            new byte[0],
            new byte[] {(byte) 0xc0}, // nil
            new byte[] {42}, // integer
            new byte[] {(byte) 0x90}, // array
            new byte[] {(byte) 0x81, (byte) 0xa1, 'x', (byte) 0xc1}, // reserved marker
            new byte[] {(byte) 0x81, (byte) 0xa1, 'x', (byte) 0xa2, 'a'}, // truncated string
            new byte[] {(byte) 0x81})) { // missing pair
      // decode() retains opaque values, but asMap() always requires a map.
      try (var reader =
          LogRecordReader.open(
              PARTITION_ID, RawLogRecord.readFrom(singleRecord(unknownMetadata, value)))) {
        final var view = reader.next();
        assertThat(view).isNotNull();
        final var unknown = (LogRecord.Unknown) view.decode();
        assertThat(unknown.rawValue()).isEqualTo(new UnsafeBuffer(value));
        assertThatThrownBy(view::asMap).isInstanceOf(MalformedLogEntryException.class).hasNoCause();
        assertThatThrownBy(() -> LogRecordReader.asMap(view.raw()))
            .isInstanceOf(MalformedLogEntryException.class)
            .hasNoCause();
        assertThatThrownBy(unknown::asMap)
            .isInstanceOf(MalformedLogEntryException.class)
            .hasNoCause();
      }

      try (var reader =
          LogRecordReader.open(
              PARTITION_ID, RawLogRecord.readFrom(singleRecord(knownMetadata, value)))) {
        final var view = reader.next();
        assertThat(view).isNotNull();
        assertThatThrownBy(view::asMap).isInstanceOf(MalformedLogEntryException.class).hasNoCause();
      }
    }
  }

  @Test
  void shouldRejectCorruptAuthorizationEvenForUnknownValueTypes() {
    final var metadata =
        encodeV11MetadataWithCustomVarData(
            new byte[0], new byte[] {(byte) 0xff}, new byte[0], new byte[0]);
    metadata[
            MessageHeaderDecoder.ENCODED_LENGTH + RecordMetadataDecoder.valueTypeEncodingOffset()] =
        (byte) UNKNOWN_VALUE_TYPE;
    final var data = singleRecord(metadata, new byte[] {(byte) 0x80});
    try (var reader = LogRecordReader.open(PARTITION_ID, RawLogRecord.readFrom(data))) {
      final var view = reader.next();
      assertThat(view).isNotNull();
      assertThatThrownBy(view::asMap).isInstanceOf(MalformedLogEntryException.class);
      assertThatThrownBy(view::decode).isInstanceOf(MalformedLogEntryException.class);
    }
  }

  @Test
  void shouldValidateValueSliceBoundsForUnknownRecords() {
    final var validUnknownMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.NULL_VAL)
                .intent(Intent.UNKNOWN));
    final var tinyValue = new UnsafeBuffer(new byte[2]);
    // offset = 1 leaves 1 byte remaining; length = 2 exceeds remaining (capacity - offset) even
    // though it is within capacity + offset
    assertThatThrownBy(
            () ->
                LogRecordReader.decode(
                    PARTITION_ID,
                    new StubRawLogRecord(
                        new UnsafeBuffer(validUnknownMeta),
                        0,
                        validUnknownMeta.length,
                        tinyValue,
                        1,
                        2)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("record value");

    // Valid metadata + empty (0-byte) value slice with unknown valueType succeeds
    assertThat(
            LogRecordReader.decode(
                PARTITION_ID,
                new StubRawLogRecord(
                    new UnsafeBuffer(validUnknownMeta),
                    0,
                    validUnknownMeta.length,
                    tinyValue,
                    0,
                    0)))
        .isInstanceOf(LogRecord.Unknown.class);
  }

  @Test
  void shouldReportNullValValueTypeAsUnknown() {
    // given
    final var meta =
        new RecordMetadata()
            .recordType(RecordType.COMMAND)
            .valueType(ValueType.NULL_VAL)
            .intent(Intent.UNKNOWN)
            .brokerVersion(new VersionInfo(8, 11, 0));
    final var buffer = new ExpandableArrayBuffer();
    final int len =
        writeRawRecord(buffer, 0, 1, -1, 1, 10, encodeMetadata(meta), new byte[] {0x00});
    final var appData = new UnsafeBuffer(buffer, 0, len);

    // when
    final var knownFlags = new ArrayList<Boolean>();
    final var records = new ArrayList<LogRecord>();
    try (var reader = LogRecordReader.open(PARTITION_ID, RawLogRecord.readFrom(appData))) {
      for (LogRecordView view; (view = reader.next()) != null; ) {
        knownFlags.add(view.isKnownValueType());
        records.add(view.decode());
      }
    }

    // then
    assertThat(knownFlags).containsExactly(false);
    assertThat(records)
        .containsExactly(
            new LogRecord.Unknown(
                PARTITION_ID,
                1L,
                -1L,
                1L,
                10L,
                RecordType.COMMAND,
                ValueType.NULL_VAL.value(),
                Intent.NULL_VAL,
                "8.11.0",
                new UnsafeBuffer(new byte[] {0x00}),
                LogRecord.Unknown.Reason.UNKNOWN_VALUE_TYPE));
  }

  @Test
  void shouldDecodeKnownValueTypeWithUnknownIntentAsKnownWithUnknownIntent() {
    // given
    final var variable = new Variable(1, -1, 10, "a", "1");
    final var meta =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED);
    final var metaBytes = encodeMetadata(meta);
    metaBytes[MessageHeaderDecoder.ENCODED_LENGTH + RecordMetadataDecoder.intentEncodingOffset()] =
        (byte) UNKNOWN_INTENT;

    final var buffer = new ExpandableArrayBuffer();
    final int len =
        writeRawRecord(buffer, 0, 4, -1, 1, 10, metaBytes, encodeValue(variable.record()));
    final var appData = new UnsafeBuffer(buffer, 0, len);

    // when
    final var rawIntents = new ArrayList<Integer>();
    final var decoded = new ArrayList<LogRecord>();
    try (var reader = LogRecordReader.open(PARTITION_ID, RawLogRecord.readFrom(appData))) {
      for (LogRecordView view; (view = reader.next()) != null; ) {
        rawIntents.add(view.rawIntent());
        decoded.add(view.decode());
      }
    }

    // then
    assertThat(rawIntents).containsExactly(UNKNOWN_INTENT);
    final var record = ((LogRecord.Known) decoded.getFirst()).record();
    assertThat(record.getValueType()).isEqualTo(ValueType.VARIABLE);
    assertThat(record.getIntent()).isEqualTo(Intent.UNKNOWN);
  }

  @Test
  void shouldReturnNoRecordsForInitialAndConfigurationEntries() {
    final var initialEntry = encodeInitialEntry();
    final var configEntry = encodeConfigurationEntry();
    final var initialJournal = encodeJournalRecord(1, -1, initialEntry);
    final var configJournal = encodeJournalRecord(2, -1, configEntry);

    assertThat(
            LogRecordReader.readAll(
                PARTITION_ID, JournalRecord.readFrom(initialJournal).readRaftEntry().records()))
        .isEmpty();
    assertThat(
            LogRecordReader.readAll(
                PARTITION_ID, JournalRecord.readFrom(configJournal).readRaftEntry().records()))
        .isEmpty();
    assertThat(LogRecordReader.readAll(PARTITION_ID, RaftEntry.readFrom(initialEntry).records()))
        .isEmpty();
    assertThat(LogRecordReader.readAll(PARTITION_ID, RaftEntry.readFrom(configEntry).records()))
        .isEmpty();
  }

  @Test
  void shouldRejectUnsupportedPre83MetadataVersions() {
    // Historical v0/v1 (18-byte block) and v2 (30-byte block) pre-date the v3 field layout
    for (final int[] versionAndBlock : new int[][] {{0, 18}, {1, 18}, {2, 30}, {2, 32}}) {
      final int version = versionAndBlock[0];
      final int blockLength = versionAndBlock[1];
      for (final int rawValueType : new int[] {ValueType.VARIABLE.value(), UNKNOWN_VALUE_TYPE}) {
        final var legacyMeta = rawMetadata(version, blockLength, 8 + blockLength + 4, rawValueType);
        assertThatThrownBy(
                () ->
                    LogRecordReader.readAll(
                        PARTITION_ID,
                        RawLogRecord.readFrom(singleRecord(legacyMeta, new byte[] {0x01}))))
            .as("legacy v%d block=%d valueType=%d", version, blockLength, rawValueType)
            .isInstanceOf(MalformedLogEntryException.class)
            .hasMessageContaining("Unsupported record metadata version " + version);
      }
    }
  }

  @Test
  void shouldSupportBackwardCompatibleRecordMetadataV3WithoutOptionalVarData() {
    // given: RecordMetadata v3 -> blockLength=32 (brokerVersion + recordVersion + rejectionType),
    // only rejectionReason varData (no authorization/agent/requestToolName)
    final var v3Meta =
        encodeV3EventMetadata(ValueType.VARIABLE.value(), VariableIntent.CREATED.value());
    final var variable = new Variable(5, -1, 100, "old", "val");
    final var buf = new ExpandableArrayBuffer();
    final int len = writeRawRecord(buf, 0, 12, -1, 5, 100, v3Meta, encodeValue(variable.record()));
    final var appData = new UnsafeBuffer(buf, 0, len);

    // when
    final var records = LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(appData));

    // then
    final var record = ((LogRecord.Known) records.getFirst()).record();
    assertThat(record.getPosition()).isEqualTo(12L);
    assertThat(record.getBrokerVersion()).isEqualTo("8.3.2");
    assertThat(record.getValue()).isEqualTo(variable.record());

    // and Unknown record on v3 metadata also reports "8.3.2"
    final var v3UnknownMeta = encodeV3EventMetadata(UNKNOWN_VALUE_TYPE, 1);
    final var buf2 = new ExpandableArrayBuffer();
    final int len2 = writeRawRecord(buf2, 0, 13, -1, 5, 100, v3UnknownMeta, new byte[] {0x01});
    final var unknownRecords =
        LogRecordReader.readAll(
            PARTITION_ID, RawLogRecord.readFrom(new UnsafeBuffer(buf2, 0, len2)));
    assertThat(unknownRecords)
        .containsExactly(
            new LogRecord.Unknown(
                PARTITION_ID,
                13L,
                -1L,
                5L,
                100L,
                RecordType.EVENT,
                UNKNOWN_VALUE_TYPE,
                1,
                "8.3.2",
                new UnsafeBuffer(new byte[] {0x01}),
                LogRecord.Unknown.Reason.UNKNOWN_VALUE_TYPE));
  }

  @Test
  void shouldSupportForwardCompatibleRecordMetadataWithExtendedBlockAndTrailingVarData() {
    // given: RecordMetadata v99 with blockLength=90 (vs v11's 58) and extra trailing bytes
    final var knownMetaBytes = extendMetadataToV99(ValueType.VARIABLE.value());
    final var variable = new Variable(9, 2, 333, "future", "v99");
    final var buf = new ExpandableArrayBuffer();
    final int len =
        writeRawRecord(buf, 0, 20, 2, 9, 333, knownMetaBytes, encodeValue(variable.record()));

    // when
    final var records =
        LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(new UnsafeBuffer(buf, 0, len)));

    // then
    final var record = ((LogRecord.Known) records.getFirst()).record();
    assertThat(record.getBrokerVersion()).isEqualTo("9.0.0");
    assertThat(record.getValue()).isEqualTo(variable.record());

    // and an Unknown valueType with v99 extended block + trailing varData + opaque non-MsgPack
    // payload returns LogRecord.Unknown cleanly
    final var unknownMetaBytes = extendMetadataToV99(UNKNOWN_VALUE_TYPE);
    final var unknownRecords =
        LogRecordReader.readAll(
            PARTITION_ID,
            RawLogRecord.readFrom(
                singleRecord(unknownMetaBytes, new byte[] {(byte) 0xFF, 0x02, 0x03})));
    assertThat(unknownRecords)
        .containsExactly(
            new LogRecord.Unknown(
                PARTITION_ID,
                1L,
                -1L,
                1L,
                10L,
                RecordType.EVENT,
                UNKNOWN_VALUE_TYPE,
                VariableIntent.CREATED.value(),
                "9.0.0",
                new UnsafeBuffer(new byte[] {(byte) 0xFF, 0x02, 0x03}),
                LogRecord.Unknown.Reason.UNKNOWN_VALUE_TYPE));
  }

  @Test
  void shouldAcceptAdditiveMsgPackPropertyAndHandleUnknownEnumLiteralByBrokerVersion() {
    // 1. Additive property inside a known MsgPack map is accepted
    final var variable = new Variable(1, -1, 10, "a", "1");
    final var baseMap = encodeValue(variable.record());
    // Encode single-entry map {"futureField": 123}, strip its 1-byte map header (0x81), and append
    final var extraMap = MsgPackConverter.convertToMsgPack(Map.of("futureField", 123));
    final int extraLen = extraMap.length - 1;
    final var extendedVal = new byte[baseMap.length + extraLen];
    System.arraycopy(baseMap, 0, extendedVal, 0, baseMap.length);
    extendedVal[0] = (byte) (baseMap[0] + 1);
    System.arraycopy(extraMap, 1, extendedVal, baseMap.length, extraLen);

    final var varMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED));
    final var records =
        LogRecordReader.readAll(
            PARTITION_ID, RawLogRecord.readFrom(singleRecord(varMeta, extendedVal)));
    assertThat(records).hasSize(1);
    assertThat(((LogRecord.Known) records.getFirst()).record().getValueType())
        .isEqualTo(ValueType.VARIABLE);

    // 2. Unrecognized enum literal from a strictly newer broker decodes to LogRecord.Unknown
    final var piVal =
        MsgPackConverter.convertToMsgPack(Map.of("bpmnElementType", "FUTURE_BPMN_ELEMENT"));
    final var current = RecordMetadata.CURRENT_BROKER_VERSION;
    final var newerPatch =
        new VersionInfo(
            current.getMajorVersion(), current.getMinorVersion(), current.getPatchVersion() + 1);
    final var newerBrokerMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.PROCESS_INSTANCE)
                .intent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .brokerVersion(newerPatch));
    final var newerRecords =
        LogRecordReader.readAll(
            PARTITION_ID, RawLogRecord.readFrom(singleRecord(newerBrokerMeta, piVal)));
    assertThat(newerRecords)
        .containsExactly(
            new LogRecord.Unknown(
                PARTITION_ID,
                1L,
                -1L,
                1L,
                10L,
                RecordType.EVENT,
                ValueType.PROCESS_INSTANCE.value(),
                ProcessInstanceIntent.ELEMENT_ACTIVATED.value(),
                newerPatch.toString(),
                new UnsafeBuffer(piVal),
                LogRecord.Unknown.Reason.UNKNOWN_ENUM_VALUE));

    assertThat(((LogRecord.Unknown) newerRecords.getFirst()).asMap())
        .containsEntry("bpmnElementType", "FUTURE_BPMN_ELEMENT");

    // 3. Unrecognized enum literal from the same (or older) broker fails as malformed
    final var sameBrokerMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.PROCESS_INSTANCE)
                .intent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .brokerVersion(current));
    try (var reader =
        LogRecordReader.open(
            PARTITION_ID, RawLogRecord.readFrom(singleRecord(sameBrokerMeta, piVal)))) {
      final var view = reader.next();
      assertThat(view).isNotNull();
      assertThat(view.asMap()).containsEntry("bpmnElementType", "FUTURE_BPMN_ELEMENT");
      assertThatThrownBy(view::decode)
          .isInstanceOf(MalformedLogEntryException.class)
          .hasMessageContaining("PROCESS_INSTANCE")
          .hasMessageContaining("offset %d", piVal.length)
          .hasMessageNotContaining("FUTURE_BPMN_ELEMENT")
          .hasNoCause();
    }

    // 4. Genuine MsgPack corruption or non-enum schema mismatch from a newer broker still fails
    // as malformed (not Unknown)
    final var corruptVal = new byte[] {(byte) 0xDE, 0x00};
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID, RawLogRecord.readFrom(singleRecord(newerBrokerMeta, corruptVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasNoCause();

    final var wrongFieldTypeVal = MsgPackConverter.convertToMsgPack(Map.of("bpmnElementType", 123));
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(newerBrokerMeta, wrongFieldTypeVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasNoCause();

    // 5. Unknown enum from a newer broker combined with truncated MsgPack (e.g. 2-entry map missing
    // its second entry, or truncated final string) fails as malformed rather than Unknown
    final var truncatedTwoEntryMap = piVal.clone();
    truncatedTwoEntryMap[0] = (byte) 0x82; // declare 2 map entries, only 1 is present
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(newerBrokerMeta, truncatedTwoEntryMap))))
        .isInstanceOf(MalformedLogEntryException.class);

    final var truncatedFinalValue = new byte[piVal.length + 4];
    System.arraycopy(piVal, 0, truncatedFinalValue, 0, piVal.length);
    truncatedFinalValue[0] = (byte) 0x82; // 2 entries
    truncatedFinalValue[piVal.length] = (byte) 0xA1; // fixstr(1) key "x"
    truncatedFinalValue[piVal.length + 1] = 'x';
    truncatedFinalValue[piVal.length + 2] = (byte) 0xA5; // fixstr(5) value, only 1 byte present
    truncatedFinalValue[piVal.length + 3] = 'y';
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(newerBrokerMeta, truncatedFinalValue))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage(
            "Failed to decode MsgPack record value of %d bytes at position 1",
            truncatedFinalValue.length)
        .hasNoCause();

    // 6. Unknown enum from a newer broker with trailing garbage bytes fails as malformed
    final var trailingBytesVal = new byte[piVal.length + 1];
    System.arraycopy(piVal, 0, trailingBytesVal, 0, piVal.length);
    trailingBytesVal[piVal.length] = 0x01;
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(newerBrokerMeta, trailingBytesVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("Expected complete MsgPack record value");

    // 7. Unknown enum from a newer broker with corrupt authorization fails as malformed
    final var newerMetaWithCorruptAuth =
        encodeV11MetadataWithCustomVarData(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.PROCESS_INSTANCE)
                .intent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .brokerVersion(newerPatch),
            new byte[0],
            new byte[] {(byte) 0xFF, 0x01},
            new byte[0],
            new byte[0]);
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(newerMetaWithCorruptAuth, piVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasCauseInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldCompareBrokerVersionsForNewerEnumFallback() {
    final var reader = new VersionInfo(8, 11, 2);

    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(9, 0, 0), reader)).isTrue();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(8, 12, 0), reader)).isTrue();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(8, 11, 3), reader)).isTrue();

    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(8, 11, 2), reader)).isFalse();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(8, 11, 1), reader)).isFalse();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(8, 10, 9), reader)).isFalse();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(7, 99, 99), reader)).isFalse();
    assertThat(LogRecordReader.isNewerBrokerVersion(VersionInfo.UNKNOWN, reader)).isFalse();
    assertThat(LogRecordReader.isNewerBrokerVersion(new VersionInfo(9, 0, 0), VersionInfo.UNKNOWN))
        .isFalse();
  }

  @Test
  void shouldExposeRawLogRecordForKnownAndUnknownRecords() {
    // given: one known record with an additive MsgPack property, and one unknown record
    final var variable = new Variable(1, -1, 10, "a", "1");
    final var baseMap = encodeValue(variable.record());
    final var extraMap = MsgPackConverter.convertToMsgPack(Map.of("futureField", 123));
    final var extendedVal = new byte[baseMap.length + extraMap.length - 1];
    System.arraycopy(baseMap, 0, extendedVal, 0, baseMap.length);
    extendedVal[0] = (byte) (baseMap[0] + 1);
    System.arraycopy(extraMap, 1, extendedVal, baseMap.length, extraMap.length - 1);

    final var knownMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED));
    final var unknownMeta = extendMetadataToV99(UNKNOWN_VALUE_TYPE);
    final var unknownVal = new byte[] {(byte) 0xFF, 0x02, 0x03};

    final var buffer = new ExpandableArrayBuffer();
    int off = writeRawRecord(buffer, 0, 1, -1, 1, 10, knownMeta, extendedVal);
    off += writeRawRecord(buffer, off, 2, 1, 2, 20, unknownMeta, unknownVal);
    final var appData = new UnsafeBuffer(buffer, 0, off);

    // when / then
    try (var reader = LogRecordReader.open(PARTITION_ID, RawLogRecord.readFrom(appData))) {
      final var first = reader.next();
      assertThat(first).isNotNull();
      assertThat(first.isKnownValueType()).isTrue();
      assertThat(
              copySlice(
                  first.raw().metadataBuffer(),
                  first.raw().metadataOffset(),
                  first.raw().metadataLength()))
          .isEqualTo(knownMeta);
      assertThat(
              copySlice(
                  first.raw().valueBuffer(), first.raw().valueOffset(), first.raw().valueLength()))
          .isEqualTo(extendedVal);
      assertThat(first.asMap()).containsEntry("futureField", 123);
      assertThat(first.decode()).isInstanceOf(LogRecord.Known.class);

      final var second = reader.next();
      assertThat(second).isNotNull();
      assertThat(second.isKnownValueType()).isFalse();
      assertThat(
              copySlice(
                  second.raw().metadataBuffer(),
                  second.raw().metadataOffset(),
                  second.raw().metadataLength()))
          .isEqualTo(unknownMeta);
      assertThat(
              copySlice(
                  second.raw().valueBuffer(),
                  second.raw().valueOffset(),
                  second.raw().valueLength()))
          .isEqualTo(unknownVal);
      assertThat(second.decode()).isInstanceOf(LogRecord.Unknown.class);

      assertThat(reader.next()).isNull();
    }
  }

  @Test
  void shouldValidateValueSliceBoundsOnNextBeforeRawAccess() {
    final var meta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED));
    final var badRecord =
        new StubRawLogRecord(
            new UnsafeBuffer(meta), 0, meta.length, new UnsafeBuffer(new byte[2]), 1, 2);
    final RawLogRecordCursor<RuntimeException> cursor =
        new RawLogRecordCursor<>() {
          private boolean delivered;

          @Override
          public @Nullable RawLogRecord next() {
            if (delivered) {
              return null;
            }
            delivered = true;
            return badRecord;
          }

          @Override
          public void close() {}
        };

    try (var reader = LogRecordReader.open(PARTITION_ID, cursor)) {
      assertThatThrownBy(reader::next)
          .isInstanceOf(MalformedLogEntryException.class)
          .hasMessageContaining("record value");
    }
  }

  private static byte[] copySlice(final DirectBuffer buffer, final int offset, final int length) {
    final var bytes = new byte[length];
    buffer.getBytes(offset, bytes);
    return bytes;
  }

  @Test
  void shouldRejectCorruptAuthorizationOrAgentMsgPackWithoutLargeAllocation() {
    final var validVal = encodeValue(new Variable(1, -1, 10, "a", "1").record());

    // 1. Corrupt authorization with ARRAY32 count = Integer.MAX_VALUE inside a tiny claims buffer
    // must fail cleanly before preallocating an ArrayList
    final var keyBytes = "authorized_tenants".getBytes(StandardCharsets.UTF_8);
    // fixmap(1) + fixstr(18) + "authorized_tenants" + array32(0xDD) + Integer.MAX_VALUE (BE)
    final var maliciousClaims = new byte[1 + 1 + keyBytes.length + 1 + 4];
    maliciousClaims[0] = (byte) 0x81;
    maliciousClaims[1] = (byte) (0xA0 | keyBytes.length);
    System.arraycopy(keyBytes, 0, maliciousClaims, 2, keyBytes.length);
    final int arrOff = 2 + keyBytes.length;
    maliciousClaims[arrOff] = (byte) 0xDD;
    maliciousClaims[arrOff + 1] = 0x7F;
    maliciousClaims[arrOff + 2] = (byte) 0xFF;
    maliciousClaims[arrOff + 3] = (byte) 0xFF;
    maliciousClaims[arrOff + 4] = (byte) 0xFF;

    final var maliciousAuth =
        MsgPackConverter.convertToMsgPack(
            Map.of("format", "PREAUTHORIZED", "claims", maliciousClaims));

    final var metaWithMaliciousAuth =
        encodeV11MetadataWithCustomVarData(new byte[0], maliciousAuth, new byte[0], new byte[0]);
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(metaWithMaliciousAuth, validVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Expected string array of 2147483647 elements");

    // 2. Corrupt agent MsgPack inside valid SBE varData bounds
    final var metaWithCorruptAgent =
        encodeV11MetadataWithCustomVarData(
            new byte[0], new byte[0], new byte[] {(byte) 0xFF, 0x01}, new byte[0]);
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(metaWithCorruptAgent, validVal))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasCauseInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldPlugCustomIOExceptionCursorWithEarlyBreakCloseAndSingleReusedView()
      throws IOException {
    // given: multi-entry pull cursor simulating a streaming .seg reader (throws checked
    // IOException)
    final var entry1 =
        encodeApplicationEntry(
            1L,
            10L,
            11L,
            applicationData(
                List.of(new Variable(1, -1, 10, "a", "1"), new Variable(2, 10, 20, "b", "2")),
                10L));
    final var entry2 =
        encodeApplicationEntry(
            1L,
            12L,
            13L,
            applicationData(
                List.of(new Variable(3, -1, 30, "c", "3"), new Variable(4, 12, 40, "d", "4")),
                12L));
    final var entries = List.of(entry1, entry2);

    // when: readAll reads both entries cleanly and closes the underlying cursor once
    final var allCursor = new SegmentLikeCursor(entries);
    final var all = LogRecordReader.readAll(PARTITION_ID, allCursor);
    assertThat(all).extracting(LogRecord::position).containsExactly(10L, 11L, 12L, 13L);
    assertThat(allCursor.entriesRead).hasValue(2);
    assertThat(allCursor.closeCount).hasValue(1);

    // when: break at position 11 -> never reads entry 2, reuses the same LogRecordView instance,
    // closes once (even if close() is called again), and next() after close() returns null
    final var earlyCursor = new SegmentLikeCursor(entries);
    final var seenViews = new ArrayList<LogRecordView>();
    final var decoded = new ArrayList<LogRecord>();
    final LogRecordReader<IOException> reader = LogRecordReader.open(PARTITION_ID, earlyCursor);
    try (reader) {
      for (LogRecordView view; (view = reader.next()) != null; ) {
        seenViews.add(view);
        decoded.add(view.decode());
        if (view.position() == 11L) {
          break;
        }
      }
    }
    reader.close();

    assertThat(earlyCursor.entriesRead).hasValue(1);
    assertThat(earlyCursor.closeCount).hasValue(1);
    assertThat(reader.next()).isNull();
    assertThat(decoded).extracting(LogRecord::position).containsExactly(10L, 11L);
    assertThat(seenViews).hasSize(2);
    assertThat(seenViews.get(0)).isSameAs(seenViews.get(1));

    // and checked IOException propagates natively without wrapping
    final RawLogRecordCursor<IOException> failingCursor =
        () -> {
          throw new IOException("truncated zstd stream");
        };
    assertThatThrownBy(() -> LogRecordReader.readAll(PARTITION_ID, failingCursor))
        .isInstanceOf(IOException.class)
        .hasMessage("truncated zstd stream");
  }

  @Test
  void shouldRejectMetadataTooShortForHeaderOrBlock() {
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(singleRecord(new byte[7], new byte[] {0x01}))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("metadata header");

    // Block claiming more bytes than metadataLength is rejected
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID,
                    RawLogRecord.readFrom(
                        singleRecord(rawMetadata(11, 58, 40, -1), new byte[] {0x01}))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("metadata block of 58 bytes to fit 40 metadata bytes");
  }

  @Test
  void shouldRejectMetadataBlockShorterThanVersion3Fields() {
    // given: a v3+ header whose block cannot hold the v3 fixed fields (32 bytes), so the view's
    // accessors would otherwise read the following bytes as recordType, valueType, or brokerVersion
    for (final int blockLength : new int[] {0, 31}) {
      final var meta = rawMetadata(11, blockLength, 8 + 58 + 16, ValueType.VARIABLE.value());

      // when
      final var reader =
          LogRecordReader.open(
              PARTITION_ID, RawLogRecord.readFrom(singleRecord(meta, new byte[] {0x01})));

      // then
      assertThatThrownBy(reader::next)
          .as("metadata block length %d", blockLength)
          .isInstanceOf(MalformedLogEntryException.class)
          .hasMessage(
              "Expected record metadata block of at least 32 bytes, but got %d bytes", blockLength);
    }
  }

  @Test
  void shouldRejectMetadataWithWrongSchemaOrTemplate() {
    final var meta = encodeMetadata(new RecordMetadata().valueType(ValueType.VARIABLE));
    final var wrongSchema = meta.clone();
    wrongSchema[4] = 99;
    final var wrongTemplate = meta.clone();
    wrongTemplate[2] = 1;

    for (final var bad : List.of(wrongSchema, wrongTemplate)) {
      assertThatThrownBy(
              () ->
                  LogRecordReader.readAll(
                      PARTITION_ID, RawLogRecord.readFrom(singleRecord(bad, new byte[] {0x01}))))
          .isInstanceOf(MalformedLogEntryException.class)
          .hasMessageContaining("schema 0, template 200");
    }
  }

  @Test
  void shouldRejectEveryTruncationOfRecordMetadata() {
    final var validMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.COMMAND_REJECTION)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED)
                .rejectionReason("reason")
                .authorization(AuthInfo.ofClaims(Map.of("authorized_username", "alice")))
                .requestToolName("tool"));
    final var validVal = encodeValue(new Variable(1, -1, 10, "a", "1").record());

    for (int len = 0; len < validMeta.length; len++) {
      final var truncatedMeta = new byte[len];
      System.arraycopy(validMeta, 0, truncatedMeta, 0, len);
      try (var cursor = RawLogRecord.readFrom(singleRecord(truncatedMeta, validVal))) {
        final var raw = cursor.next();
        assertThat(raw).isNotNull();
        assertThatThrownBy(() -> LogRecordReader.asMap(raw))
            .as("truncated RecordMetadata length %d/%d", len, validMeta.length)
            .isInstanceOf(MalformedLogEntryException.class);
      }
      assertThatThrownBy(
              () ->
                  LogRecordReader.readAll(
                      PARTITION_ID, RawLogRecord.readFrom(singleRecord(truncatedMeta, validVal))))
          .as("truncated RecordMetadata length %d/%d", len, validMeta.length)
          .isInstanceOf(MalformedLogEntryException.class);
    }
  }

  private static byte[] rawMetadata(
      final int version, final int blockLength, final int totalLength, final int rawValueType) {
    final var bytes = new byte[totalLength];
    final var buf = new UnsafeBuffer(bytes);
    buf.putShort(0, (short) blockLength, LITTLE_ENDIAN);
    buf.putShort(2, (short) RecordMetadataDecoder.TEMPLATE_ID, LITTLE_ENDIAN);
    buf.putShort(4, (short) RecordMetadataDecoder.SCHEMA_ID, LITTLE_ENDIAN);
    buf.putShort(6, (short) version, LITTLE_ENDIAN);
    if (rawValueType >= 0) {
      buf.putByte(8 + RecordMetadataDecoder.valueTypeEncodingOffset(), (byte) rawValueType);
    }
    return bytes;
  }

  private static DirectBuffer singleRecord(final byte[] meta, final byte[] value) {
    final var buf = new ExpandableArrayBuffer();
    final int len = writeRawRecord(buf, 0, 1, -1, 1, 10, meta, value);
    return new UnsafeBuffer(buf, 0, len);
  }

  @Test
  void shouldRejectNonMapEmbeddedCommandWhileDecodingParent() {
    // given
    final var metadata =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.BUFFERED_COMMAND)
                .intent(BufferedCommandIntent.BUFFERED));
    final var value =
        MsgPackConverter.convertToMsgPack(Map.of("valueType", "JOB", "commandValue", 42));
    final var record = singleRecord(metadata, value);

    // when / then
    assertThatThrownBy(() -> LogRecordReader.readAll(PARTITION_ID, RawLogRecord.readFrom(record)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("BUFFERED_COMMAND")
        .hasMessageContaining("byte offset");
  }

  @Test
  void shouldRejectEmptyRecordValueAndCorruptedMsgPackAndInvalidSlices() {
    final var meta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED));

    // Empty (0-byte) value
    final var buf1 = new ExpandableArrayBuffer();
    final int len1 = writeRawRecord(buf1, 0, 1, -1, 1, 10, meta, new byte[0]);
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID, RawLogRecord.readFrom(new UnsafeBuffer(buf1, 0, len1))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("non-empty record value");

    // Corrupted MsgPack value
    final var buf2 = new ExpandableArrayBuffer();
    final int len2 = writeRawRecord(buf2, 0, 1, -1, 1, 10, meta, new byte[] {(byte) 0xDE, 0x00});
    assertThatThrownBy(
            () ->
                LogRecordReader.readAll(
                    PARTITION_ID, RawLogRecord.readFrom(new UnsafeBuffer(buf2, 0, len2))))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasNoCause();

    // Invalid slice bounds directly on decode(partitionId, RawLogRecord)
    final var empty = new UnsafeBuffer(new byte[4]);
    assertThatThrownBy(
            () ->
                LogRecordReader.decode(
                    PARTITION_ID, new StubRawLogRecord(empty, -1, 2, empty, 0, 1)))
        .isInstanceOf(MalformedLogEntryException.class);
    assertThatThrownBy(
            () ->
                LogRecordReader.decode(
                    PARTITION_ID, new StubRawLogRecord(empty, 0, -1, empty, 0, 1)))
        .isInstanceOf(MalformedLogEntryException.class);
    assertThatThrownBy(
            () ->
                LogRecordReader.decode(
                    PARTITION_ID, new StubRawLogRecord(empty, 0, 10, empty, 0, 1)))
        .isInstanceOf(MalformedLogEntryException.class);
    assertThatThrownBy(
            () ->
                LogRecordReader.decode(
                    PARTITION_ID,
                    new StubRawLogRecord(new UnsafeBuffer(meta), 0, meta.length, empty, 2, 5)))
        .isInstanceOf(MalformedLogEntryException.class);
  }

  private static byte[] extendMetadataToV99(final int rawValueType) {
    final var baseMeta =
        encodeMetadata(
            new RecordMetadata()
                .recordType(RecordType.EVENT)
                .valueType(ValueType.VARIABLE)
                .intent(VariableIntent.CREATED)
                .brokerVersion(new VersionInfo(9, 0, 0)));
    baseMeta[
            MessageHeaderDecoder.ENCODED_LENGTH + RecordMetadataDecoder.valueTypeEncodingOffset()] =
        (byte) rawValueType;
    final int oldBlock = RecordMetadataDecoder.BLOCK_LENGTH;
    final int newBlock = 90;
    final int varDataLen = baseMeta.length - MessageHeaderDecoder.ENCODED_LENGTH - oldBlock;
    final var extended =
        new UnsafeBuffer(new byte[MessageHeaderDecoder.ENCODED_LENGTH + newBlock + varDataLen + 8]);
    extended.putShort(0, (short) newBlock, LITTLE_ENDIAN);
    extended.putShort(2, (short) RecordMetadataDecoder.TEMPLATE_ID, LITTLE_ENDIAN);
    extended.putShort(4, (short) RecordMetadataDecoder.SCHEMA_ID, LITTLE_ENDIAN);
    extended.putShort(6, (short) 99, LITTLE_ENDIAN);
    extended.putBytes(
        MessageHeaderDecoder.ENCODED_LENGTH,
        baseMeta,
        MessageHeaderDecoder.ENCODED_LENGTH,
        oldBlock);
    extended.putBytes(
        MessageHeaderDecoder.ENCODED_LENGTH + newBlock,
        baseMeta,
        MessageHeaderDecoder.ENCODED_LENGTH + oldBlock,
        varDataLen);
    final var metaBytes = new byte[extended.capacity()];
    extended.getBytes(0, metaBytes);
    return metaBytes;
  }

  private static byte[] encodeV11MetadataWithCustomVarData(
      final byte[] rejectionReason,
      final byte[] authorization,
      final byte[] agent,
      final byte[] toolName) {
    return encodeV11MetadataWithCustomVarData(
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED)
            .brokerVersion(new VersionInfo(8, 11, 0)),
        rejectionReason,
        authorization,
        agent,
        toolName);
  }

  private static byte[] encodeV11MetadataWithCustomVarData(
      final RecordMetadata baseMetadata,
      final byte[] rejectionReason,
      final byte[] authorization,
      final byte[] agent,
      final byte[] toolName) {
    final var baseMeta = encodeMetadata(baseMetadata);
    final int fixedLen = MessageHeaderDecoder.ENCODED_LENGTH + RecordMetadataDecoder.BLOCK_LENGTH;
    final int totalLen =
        fixedLen
            + 4
            + rejectionReason.length
            + 4
            + authorization.length
            + 4
            + agent.length
            + 4
            + toolName.length;
    final var out = new byte[totalLen];
    final var buf = new UnsafeBuffer(out);
    buf.putBytes(0, baseMeta, 0, fixedLen);
    // v11 has exactly these four var-data fields; v12 appends traceContext
    buf.putShort(6, (short) 11, LITTLE_ENDIAN);
    int pos = fixedLen;
    for (final var field : List.of(rejectionReason, authorization, agent, toolName)) {
      buf.putInt(pos, field.length, LITTLE_ENDIAN);
      pos += 4;
      buf.putBytes(pos, field);
      pos += field.length;
    }
    return out;
  }

  private static List<String> json(final List<LogRecord> records) {
    return records.stream().map(record -> ((LogRecord.Known) record).record().toJson()).toList();
  }

  @Provide
  Arbitrary<List<Variable>> variables() {
    final var variable =
        Combinators.combine(
                Arbitraries.longs().greaterOrEqual(0),
                Arbitraries.longs().between(-1, Long.MAX_VALUE / 2),
                Arbitraries.longs().between(0, Long.MAX_VALUE / 2),
                Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(20),
                Arbitraries.strings().ofMaxLength(200))
            .as(Variable::new);
    return variable.list().ofMinSize(1).ofMaxSize(20);
  }

  private static byte[] encodeV3EventMetadata(final int rawValueType, final int rawIntent) {
    final int v3BlockLength = 32;
    // header (8) + v3 block (32) + rejectionReason length prefix (4, value 0)
    final var bytes = new byte[MessageHeaderDecoder.ENCODED_LENGTH + v3BlockLength + 4];
    final var buf = new UnsafeBuffer(bytes);
    buf.putShort(0, (short) v3BlockLength, LITTLE_ENDIAN);
    buf.putShort(2, (short) RecordMetadataDecoder.TEMPLATE_ID, LITTLE_ENDIAN);
    buf.putShort(4, (short) RecordMetadataDecoder.SCHEMA_ID, LITTLE_ENDIAN);
    buf.putShort(6, (short) 3, LITTLE_ENDIAN);
    final int b = MessageHeaderDecoder.ENCODED_LENGTH;
    buf.putByte(
        b + RecordMetadataDecoder.recordTypeEncodingOffset(), (byte) RecordType.EVENT.value());
    buf.putByte(b + RecordMetadataDecoder.valueTypeEncodingOffset(), (byte) rawValueType);
    buf.putByte(b + RecordMetadataDecoder.intentEncodingOffset(), (byte) rawIntent);
    final int vOff = b + RecordMetadataDecoder.brokerVersionEncodingOffset();
    buf.putInt(vOff, 8, LITTLE_ENDIAN);
    buf.putInt(vOff + 4, 3, LITTLE_ENDIAN);
    buf.putInt(vOff + 8, 2, LITTLE_ENDIAN);
    buf.putByte(
        b + RecordMetadataDecoder.rejectionTypeEncodingOffset(),
        (byte) RejectionType.NULL_VAL.value());
    return bytes;
  }

  private static byte[] encodeMetadata(final RecordMetadata metadata) {
    final var buf = new ExpandableArrayBuffer();
    final int len = metadata.write(buf, 0);
    final var bytes = new byte[len];
    buf.getBytes(0, bytes);
    return bytes;
  }

  private static byte[] encodeValue(
      final io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue value) {
    final var buf = new ExpandableArrayBuffer();
    final int len = value.write(buf, 0);
    final var bytes = new byte[len];
    buf.getBytes(0, bytes);
    return bytes;
  }

  private static int writeRawRecord(
      final MutableDirectBuffer buffer,
      final int offset,
      final long position,
      final long sourceEventPosition,
      final long key,
      final long timestamp,
      final byte[] metadataBytes,
      final byte[] valueBytes) {
    final int message = DataFrameDescriptor.messageOffset(offset);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.skipProcessing(buffer, message, false);
    LogEntryDescriptor.zeroReserved(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, sourceEventPosition);
    LogEntryDescriptor.setKey(buffer, message, key);
    LogEntryDescriptor.setTimestamp(buffer, message, timestamp);
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataBytes.length);
    buffer.putBytes(LogEntryDescriptor.metadataOffset(message), metadataBytes);
    buffer.putBytes(LogEntryDescriptor.valueOffset(message, metadataBytes.length), valueBytes);
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataBytes.length) + valueBytes.length);
    DataFrameDescriptor.write(buffer, offset, framedLength);
    final int aligned = DataFrameDescriptor.alignedLength(framedLength);
    buffer.checkLimit(offset + aligned);
    return aligned;
  }

  private static MutableDirectBuffer applicationData(
      final List<Variable> variables, final long firstPosition) {
    final var buffer = new ExpandableArrayBuffer();
    int offset = 0;
    for (int i = 0; i < variables.size(); i++) {
      final var variable = variables.get(i);
      final var metadata =
          new RecordMetadata()
              .recordType(RecordType.EVENT)
              .valueType(ValueType.VARIABLE)
              .intent(VariableIntent.CREATED);
      offset +=
          writeRawRecord(
              buffer,
              offset,
              firstPosition + i,
              variable.sourceEventPosition(),
              variable.key(),
              variable.timestamp(),
              encodeMetadata(metadata),
              encodeValue(variable.record()));
    }
    return new UnsafeBuffer(buffer, 0, offset);
  }

  private static MutableDirectBuffer encodeJournalRecord(
      final long index, final long asqn, final DirectBuffer raftEntry) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var encoder = new RecordDataEncoder();
    encoder
        .wrapAndApplyHeader(buffer, 0, header)
        .index(index)
        .asqn(asqn)
        .putData(raftEntry, 0, raftEntry.capacity());
    return new UnsafeBuffer(buffer, 0, header.encodedLength() + encoder.encodedLength());
  }

  private static MutableDirectBuffer encodeApplicationEntry(
      final long term,
      final long lowestAsqn,
      final long highestAsqn,
      final DirectBuffer applicationData) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(term).type(EntryType.ApplicationEntry);
    final int appOffset = header.encodedLength() + raftEncoder.encodedLength();
    final var appEncoder = new ApplicationEntryEncoder();
    appEncoder
        .wrapAndApplyHeader(buffer, appOffset, header)
        .lowestAsqn(lowestAsqn)
        .highestAsqn(highestAsqn)
        .putApplicationData(applicationData, 0, applicationData.capacity());
    return new UnsafeBuffer(
        buffer, 0, appOffset + header.encodedLength() + appEncoder.encodedLength());
  }

  private static MutableDirectBuffer encodeConfigurationEntry() {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(2L).type(EntryType.ConfigurationEntry);
    final int cfgOffset = header.encodedLength() + raftEncoder.encodedLength();
    final var cfgEncoder = new ConfigurationEntryEncoder();
    cfgEncoder.wrapAndApplyHeader(buffer, cfgOffset, header).timestamp(1000L);
    final var id = "0".getBytes(StandardCharsets.UTF_8);
    cfgEncoder
        .newMembersCount(1)
        .next()
        .type(MemberType.ACTIVE)
        .updated(1000L)
        .putMemberId(id, 0, id.length);
    cfgEncoder.oldMembersCount(0);
    cfgEncoder.fencedCount(0);
    return new UnsafeBuffer(
        buffer, 0, cfgOffset + header.encodedLength() + cfgEncoder.encodedLength());
  }

  private static MutableDirectBuffer encodeInitialEntry() {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.atomix.raft.storage.serializer.MessageHeaderEncoder();
    final var raftEncoder = new RaftLogEntryEncoder();
    raftEncoder.wrapAndApplyHeader(buffer, 0, header).term(2L).type(EntryType.InitialEntry);
    return new UnsafeBuffer(buffer, 0, header.encodedLength() + raftEncoder.encodedLength());
  }

  private static DirectBuffer wrapString(final String value) {
    return new UnsafeBuffer(value.getBytes(StandardCharsets.UTF_8));
  }

  private static final class SegmentLikeCursor implements RawLogRecordCursor<IOException> {

    private final List<MutableDirectBuffer> entries;
    private final AtomicInteger entriesRead = new AtomicInteger();
    private final AtomicInteger closeCount = new AtomicInteger();
    private int entryIndex;
    private @Nullable RawLogRecordCursor<RuntimeException> inner;

    SegmentLikeCursor(final List<MutableDirectBuffer> entries) {
      this.entries = entries;
    }

    @Override
    public @Nullable RawLogRecord next() {
      while (true) {
        if (inner != null) {
          final var record = inner.next();
          if (record != null) {
            return record;
          }
          inner.close();
          inner = null;
        }
        if (entryIndex >= entries.size()) {
          return null;
        }
        entriesRead.incrementAndGet();
        inner = RaftEntry.readFrom(entries.get(entryIndex++)).records();
      }
    }

    @Override
    public void close() {
      closeCount.incrementAndGet();
      if (inner != null) {
        inner.close();
        inner = null;
      }
    }
  }

  record StubRawLogRecord(
      DirectBuffer metadataBuffer,
      int metadataOffset,
      int metadataLength,
      DirectBuffer valueBuffer,
      int valueOffset,
      int valueLength)
      implements RawLogRecord {

    @Override
    public short version() {
      return 1;
    }

    @Override
    public boolean shouldSkipProcessing() {
      return false;
    }

    @Override
    public long position() {
      return 1L;
    }

    @Override
    public long sourceRecordPosition() {
      return -1L;
    }

    @Override
    public long key() {
      return 1L;
    }

    @Override
    public long timestamp() {
      return 10L;
    }
  }

  record Variable(long key, long sourceEventPosition, long timestamp, String name, String value) {

    VariableRecord record() {
      return new VariableRecord()
          .setName(wrapString(name))
          .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack('"' + escape(value) + '"')))
          .setScopeKey(key)
          .setProcessInstanceKey(key)
          .setProcessDefinitionKey(key)
          .setBpmnProcessId(wrapString("process"));
    }

    private static String escape(final String value) {
      final var escaped = new StringBuilder();
      for (final char c : value.toCharArray()) {
        if (c == '"' || c == '\\' || c < 0x20) {
          escaped.append("\\u%04x".formatted((int) c));
        } else {
          escaped.append(c);
        }
      }
      return escaped.toString();
    }
  }
}

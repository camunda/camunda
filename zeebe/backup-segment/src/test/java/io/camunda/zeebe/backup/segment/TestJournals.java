/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MemberType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/** Builds deterministic journal entries holding real Raft entries and log stream records. */
final class TestJournals {

  static final LogId LOG_ID = new LogId("cluster a/ü", "tenant", 3);
  static final UUID HISTORY = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e");

  private TestJournals() {}

  /**
   * Builds one journal entry per count: {@code 0} produces a non-application entry (alternating
   * {@code InitialEntry} and {@code ConfigurationEntry}); positive counts produce an {@code
   * ApplicationEntry} carrying that many variable records.
   */
  static List<BackupSegmentEntry> journal(
      final List<Integer> recordCounts, final long firstIndex, final long firstPosition) {
    final var entries = new ArrayList<BackupSegmentEntry>(recordCounts.size());
    long position = firstPosition;
    for (int i = 0; i < recordCounts.size(); i++) {
      final int count = recordCounts.get(i);
      final long index = firstIndex + i;
      final byte[] raftEntry;
      if (count == 0) {
        raftEntry = (i % 2 == 0) ? initialEntry() : configurationEntry(1_000L + index);
      } else {
        raftEntry =
            applicationEntry(position, position + count - 1, rawRecords(count, position, index));
      }
      entries.add(BackupSegmentEntry.create(index, count == 0 ? -1L : position, raftEntry));
      position += count;
    }
    return entries;
  }

  /** Builds a single application entry carrying one record with an explicit timestamp. */
  static BackupSegmentEntry entryWithTimestamp(
      final long index, final long position, final long timestamp) {
    final var appData = singleRawRecord(position, index, timestamp);
    return BackupSegmentEntry.create(
        index, position, applicationEntry(position, position, appData));
  }

  /**
   * Builds an application entry carrying {@code count} records from {@code position} that declares
   * {@code [lowestPosition, highestPosition]} as its own position bounds.
   */
  static BackupSegmentEntry entryDeclaringPositions(
      final long index,
      final long position,
      final int count,
      final long lowestPosition,
      final long highestPosition) {
    return BackupSegmentEntry.create(
        index,
        position,
        applicationEntry(lowestPosition, highestPosition, rawRecords(count, position, index)));
  }

  /**
   * Builds a valid application entry whose serialized {@code RecordData} exceeds {@code minBytes}.
   */
  static BackupSegmentEntry largeApplicationEntry(
      final long index, final long position, final int minBytes) {
    final var encodedValue =
        new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"" + "x".repeat(minBytes) + "\""));
    final var buffer = new ExpandableArrayBuffer(minBytes + 1024);
    final int end =
        writeVariableRecord(buffer, 0, position, index, 1_000 + position, 0, index, encodedValue);
    final var appData = new byte[end];
    buffer.getBytes(0, appData);
    return BackupSegmentEntry.create(
        index, position, applicationEntry(position, position, appData));
  }

  static byte[] write(
      final List<BackupSegmentEntry> entries,
      final BackupSegmentLevel level,
      final int maxFrameBytes)
      throws IOException {
    return write(entries, level, maxFrameBytes, Map.of());
  }

  static byte[] write(
      final List<BackupSegmentEntry> entries,
      final BackupSegmentLevel level,
      final int maxFrameBytes,
      final Map<Integer, byte[]> extraMetadata)
      throws IOException {
    final var out = new ByteArrayOutputStream();
    final var options =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(level)
            .withMaxFrameBytes(maxFrameBytes)
            .withExtraMetadata(extraMetadata);
    try (var writer = BackupSegmentWriter.open(out, LOG_ID, HISTORY, options)) {
      for (final var entry : entries) {
        writer.append(entry);
      }
      writer.finish();
    }
    return out.toByteArray();
  }

  /**
   * Encodes a minimal SBE {@code RecordData} with a custom schema version and extra block bytes.
   */
  static byte[] encodeCustomVersionRecordData(
      final long index,
      final long asqn,
      final byte[] raftData,
      final int schemaVersion,
      final int extraBlockBytes) {
    final int blockLength = 16 + extraBlockBytes;
    final int total = 8 + blockLength + 4 + raftData.length;
    final var buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) blockLength);
    buf.putShort((short) RecordDataEncoder.TEMPLATE_ID);
    buf.putShort((short) RecordDataEncoder.SCHEMA_ID);
    buf.putShort((short) schemaVersion);
    buf.putLong(index);
    buf.putLong(asqn);
    buf.put(new byte[extraBlockBytes]);
    buf.putInt(raftData.length);
    buf.put(raftData);
    return buf.array();
  }

  private static byte[] rawRecords(final int count, final long firstPosition, final long seed) {
    final var buffer = new ExpandableArrayBuffer();
    int offset = 0;
    for (int i = 0; i < count; i++) {
      offset =
          writeVariableRecord(
              buffer, offset, firstPosition + i, seed + i, 1_000 + firstPosition + i, i, seed);
    }
    final var bytes = new byte[offset];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static byte[] singleRawRecord(
      final long position, final long seed, final long timestamp) {
    final var buffer = new ExpandableArrayBuffer();
    final int end = writeVariableRecord(buffer, 0, position, seed, timestamp, 0, seed);
    final var bytes = new byte[end];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static int writeVariableRecord(
      final ExpandableArrayBuffer buffer,
      final int offset,
      final long position,
      final long key,
      final long timestamp,
      final int nameSuffix,
      final long seed) {
    return writeVariableRecord(
        buffer,
        offset,
        position,
        key,
        timestamp,
        nameSuffix,
        seed,
        new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"v" + seed + "\"")));
  }

  private static int writeVariableRecord(
      final ExpandableArrayBuffer buffer,
      final int offset,
      final long position,
      final long key,
      final long timestamp,
      final int nameSuffix,
      final long seed,
      final DirectBuffer encodedValue) {
    final var metadata =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED);
    final int message = DataFrameDescriptor.messageOffset(offset);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.skipProcessing(buffer, message, false);
    LogEntryDescriptor.zeroReserved(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, -1);
    LogEntryDescriptor.setKey(buffer, message, key);
    LogEntryDescriptor.setTimestamp(buffer, message, timestamp);
    final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
    final var value =
        new VariableRecord()
            .setName(utf8("name" + nameSuffix))
            .setValue(encodedValue)
            .setScopeKey(seed)
            .setProcessInstanceKey(seed)
            .setProcessDefinitionKey(seed)
            .setBpmnProcessId(utf8("process"));
    final int valueLength =
        value.write(buffer, LogEntryDescriptor.valueOffset(message, metadataLength));
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataLength) + valueLength);
    DataFrameDescriptor.write(buffer, offset, framedLength);
    return offset + DataFrameDescriptor.alignedLength(framedLength);
  }

  private static byte[] applicationEntry(
      final long lowestAsqn, final long highestAsqn, final byte[] applicationData) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(EntryType.ApplicationEntry);
    final int offset = header.encodedLength() + raft.encodedLength();
    final var application = new ApplicationEntryEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(ApplicationEntryEncoder.BLOCK_LENGTH)
        .templateId(ApplicationEntryEncoder.TEMPLATE_ID)
        .schemaId(ApplicationEntryEncoder.SCHEMA_ID)
        .version(ApplicationEntryEncoder.SCHEMA_VERSION);
    application
        .wrap(buffer, offset + header.encodedLength())
        .lowestAsqn(lowestAsqn)
        .highestAsqn(highestAsqn)
        .putApplicationData(applicationData, 0, applicationData.length);
    final int length = offset + header.encodedLength() + application.encodedLength();
    final var bytes = new byte[length];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  static byte[] initialEntry() {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(EntryType.InitialEntry);
    final var bytes = new byte[header.encodedLength() + raft.encodedLength()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static byte[] configurationEntry(final long timestamp) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(EntryType.ConfigurationEntry);
    final int offset = header.encodedLength() + raft.encodedLength();
    final var config = new ConfigurationEntryEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(ConfigurationEntryEncoder.BLOCK_LENGTH)
        .templateId(ConfigurationEntryEncoder.TEMPLATE_ID)
        .schemaId(ConfigurationEntryEncoder.SCHEMA_ID)
        .version(ConfigurationEntryEncoder.SCHEMA_VERSION);
    config.wrap(buffer, offset + header.encodedLength()).timestamp(timestamp);
    config.newMembersCount(1).next().type(MemberType.ACTIVE).updated(timestamp).memberId("0");
    config.oldMembersCount(0);
    config.fencedCount(0);
    final int length = offset + header.encodedLength() + config.encodedLength();
    final var bytes = new byte[length];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  /** Copies the next entry of {@code cursor}, or returns {@code null} if none remains. */
  static @Nullable BackupSegmentEntry nextCopy(final BackupSegmentEntryCursor cursor)
      throws IOException {
    final var entry = cursor.next();
    return entry == null ? null : entry.copy();
  }

  static byte[] bytes(final DirectBuffer buffer) {
    final var bytes = new byte[buffer.capacity()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static UnsafeBuffer utf8(final String s) {
    return new UnsafeBuffer(s.getBytes(StandardCharsets.UTF_8));
  }
}

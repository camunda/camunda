/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.nio.charset.StandardCharsets;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.zip.CRC32C;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/** Lightweight in-memory journal producing real SBE-encoded Raft/RecordData entries. */
final class FakeJournal {
  private final TreeMap<Long, BackupSegmentEntry> entries = new TreeMap<>();
  private long firstIndex = 1L;

  /** Returns a journal of application entries {@code first..last} at position {@code i}. */
  static FakeJournal withApplications(final long first, final long last) {
    return withApplications(first, last, 16);
  }

  static FakeJournal withApplications(final long first, final long last, final int padding) {
    final var journal = new FakeJournal();
    for (long i = first; i <= last; i++) {
      journal.appendApplication(i, i, i * 1_000L, padding);
    }
    return journal;
  }

  void appendApplications(final long first, final long last) {
    for (long i = first; i <= last; i++) {
      appendApplication(i, i, i * 1_000L);
    }
  }

  void appendApplication(final long index, final long position, final long timestamp) {
    appendApplication(index, position, timestamp, 16);
  }

  void appendApplication(
      final long index, final long position, final long timestamp, final int valuePadding) {
    final var metadata =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.VARIABLE)
            .intent(VariableIntent.CREATED);
    final String val = "\"" + "x".repeat(Math.max(1, valuePadding)) + "\"";
    final var value =
        new VariableRecord()
            .setName(new UnsafeBuffer("v".getBytes(StandardCharsets.UTF_8)))
            .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(val)))
            .setScopeKey(index)
            .setProcessInstanceKey(index)
            .setProcessDefinitionKey(index)
            .setBpmnProcessId(new UnsafeBuffer("proc".getBytes(StandardCharsets.UTF_8)));
    appendRecord(index, position, timestamp, metadata, value);
  }

  void appendRecord(
      final long index,
      final long position,
      final long timestamp,
      final BufferWriter metadata,
      final BufferWriter value) {
    final byte[] rawRecord = singleRawRecord(position, index, timestamp, metadata, value);
    final byte[] raftEntry = applicationEntry(position, position, rawRecord);
    entries.put(index, BackupSegmentEntry.create(index, position, raftEntry));
  }

  void appendInitial(final long index) {
    entries.put(index, BackupSegmentEntry.create(index, -1L, initialEntry()));
  }

  void compactBefore(final long newFirstIndex) {
    entries.headMap(newFirstIndex, false).clear();
    firstIndex = Math.max(firstIndex, newFirstIndex);
  }

  int entrySize(final long index) {
    return entries.get(index).serializedRecord().capacity();
  }

  DirectBuffer serializedRecord(final long index) {
    return entries.get(index).serializedRecord();
  }

  long firstIndex() {
    return entries.isEmpty() ? firstIndex : entries.firstKey();
  }

  JournalReader openReader() {
    return new Reader();
  }

  private static byte[] singleRawRecord(
      final long position,
      final long key,
      final long timestamp,
      final BufferWriter metadata,
      final BufferWriter value) {
    final var buffer = new ExpandableArrayBuffer();
    final int message = DataFrameDescriptor.messageOffset(0);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.skipProcessing(buffer, message, false);
    LogEntryDescriptor.zeroReserved(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, -1);
    LogEntryDescriptor.setKey(buffer, message, key);
    LogEntryDescriptor.setTimestamp(buffer, message, timestamp);
    final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
    final int valueLength =
        value.write(buffer, LogEntryDescriptor.valueOffset(message, metadataLength));
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataLength) + valueLength);
    DataFrameDescriptor.write(buffer, 0, framedLength);
    final byte[] bytes = new byte[DataFrameDescriptor.alignedLength(framedLength)];
    buffer.getBytes(0, bytes);
    return bytes;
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
    final byte[] bytes = new byte[offset + header.encodedLength() + application.encodedLength()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static byte[] initialEntry() {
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
    final byte[] bytes = new byte[header.encodedLength() + raft.encodedLength()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private final class Reader implements JournalReader {
    private long nextIndex = firstIndex();

    @Override
    public long seek(final long index) {
      nextIndex =
          entries.isEmpty()
              ? firstIndex
              : Math.max(entries.firstKey(), Math.min(index, entries.lastKey() + 1L));
      return nextIndex;
    }

    @Override
    public long seekToFirst() {
      nextIndex = firstIndex();
      return nextIndex;
    }

    @Override
    public long seekToLast() {
      nextIndex = entries.isEmpty() ? firstIndex : entries.lastKey();
      return nextIndex;
    }

    @Override
    public long seekToAsqn(final long asqn) {
      long found = firstIndex();
      for (final BackupSegmentEntry entry : entries.values()) {
        if (entry.asqn() >= 0L && entry.asqn() <= asqn) {
          found = entry.index();
        } else if (entry.asqn() > asqn) {
          break;
        }
      }
      nextIndex = found;
      return nextIndex;
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long getNextIndex() {
      return nextIndex;
    }

    @Override
    public long bytesUntilEnd() {
      return entries.tailMap(nextIndex, true).values().stream()
          .mapToLong(entry -> entry.serializedRecord().capacity())
          .sum();
    }

    @Override
    public boolean hasNext() {
      return entries.containsKey(nextIndex);
    }

    @Override
    public JournalRecord next() {
      final BackupSegmentEntry entry = entries.get(nextIndex);
      if (entry == null) {
        throw new NoSuchElementException("No entry at index " + nextIndex);
      }
      nextIndex++;
      return new FakeRecord(entry);
    }

    @Override
    public void close() {}
  }

  private record FakeRecord(BackupSegmentEntry entry) implements JournalRecord {
    @Override
    public long index() {
      return entry.index();
    }

    @Override
    public long asqn() {
      return entry.asqn();
    }

    @Override
    public long checksum() {
      final var bytes = new byte[size()];
      entry.serializedRecord().getBytes(0, bytes);
      final var crc = new CRC32C();
      crc.update(bytes);
      return crc.getValue();
    }

    @Override
    public DirectBuffer data() {
      return entry.data();
    }

    @Override
    public DirectBuffer serializedRecord() {
      return entry.serializedRecord();
    }

    @Override
    public int size() {
      return entry.serializedRecord().capacity();
    }
  }
}

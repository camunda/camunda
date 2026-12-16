/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MemberType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.record.RecordMetadataEncoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import org.agrona.ExpandableArrayBuffer;

/**
 * Builds serialized Raft entries as a journal holds them, which streaming backups verify when they
 * are read: application entries carrying log records, and configuration entries without records.
 * Records are checkpoint records unless typed otherwise, so a test may restore up to any of them
 * like up to a marker.
 */
public final class TestRaftEntries {

  private static final int VALUE_LENGTH = 8;

  private TestRaftEntries() {}

  /**
   * An application entry holding {@code records} checkpoint records from {@code firstPosition} on.
   */
  public static byte[] applicationEntry(final long firstPosition, final int records) {
    return applicationEntry(firstPosition, records, ValueType.CHECKPOINT);
  }

  /** An application entry holding {@code records} records of {@code valueType}. */
  public static byte[] applicationEntry(
      final long firstPosition, final int records, final ValueType valueType) {
    final var metadata = metadata(valueType);
    final var recordBuffer = new ExpandableArrayBuffer();
    int recordsLength = 0;
    for (int i = 0; i < records; i++) {
      recordsLength = writeRecord(recordBuffer, recordsLength, firstPosition + i, metadata);
    }

    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final int offset = writeRaftHeader(buffer, header, EntryType.ApplicationEntry);
    final var application = new ApplicationEntryEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(ApplicationEntryEncoder.BLOCK_LENGTH)
        .templateId(ApplicationEntryEncoder.TEMPLATE_ID)
        .schemaId(ApplicationEntryEncoder.SCHEMA_ID)
        .version(ApplicationEntryEncoder.SCHEMA_VERSION);
    application
        .wrap(buffer, offset + header.encodedLength())
        .lowestAsqn(firstPosition)
        .highestAsqn(firstPosition + records - 1)
        .putApplicationData(recordBuffer, 0, recordsLength);
    return copy(buffer, offset + header.encodedLength() + application.encodedLength());
  }

  /** A configuration entry, which holds no records. */
  public static byte[] configurationEntry() {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new MessageHeaderEncoder();
    final int offset = writeRaftHeader(buffer, header, EntryType.ConfigurationEntry);
    final var config = new ConfigurationEntryEncoder();
    header
        .wrap(buffer, offset)
        .blockLength(ConfigurationEntryEncoder.BLOCK_LENGTH)
        .templateId(ConfigurationEntryEncoder.TEMPLATE_ID)
        .schemaId(ConfigurationEntryEncoder.SCHEMA_ID)
        .version(ConfigurationEntryEncoder.SCHEMA_VERSION);
    config.wrap(buffer, offset + header.encodedLength()).timestamp(1);
    config.newMembersCount(1).next().type(MemberType.ACTIVE).updated(1).memberId("0");
    config.oldMembersCount(0);
    config.fencedCount(0);
    return copy(buffer, offset + header.encodedLength() + config.encodedLength());
  }

  private static int writeRaftHeader(
      final ExpandableArrayBuffer buffer, final MessageHeaderEncoder header, final EntryType type) {
    final var raft = new RaftLogEntryEncoder();
    header
        .wrap(buffer, 0)
        .blockLength(RaftLogEntryEncoder.BLOCK_LENGTH)
        .templateId(RaftLogEntryEncoder.TEMPLATE_ID)
        .schemaId(RaftLogEntryEncoder.SCHEMA_ID)
        .version(RaftLogEntryEncoder.SCHEMA_VERSION);
    raft.wrap(buffer, header.encodedLength()).term(1).type(type);
    return header.encodedLength() + raft.encodedLength();
  }

  /** Encodes the metadata of a command of {@code valueType}. */
  private static byte[] metadata(final ValueType valueType) {
    final var buffer = new ExpandableArrayBuffer();
    final var header = new io.camunda.zeebe.protocol.record.MessageHeaderEncoder();
    final var encoder =
        new RecordMetadataEncoder()
            .wrapAndApplyHeader(buffer, 0, header)
            .recordType(RecordType.COMMAND)
            .valueType(valueType)
            .putRejectionReason(new byte[0], 0, 0)
            .putAuthorization(new byte[0], 0, 0)
            .putAgent(new byte[0], 0, 0)
            .putRequestToolName(new byte[0], 0, 0)
            .putTraceContext(new byte[0], 0, 0);
    return copy(buffer, header.encodedLength() + encoder.encodedLength());
  }

  /** Writes a log record with {@code metadata}, whose value is filled with its position. */
  private static int writeRecord(
      final ExpandableArrayBuffer buffer,
      final int offset,
      final long position,
      final byte[] metadata) {
    final int message = DataFrameDescriptor.messageOffset(offset);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, -1);
    LogEntryDescriptor.setKey(buffer, message, position);
    LogEntryDescriptor.setTimestamp(buffer, message, 1_000 + position);
    LogEntryDescriptor.setMetadataLength(buffer, message, metadata.length);
    buffer.putBytes(LogEntryDescriptor.metadataOffset(message), metadata);
    buffer.putLong(LogEntryDescriptor.valueOffset(message, metadata.length), position);
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadata.length) + VALUE_LENGTH);
    DataFrameDescriptor.write(buffer, offset, framedLength);
    return offset + DataFrameDescriptor.alignedLength(framedLength);
  }

  private static byte[] copy(final ExpandableArrayBuffer buffer, final int length) {
    final var bytes = new byte[length];
    buffer.getBytes(0, bytes);
    return bytes;
  }
}

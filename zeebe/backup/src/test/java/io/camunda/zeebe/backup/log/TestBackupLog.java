/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.atomix.raft.storage.serializer.ApplicationEntryEncoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MessageHeaderEncoder;
import io.atomix.raft.storage.serializer.RaftLogEntryEncoder;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.log.format.framing.LogEntryDescriptor;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.CRC32C;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/** Builds streaming backup logs from real Raft entries holding log stream records. */
public final class TestBackupLog {

  public static final LogId LOG_ID = new LogId("cluster", "tenant", 1);

  /** When root histories were created; a fork is created later, after its fork index. */
  static final Instant HISTORY_CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");

  private static final int FOOTER_LENGTH = 79;
  private static final int FOOTER_TIMESTAMP_OFFSET = 48;
  private static final int FOOTER_BODY_LENGTH_OFFSET = 56;
  private static final int FOOTER_BODY_VERSION_OFFSET = 69;
  private static final int FOOTER_CRC_OFFSET = 70;

  private TestBackupLog() {}

  /**
   * Builds the entry at {@code index} holding {@code records} records from {@code firstPosition},
   * or a record-less Raft entry if {@code records} is 0. The {@code seed} makes the bytes differ
   * between histories, and {@code valueLength} pads each record's value.
   */
  public static BackupSegmentEntry entry(
      final long index,
      final long firstPosition,
      final int records,
      final long seed,
      final int valueLength) {
    if (records == 0) {
      return BackupSegmentEntry.create(index, -1, initialEntry());
    }
    final var buffer = new ExpandableArrayBuffer();
    int offset = 0;
    for (int i = 0; i < records; i++) {
      offset = writeRecord(buffer, offset, firstPosition + i, seed, valueLength);
    }
    final var applicationData = new byte[offset];
    buffer.getBytes(0, applicationData);
    return BackupSegmentEntry.create(
        index,
        firstPosition,
        applicationEntry(firstPosition, firstPosition + records - 1, applicationData));
  }

  static BackupSegmentEntry recordEntry(
      final long index,
      final long position,
      final BufferWriter metadata,
      final BufferWriter value) {
    final var buffer = new ExpandableArrayBuffer();
    final int message = DataFrameDescriptor.messageOffset(0);
    LogEntryDescriptor.setVersion(buffer, message);
    LogEntryDescriptor.skipProcessing(buffer, message, false);
    LogEntryDescriptor.zeroReserved(buffer, message);
    LogEntryDescriptor.setPosition(buffer, message, position);
    LogEntryDescriptor.setSourceEventPosition(buffer, message, -1);
    LogEntryDescriptor.setKey(buffer, message, index);
    LogEntryDescriptor.setTimestamp(buffer, message, 1_000 + position);
    final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
    final int valueLength =
        value.write(buffer, LogEntryDescriptor.valueOffset(message, metadataLength));
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataLength) + valueLength);
    DataFrameDescriptor.write(buffer, 0, framedLength);
    final var applicationData = new byte[DataFrameDescriptor.alignedLength(framedLength)];
    buffer.getBytes(0, applicationData);
    return BackupSegmentEntry.create(
        index, position, applicationEntry(position, position, applicationData));
  }

  /** Builds entries {@code [fromIndex, fromIndex + count)} with one record each. */
  public static List<BackupSegmentEntry> entries(
      final long fromIndex, final long firstPosition, final int count, final long seed) {
    final List<BackupSegmentEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      entries.add(entry(fromIndex + i, firstPosition + i, 1, seed, 8));
    }
    return entries;
  }

  static byte[] segment(
      final LogId logId,
      final UUID historyId,
      final List<BackupSegmentEntry> entries,
      final BackupSegmentWriter.Options options) {
    final var out = new ByteArrayOutputStream();
    try (var writer = BackupSegmentWriter.open(out, logId, historyId, options)) {
      for (final var entry : entries) {
        writer.append(entry);
      }
      writer.finish();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  static byte[] segment(final UUID historyId, final List<BackupSegmentEntry> entries) {
    return segment(LOG_ID, historyId, entries, BackupSegmentWriter.Options.DEFAULT);
  }

  /** Stores the entries as one object under a random key and returns the key. */
  public static String put(
      final ObjectStore store, final UUID historyId, final List<BackupSegmentEntry> entries) {
    return put(
        store,
        historyId,
        entries,
        BackupSegmentKey.random(LOG_ID, historyId, entries.getLast().index()).rand());
  }

  /** Stores the entries as one object under the key with the given random suffix. */
  public static String put(
      final ObjectStore store,
      final UUID historyId,
      final List<BackupSegmentEntry> entries,
      final String rand) {
    final var key = new BackupSegmentKey(LOG_ID, historyId, entries.getLast().index(), rand).key();
    store.put(key, segment(historyId, entries));
    return key;
  }

  static void putRoot(final ObjectStore store, final UUID historyId) {
    store.put(
        LOG_ID.historyManifestKey(historyId),
        HistoryManifest.root(historyId, LOG_ID.partitionId(), HISTORY_CREATED_AT).toJson());
  }

  /** Stores a fork of a log whose entries hold one record each, at the position of their index. */
  static void putFork(
      final ObjectStore store, final UUID historyId, final UUID parent, final long forkIndex) {
    putFork(store, historyId, parent, forkIndex, forkIndex);
  }

  static void putFork(
      final ObjectStore store,
      final UUID historyId,
      final UUID parent,
      final long forkIndex,
      final long forkPosition) {
    store.put(
        LOG_ID.historyManifestKey(historyId),
        HistoryManifest.fork(
                historyId,
                LOG_ID.partitionId(),
                parent,
                forkIndex,
                forkPosition,
                HISTORY_CREATED_AT.plusSeconds(forkIndex + 1))
            .toJson());
  }

  static void putSnapshot(
      final ObjectStore store,
      final String snapshotId,
      final long index,
      final long processedPosition,
      final Optional<UUID> historyId) {
    final var manifest =
        new SnapshotManifest(
            snapshotId,
            index,
            1,
            processedPosition,
            processedPosition,
            processedPosition,
            processedPosition,
            historyId,
            Instant.EPOCH,
            List.of());
    store.put(LOG_ID.snapshotManifestKey(snapshotId), manifest.toJson());
  }

  /** Rewrites the latest record timestamp in a segment's footer, keeping the footer CRC valid. */
  static byte[] withFooterTimestamp(final byte[] segment, final long latestRecordTimestamp) {
    return withFooterField(segment, FOOTER_TIMESTAMP_OFFSET, latestRecordTimestamp);
  }

  /**
   * Builds a segment carrying {@code secretBody} with a v1-shaped footer whose trailing {@code
   * formatVersion} byte is bumped to {@code 2}.
   */
  public static byte[] withUnsupportedFormatVersion(
      final byte[] validSegment, final byte[] secretBody) {
    final var result = new byte[secretBody.length + FOOTER_LENGTH];
    System.arraycopy(secretBody, 0, result, 0, secretBody.length);
    System.arraycopy(
        validSegment,
        validSegment.length - FOOTER_LENGTH,
        result,
        secretBody.length,
        FOOTER_LENGTH);
    result[result.length - 1] = 2;
    return result;
  }

  /**
   * Builds a segment carrying {@code secretBody} with a valid v1 tail and CRC32Cs whose {@code
   * bodyFormatVersion} is bumped to {@code 2}.
   */
  public static byte[] withUnsupportedBodyVersion(
      final byte[] validSegment, final byte[] secretBody) throws BackupSegmentException {
    final var footer = BackupSegmentFooter.decode(validSegment);
    final int oldBodyLength = Math.toIntExact(footer.bodyLength());
    final int tailLength = validSegment.length - oldBodyLength;
    final var result = new byte[secretBody.length + tailLength];
    System.arraycopy(secretBody, 0, result, 0, secretBody.length);
    System.arraycopy(validSegment, oldBodyLength, result, secretBody.length, tailLength);
    final int footerStart = result.length - FOOTER_LENGTH;
    ByteBuffer.wrap(result, footerStart + FOOTER_BODY_LENGTH_OFFSET, Long.BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putLong(secretBody.length);
    result[footerStart + FOOTER_BODY_VERSION_OFFSET] = 2;
    updateFooterCrc(result, footerStart);
    return result;
  }

  private static byte[] withFooterField(final byte[] segment, final int offset, final long value) {
    final var bytes = segment.clone();
    final int footerStart = bytes.length - FOOTER_LENGTH;
    ByteBuffer.wrap(bytes, footerStart + offset, Long.BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putLong(value);
    updateFooterCrc(bytes, footerStart);
    return bytes;
  }

  private static void updateFooterCrc(final byte[] segment, final int footerStart) {
    final var crc = new CRC32C();
    crc.update(segment, footerStart, FOOTER_CRC_OFFSET);
    ByteBuffer.wrap(segment, footerStart + FOOTER_CRC_OFFSET, Integer.BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt((int) crc.getValue());
  }

  /** Returns a consumer collecting copies of the streamed entries into {@code target}. */
  static Consumer<BackupSegmentEntryView> collectInto(final List<BackupSegmentEntry> target) {
    return entry -> target.add(entry.copy());
  }

  private static int writeRecord(
      final ExpandableArrayBuffer buffer,
      final int offset,
      final long position,
      final long seed,
      final int valueLength) {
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
    LogEntryDescriptor.setKey(buffer, message, seed * 1_000_000 + position);
    LogEntryDescriptor.setTimestamp(buffer, message, 1_000 + position);
    final int metadataLength = metadata.write(buffer, LogEntryDescriptor.metadataOffset(message));
    LogEntryDescriptor.setMetadataLength(buffer, message, metadataLength);
    final var value =
        new VariableRecord()
            .setName(utf8("v" + seed))
            .setValue(
                new UnsafeBuffer(
                    MsgPackConverter.convertToMsgPack(quotedValue(seed, position, valueLength))))
            .setScopeKey(seed)
            .setProcessInstanceKey(seed)
            .setProcessDefinitionKey(seed)
            .setBpmnProcessId(utf8("process"));
    final int valueLengthWritten =
        value.write(buffer, LogEntryDescriptor.valueOffset(message, metadataLength));
    final int framedLength =
        DataFrameDescriptor.framedLength(
            LogEntryDescriptor.headerLength(metadataLength) + valueLengthWritten);
    DataFrameDescriptor.write(buffer, offset, framedLength);
    return offset + DataFrameDescriptor.alignedLength(framedLength);
  }

  /** A pseudo-random hex string, so large values do not compress away. */
  private static String quotedValue(final long seed, final long position, final int length) {
    final var value = new StringBuilder(length + 2).append('"');
    long state = seed * 31 + position;
    while (value.length() < length + 1) {
      state = state * 6364136223846793005L + 1442695040888963407L;
      value.append(Long.toHexString(state >>> 1));
    }
    value.setLength(length + 1);
    return value.append('"').toString();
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
    final var bytes = new byte[header.encodedLength() + raft.encodedLength()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static UnsafeBuffer utf8(final String value) {
    return new UnsafeBuffer(value.getBytes(StandardCharsets.UTF_8));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter.RecordIndex;
import io.camunda.zeebe.backup.segment.IndexRange;
import io.camunda.zeebe.log.format.RaftEntryReader;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.MessageHeaderDecoder;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Optional segment metadata for counted, creation-time stamped CHECKPOINT.CREATED marker events.
 * Under {@link BackupSegmentMetadataKeys#MARKER_INDEX}, the metadata CRC covers a 28-byte
 * little-endian header (two inclusive i64 object indices, an i64 total marker count, and an i32 row
 * count) and at most 256 representative rows (four i64s and an i32 in {@link Marker} order). When
 * the total marker count equals the row count (including zero), the index holds every marker and
 * replaces scanning this object's body; otherwise readers scan the body.
 */
public final class MarkerIndex implements RecordIndex {
  private static final int HEADER_BYTES = 3 * Long.BYTES + Integer.BYTES;
  private static final int ROW_BYTES = 4 * Long.BYTES + Integer.BYTES;
  private static final int MAX_ROWS = 256;
  private static final int MAX_CHECKPOINT_BYTES = 64 * 1024;

  private final Decoder decoder = new Decoder();
  private final List<Marker> rows = new ArrayList<>();
  private long totalCount;
  private long stride = 1;
  private boolean incomplete;

  @Override
  public void onRecord(final long index, final RawLogRecord record) {
    if (incomplete) {
      return;
    }
    try {
      final var marker = decoder.decode(index, record);
      if (marker != null) {
        if ((totalCount & (stride - 1)) == 0) {
          if (rows.size() == MAX_ROWS) {
            compact();
          }
          rows.add(marker);
        }
        totalCount++;
      }
    } catch (final BackupLogException unavailable) {
      // A record we cannot interpret must not prevent verbatim upload or yield a partial index.
      incomplete = true;
    }
  }

  @Override
  public Map<Integer, byte[]> finish(final IndexRange indices) {
    if (incomplete) {
      return Map.of();
    }
    final var buffer =
        ByteBuffer.allocate(HEADER_BYTES + rows.size() * ROW_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putLong(indices.first()).putLong(indices.last()).putLong(totalCount).putInt(rows.size());
    for (final var marker : rows) {
      buffer
          .putLong(marker.eventIndex())
          .putLong(marker.checkpointId())
          .putLong(marker.checkpointPosition())
          .putLong(marker.checkpointTimestamp())
          .putInt(marker.numberOfPartitions());
    }
    return Map.of(BackupSegmentMetadataKeys.MARKER_INDEX, buffer.array());
  }

  static Optional<List<Marker>> read(
      final BackupSegment segment, final long fromIndex, final long toIndex) {
    final var bytes = segment.metadata().unknown().get(BackupSegmentMetadataKeys.MARKER_INDEX);
    if (bytes == null || bytes.length < HEADER_BYTES) {
      return Optional.empty();
    }
    final var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    final var indices = segment.footer().indices();
    if (buffer.getLong() != indices.first() || buffer.getLong() != indices.last()) {
      return Optional.empty();
    }
    final long totalCount = buffer.getLong();
    final int count = buffer.getInt();
    if (count < 0
        || count > MAX_ROWS
        || totalCount != count
        || buffer.remaining() != count * ROW_BYTES) {
      return Optional.empty();
    }
    // Validate even the unrequested rows before emitting any part of the index.
    final var markers = new ArrayList<Marker>(count);
    long previous = indices.first();
    final long lastPosition = segment.footer().positions().map(range -> range.last()).orElse(-1L);
    while (buffer.hasRemaining()) {
      final var marker =
          new Marker(
              buffer.getLong(),
              buffer.getLong(),
              buffer.getLong(),
              buffer.getLong(),
              buffer.getInt());
      if (marker.eventIndex() < previous
          || marker.eventIndex() > indices.last()
          || !marker.validThrough(lastPosition)) {
        return Optional.empty();
      }
      if (marker.eventIndex() >= fromIndex && marker.eventIndex() <= toIndex) {
        markers.add(marker);
      }
      previous = marker.eventIndex();
    }
    return Optional.of(markers);
  }

  private void compact() {
    int write = 0;
    for (int read = 0; read < rows.size(); read += 2) {
      rows.set(write++, rows.get(read));
    }
    rows.subList(write, rows.size()).clear();
    stride *= 2;
  }

  static Consumer<BackupSegmentEntryView> scan(final Consumer<Marker> consumer) {
    final var reader = new RaftEntryReader();
    final var decoder = new Decoder();
    return entry -> {
      try {
        final var records = reader.readRecords(entry.data());
        for (RawLogRecord record; (record = records.next()) != null; ) {
          final Marker marker;
          try {
            marker = decoder.decode(entry.index(), record);
          } catch (final BackupLogException unreadable) {
            // Record boundaries are known. Skip only this record, not framing or consumer failures.
            continue;
          }
          if (marker != null) {
            consumer.accept(marker);
          }
        }
      } finally {
        reader.reset();
      }
    };
  }

  /** Reuse SBE flyweights on the hot path without retaining a journal buffer between frames. */
  private static final class Decoder {
    private final UnsafeBuffer buffer = new UnsafeBuffer(0, 0);
    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final RecordMetadataDecoder metadata = new RecordMetadataDecoder();

    private @Nullable Marker decode(final long index, final RawLogRecord record) {
      try {
        if (!isCreatedEvent(record)) {
          return null;
        }
        // CREATED values contain only checkpoint fields and a snapshot ID. Bound MsgPack
        // decoding even for malformed or future records with arbitrary extra properties.
        if (record.valueLength() > MAX_CHECKPOINT_BYTES) {
          throw new IllegalArgumentException("Oversized checkpoint");
        }
        final var reader =
            new MsgPackReader()
                .wrap(record.valueBuffer(), record.valueOffset(), record.valueLength());
        final var checkpoint = new CheckpointRecord();
        checkpoint.read(reader);
        if (reader.getOffset() != record.valueLength()) {
          throw new IllegalArgumentException("Invalid checkpoint length");
        }
        if (checkpoint.getCheckpointType() != CheckpointType.MARKER
            || checkpoint.getNumberOfPartitions() == CheckpointRecord.UNKNOWN_NUMBER_OF_PARTITIONS
            || checkpoint.getCheckpointTimestamp() < 0) {
          return null;
        }
        final var marker =
            new Marker(
                index,
                checkpoint.getCheckpointId(),
                checkpoint.getCheckpointPosition(),
                checkpoint.getCheckpointTimestamp(),
                checkpoint.getNumberOfPartitions());
        if (marker.validThrough(record.position())) {
          return marker;
        }
      } catch (final RuntimeException malformed) {
        // Decoder exceptions can include record contents. Never propagate them to callers or logs.
      } finally {
        buffer.wrap(0, 0);
      }
      throw new BackupLogException("Invalid marker record at position " + record.position());
    }

    private boolean isCreatedEvent(final RawLogRecord record) {
      if (record.metadataLength() < MessageHeaderDecoder.ENCODED_LENGTH) {
        throw new IllegalArgumentException("Truncated record header");
      }
      buffer.wrap(record.metadataBuffer(), record.metadataOffset(), record.metadataLength());
      header.wrap(buffer, 0);
      if (header.templateId() != RecordMetadataDecoder.TEMPLATE_ID
          || header.schemaId() != RecordMetadataDecoder.SCHEMA_ID
          || header.blockLength()
              < RecordMetadataDecoder.intentEncodingOffset()
                  + RecordMetadataDecoder.intentEncodingLength()
          || header.encodedLength() + header.blockLength() > record.metadataLength()) {
        throw new IllegalArgumentException("Invalid record metadata");
      }
      metadata.wrap(buffer, header.encodedLength(), header.blockLength(), header.version());
      if (metadata.valueTypeRaw() != ValueType.CHECKPOINT.value()) {
        return false;
      }
      return switch (metadata.recordType()) {
        case EVENT -> metadata.intent() == CheckpointIntent.CREATED.value();
        case COMMAND, COMMAND_REJECTION -> false;
        case NULL_VAL, SBE_UNKNOWN ->
            throw new IllegalArgumentException("Invalid checkpoint record type");
      };
    }
  }

  /** Event index selects the evidence; position and epoch milliseconds belong to its CREATE. */
  public record Marker(
      long eventIndex,
      long checkpointId,
      long checkpointPosition,
      long checkpointTimestamp,
      int numberOfPartitions) {
    private boolean validThrough(final long lastPosition) {
      return checkpointId >= 0
          && checkpointPosition > 0
          && checkpointPosition < lastPosition
          && checkpointTimestamp >= 0
          && numberOfPartitions > 0;
    }
  }
}

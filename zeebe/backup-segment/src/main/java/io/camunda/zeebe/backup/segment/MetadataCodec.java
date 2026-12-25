/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * Binary codec for the uncompressed {@code .seg} v1 metadata block:
 *
 * <pre>
 * u32 count
 * count x { u16 key, u32 valueOffset (from end of directory), u32 valueLength }
 * values (disjoint extents; zero-length values are allowed)
 * </pre>
 */
final class MetadataCodec {

  static final int MAX_BLOCK_LENGTH = 16 * 1024 * 1024;

  private static final long WIRE_NONE = -1L;
  private static final int DIRECTORY_ENTRY_LENGTH = 10;
  private static final int MAX_DIRECTORY_ENTRIES = 0x1_0000;
  private static final int FRAME_ENTRY_LENGTH = 16;

  private MetadataCodec() {}

  static byte[] encode(final BackupSegmentMetadata metadata) {
    return encode(encodeIdentity(metadata.logId()), metadata.frameIndex(), metadata.rawUnknown());
  }

  static byte[] encode(
      final byte[] encodedIdentity,
      final List<FrameIndexEntry> frameIndex,
      final Map<Integer, byte[]> rawUnknown) {
    final var entries = new TreeMap<Integer, byte[]>(rawUnknown);
    entries.put(BackupSegmentMetadata.KEY_IDENTITY, encodedIdentity);
    entries.put(BackupSegmentMetadata.KEY_FRAME_INDEX, encodeFrameIndex(frameIndex));
    return encodeDirectory(entries);
  }

  static BackupSegmentMetadata decode(final byte[] bytes, final long bodyLength)
      throws BackupSegmentException.Corrupt {
    return decode(bytes, 0, bytes.length, bodyLength);
  }

  /**
   * Decodes a metadata block directly from {@code bytes[baseOffset .. baseOffset + blockLength)},
   * validating disjoint value extents before materializing any unknown value arrays and decoding
   * known keys directly from slices.
   */
  static BackupSegmentMetadata decode(
      final byte[] bytes, final int baseOffset, final int blockLength, final long bodyLength)
      throws BackupSegmentException.Corrupt {
    final var directory = parseAndValidateDirectory(bytes, baseOffset, blockLength);
    final int valuesBase = baseOffset + 4 + directory.size() * DIRECTORY_ENTRY_LENGTH;

    Slice identitySlice = null;
    Slice frameIndexSlice = null;
    final var unknown = new TreeMap<Integer, byte[]>();
    for (final var entry : directory) {
      final int absOffset = valuesBase + entry.offset();
      switch (entry.key()) {
        case BackupSegmentMetadata.KEY_IDENTITY ->
            identitySlice = new Slice(absOffset, entry.length());
        case BackupSegmentMetadata.KEY_FRAME_INDEX ->
            frameIndexSlice = new Slice(absOffset, entry.length());
        default -> {
          final var value = new byte[entry.length()];
          System.arraycopy(bytes, absOffset, value, 0, entry.length());
          unknown.put(entry.key(), value);
        }
      }
    }
    if (identitySlice == null || frameIndexSlice == null) {
      throw new BackupSegmentException.Corrupt(
          "The .seg metadata lacks its identity or frame index");
    }
    final var logId = decodeIdentity(bytes, identitySlice.offset(), identitySlice.length());
    final var frames =
        decodeFrameIndex(bytes, frameIndexSlice.offset(), frameIndexSlice.length(), bodyLength);
    return new BackupSegmentMetadata(logId, frames, unknown);
  }

  private static List<DirectoryEntry> parseAndValidateDirectory(
      final byte[] bytes, final int baseOffset, final int blockLength)
      throws BackupSegmentException.Corrupt {
    if (blockLength < 4) {
      throw new BackupSegmentException.Corrupt("The .seg metadata is shorter than its entry count");
    }
    final var buffer =
        ByteBuffer.wrap(bytes, baseOffset, blockLength).order(ByteOrder.LITTLE_ENDIAN);
    final int count = buffer.getInt();
    if (count < 0
        || count > MAX_DIRECTORY_ENTRIES
        || count > (blockLength - 4) / DIRECTORY_ENTRY_LENGTH) {
      throw new BackupSegmentException.Corrupt("The .seg metadata has an invalid count " + count);
    }
    final int valuesRegionLength = blockLength - (4 + count * DIRECTORY_ENTRY_LENGTH);
    final var entries = new ArrayList<DirectoryEntry>(count);
    final var seenKeys = new java.util.HashSet<Integer>(count);
    for (int i = 0; i < count; i++) {
      final int key = buffer.getShort() & 0xFFFF;
      final long offset = Integer.toUnsignedLong(buffer.getInt());
      final long length = Integer.toUnsignedLong(buffer.getInt());
      if (offset + length > valuesRegionLength) {
        throw new BackupSegmentException.Corrupt(
            "The .seg metadata value %d exceeds the metadata block".formatted(key));
      }
      if (!seenKeys.add(key)) {
        throw new BackupSegmentException.Corrupt("The .seg metadata repeats key " + key);
      }
      entries.add(new DirectoryEntry(key, (int) offset, (int) length));
    }
    verifyDisjointExtents(entries);
    return entries;
  }

  /**
   * Rejects overlapping non-empty value extents so total materialized bytes stay <= blockLength.
   */
  private static void verifyDisjointExtents(final List<DirectoryEntry> entries)
      throws BackupSegmentException.Corrupt {
    final var nonEmpty = new ArrayList<DirectoryEntry>(entries.size());
    for (final var entry : entries) {
      if (entry.length() > 0) {
        nonEmpty.add(entry);
      }
    }
    nonEmpty.sort(Comparator.comparingInt(DirectoryEntry::offset));
    long previousEnd = 0;
    for (final var entry : nonEmpty) {
      if (entry.offset() < previousEnd) {
        throw new BackupSegmentException.Corrupt(
            "The .seg metadata has overlapping value extents at key " + entry.key());
      }
      previousEnd = (long) entry.offset() + entry.length();
    }
  }

  private static byte[] encodeDirectory(final Map<Integer, byte[]> entries) {
    final long directoryLength = 4L + (long) entries.size() * DIRECTORY_ENTRY_LENGTH;
    long valuesLength = 0;
    for (final var value : entries.values()) {
      valuesLength += value.length;
    }
    final long total = directoryLength + valuesLength;
    if (total > MAX_BLOCK_LENGTH) {
      throw new IllegalStateException("Metadata block exceeds maximum size: " + total);
    }
    final var buffer = ByteBuffer.allocate((int) total).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putInt(entries.size());
    int offset = 0;
    for (final var entry : entries.entrySet()) {
      buffer.putShort(entry.getKey().shortValue()).putInt(offset).putInt(entry.getValue().length);
      offset += entry.getValue().length;
    }
    for (final var value : entries.values()) {
      buffer.put(value);
    }
    return buffer.array();
  }

  static byte[] encodeIdentity(final LogId logId) {
    final var cluster = KeyEncoding.encodeUtf8Strict(logId.clusterId());
    final var tenant = KeyEncoding.encodeUtf8Strict(logId.tenantId());
    final int clusterLen = cluster.remaining();
    final int tenantLen = tenant.remaining();
    if (clusterLen > 0xFFFF || tenantLen > 0xFFFF) {
      throw new IllegalArgumentException("clusterId and tenantId UTF-8 lengths must fit in u16");
    }
    return ByteBuffer.allocate(4 + 2 + clusterLen + 2 + tenantLen)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(logId.partitionId())
        .putShort((short) clusterLen)
        .put(cluster)
        .putShort((short) tenantLen)
        .put(tenant)
        .array();
  }

  private static LogId decodeIdentity(final byte[] bytes, final int offset, final int length)
      throws BackupSegmentException.Corrupt {
    final var buffer = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN);
    if (buffer.remaining() < 4 + 2) {
      throw new BackupSegmentException.Corrupt("The .seg identity is truncated");
    }
    final int partitionId = buffer.getInt();
    final var cluster = readStrictU16Utf8(bytes, buffer, "cluster");
    final var tenant = readStrictU16Utf8(bytes, buffer, "tenant");
    if (buffer.hasRemaining()) {
      throw new BackupSegmentException.Corrupt("The .seg identity has unexpected trailing bytes");
    }
    try {
      return new LogId(cluster, tenant, partitionId);
    } catch (final IllegalArgumentException e) {
      throw new BackupSegmentException.Corrupt("Invalid .seg identity: " + e.getMessage(), e);
    }
  }

  private static String readStrictU16Utf8(
      final byte[] bytes, final ByteBuffer buffer, final String field)
      throws BackupSegmentException.Corrupt {
    if (buffer.remaining() < 2) {
      throw new BackupSegmentException.Corrupt("The .seg identity " + field + " is truncated");
    }
    final int len = buffer.getShort() & 0xFFFF;
    if (buffer.remaining() < len) {
      throw new BackupSegmentException.Corrupt("The .seg identity " + field + " is truncated");
    }
    final int pos = buffer.position();
    buffer.position(pos + len);
    try {
      return KeyEncoding.decodeUtf8Strict(
          bytes, pos, len, "Invalid UTF-8 in .seg identity " + field);
    } catch (final IllegalArgumentException e) {
      throw new BackupSegmentException.Corrupt("Invalid UTF-8 in .seg identity " + field, e);
    }
  }

  private static byte[] encodeFrameIndex(final List<FrameIndexEntry> frameIndex) {
    final var buffer =
        ByteBuffer.allocate(frameIndex.size() * FRAME_ENTRY_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
    for (final var frame : frameIndex) {
      buffer.putLong(frame.firstPosition().orElse(WIRE_NONE)).putLong(frame.offset());
    }
    return buffer.array();
  }

  private static List<FrameIndexEntry> decodeFrameIndex(
      final byte[] bytes, final int offset, final int length, final long bodyLength)
      throws BackupSegmentException.Corrupt {
    if (length == 0 || length % FRAME_ENTRY_LENGTH != 0) {
      throw new BackupSegmentException.Corrupt(
          "The .seg frame index must be a non-empty multiple of 16 bytes");
    }
    final var buffer = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN);
    final var frames = new ArrayList<FrameIndexEntry>(length / FRAME_ENTRY_LENGTH);
    long previousOffset = -1;
    long previousPosition = WIRE_NONE;
    while (buffer.hasRemaining()) {
      final long rawPosition = buffer.getLong();
      final long frameOffset = buffer.getLong();
      if (frameOffset <= previousOffset || frameOffset >= bodyLength) {
        throw new BackupSegmentException.Corrupt(
            "The .seg frame index has an invalid offset " + frameOffset);
      }
      final OptionalLong firstPosition;
      if (rawPosition == WIRE_NONE) {
        firstPosition = OptionalLong.empty();
      } else {
        if (rawPosition < 0 || (previousPosition != WIRE_NONE && rawPosition <= previousPosition)) {
          throw new BackupSegmentException.Corrupt(
              "The .seg frame index has an invalid position " + rawPosition);
        }
        previousPosition = rawPosition;
        firstPosition = OptionalLong.of(rawPosition);
      }
      previousOffset = frameOffset;
      frames.add(new FrameIndexEntry(firstPosition, frameOffset));
    }
    if (frames.getFirst().offset() != 0) {
      throw new BackupSegmentException.Corrupt("The first .seg frame must start at offset 0");
    }
    return frames;
  }

  private record DirectoryEntry(int key, int offset, int length) {}

  private record Slice(int offset, int length) {}
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * The uncompressed metadata block between body and footer: {@link LogId} identity, per-frame
 * compressed offsets for ranged reads, and any unknown future key-value entries preserved verbatim.
 */
public final class BackupSegmentMetadata {

  public static final int KEY_IDENTITY = 1;
  public static final int KEY_FRAME_INDEX = 2;

  private final LogId logId;
  private final List<FrameIndexEntry> frameIndex;
  private final Map<Integer, byte[]> unknown;

  public BackupSegmentMetadata(
      final LogId logId,
      final List<FrameIndexEntry> frameIndex,
      final Map<Integer, byte[]> unknown) {
    this.logId = Objects.requireNonNull(logId, "logId");
    this.frameIndex = List.copyOf(Objects.requireNonNull(frameIndex, "frameIndex"));
    if (this.frameIndex.isEmpty()) {
      throw new IllegalArgumentException("frameIndex must contain at least one frame");
    }
    this.unknown = copyUnknownMetadata(unknown);
  }

  public LogId logId() {
    return logId;
  }

  public List<FrameIndexEntry> frameIndex() {
    return frameIndex;
  }

  /** Returns a defensive copy of any unknown metadata entries so internal arrays stay immutable. */
  public Map<Integer, byte[]> unknown() {
    return deepCopyValidated(unknown);
  }

  /** Internal zero-copy access for package-private codecs; callers must never mutate values. */
  Map<Integer, byte[]> rawUnknown() {
    return unknown;
  }

  static Map<Integer, byte[]> copyUnknownMetadata(final Map<Integer, byte[]> source) {
    Objects.requireNonNull(source, "unknown");
    final var copied = new TreeMap<Integer, byte[]>();
    for (final var entry : source.entrySet()) {
      final Integer key = Objects.requireNonNull(entry.getKey(), "metadata key");
      final byte[] value = Objects.requireNonNull(entry.getValue(), "metadata value");
      if (key < 0 || key > 0xFFFF) {
        throw new IllegalArgumentException("Metadata key must fit in u16, but got " + key);
      }
      if (key == KEY_IDENTITY || key == KEY_FRAME_INDEX) {
        throw new IllegalArgumentException(
            "Reserved metadata key " + key + " cannot be supplied as unknown metadata");
      }
      copied.put(key, value.clone());
    }
    return Collections.unmodifiableMap(copied);
  }

  static Map<Integer, byte[]> deepCopyValidated(final Map<Integer, byte[]> validated) {
    if (validated.isEmpty()) {
      return Map.of();
    }
    final var copy = new TreeMap<Integer, byte[]>();
    for (final var entry : validated.entrySet()) {
      copy.put(entry.getKey(), entry.getValue().clone());
    }
    return Collections.unmodifiableMap(copy);
  }

  @Override
  public boolean equals(final Object o) {
    if (!(o instanceof final BackupSegmentMetadata other)) {
      return false;
    }
    if (!logId.equals(other.logId)
        || !frameIndex.equals(other.frameIndex)
        || unknown.size() != other.unknown.size()) {
      return false;
    }
    for (final var entry : unknown.entrySet()) {
      final var otherValue = other.unknown.get(entry.getKey());
      if (otherValue == null || !Arrays.equals(entry.getValue(), otherValue)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int unknownHash = 0;
    for (final var entry : unknown.entrySet()) {
      unknownHash += entry.getKey().hashCode() ^ Arrays.hashCode(entry.getValue());
    }
    return Objects.hash(logId, frameIndex, unknownHash);
  }

  @Override
  public String toString() {
    return "BackupSegmentMetadata[logId=%s, frames=%d, unknownKeys=%s]"
        .formatted(logId, frameIndex.size(), unknown.keySet());
  }

  /**
   * One frame's compressed byte offset in the body and its first application record position (empty
   * if the frame contains only non-application Raft entries).
   */
  public record FrameIndexEntry(OptionalLong firstPosition, long offset) {
    public FrameIndexEntry {
      Objects.requireNonNull(firstPosition, "firstPosition");
      if (firstPosition.isPresent() && firstPosition.getAsLong() < 0) {
        throw new IllegalArgumentException(
            "firstPosition must be non-negative, but got " + firstPosition.getAsLong());
      }
      if (offset < 0) {
        throw new IllegalArgumentException("offset must be non-negative, but got " + offset);
      }
    }
  }
}

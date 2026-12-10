/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Leader-to-follower broadcast payload carrying a partition's latest {@link UploadedPosition}
 * tagged with the leader's Raft {@code term} so followers reject delayed broadcasts from stale
 * terms, and with the leader's {@code clearedAtPosition} so followers drop progress recorded before
 * a newer backup state clear.
 *
 * <p>Binary wire layout (little-endian):
 *
 * <pre>
 *   [1 B]  version (= 1)
 *   [8 B]  term (>= 0)
 *   [8 B]  clearedAtPosition (>= -1)
 *   [8 B]  index (>= 1)
 *   [8 B]  position (-1 when absent, else >= 1)
 *   [1 B]  flags (bit 0 = contiguous)
 *   [4 B]  historyId UTF-8 byte length (> 0, <= MAX_HISTORY_ID_BYTES)
 *   [N B]  historyId UTF-8 bytes
 * </pre>
 */
public record UploadProgressMessage(long term, long clearedAtPosition, UploadedPosition progress) {

  static final byte VERSION = 1;
  private static final int HEADER_BYTES = 1 + 8 + 8 + 8 + 8 + 1 + 4;
  private static final int MAX_HISTORY_ID_BYTES = 1024;
  private static final long NO_POSITION = -1L;
  private static final byte FLAG_CONTIGUOUS = 0x01;

  public UploadProgressMessage {
    if (term < 0L) {
      throw new IllegalArgumentException("Expected term >= 0, got " + term);
    }
    if (clearedAtPosition < UploadProgress.NO_CLEAR_POSITION) {
      throw new IllegalArgumentException(
          "Expected clearedAtPosition >= -1, got " + clearedAtPosition);
    }
    Objects.requireNonNull(progress, "progress");
  }

  /** Encodes this message into a fresh little-endian heap {@link ByteBuffer} ready for reading. */
  public ByteBuffer encode() {
    final byte[] historyBytes = progress.historyId().getBytes(StandardCharsets.UTF_8);
    if (historyBytes.length > MAX_HISTORY_ID_BYTES) {
      throw new IllegalArgumentException(
          "historyId UTF-8 length exceeds limit (%d > %d)"
              .formatted(historyBytes.length, MAX_HISTORY_ID_BYTES));
    }
    final var buffer =
        ByteBuffer.allocate(HEADER_BYTES + historyBytes.length).order(ByteOrder.LITTLE_ENDIAN);
    buffer.put(VERSION);
    buffer.putLong(term);
    buffer.putLong(clearedAtPosition);
    buffer.putLong(progress.index());
    buffer.putLong(progress.position().orElse(NO_POSITION));
    buffer.put(progress.contiguous() ? FLAG_CONTIGUOUS : (byte) 0);
    buffer.putInt(historyBytes.length);
    buffer.put(historyBytes);
    buffer.flip();
    return buffer;
  }

  /**
   * Decodes a broadcast buffer without mutating the caller's buffer position/limit. Returns empty
   * if the payload has an unsupported version or is malformed.
   */
  public static Optional<UploadProgressMessage> decode(final ByteBuffer source) {
    Objects.requireNonNull(source, "source");
    final var buffer = source.slice().order(ByteOrder.LITTLE_ENDIAN);
    if (buffer.remaining() < HEADER_BYTES) {
      return Optional.empty();
    }
    final byte version = buffer.get();
    if (version != VERSION) {
      return Optional.empty();
    }
    final long term = buffer.getLong();
    final long clearedAtPosition = buffer.getLong();
    final long index = buffer.getLong();
    final long rawPosition = buffer.getLong();
    final byte flags = buffer.get();
    final int historyLength = buffer.getInt();

    if (term < 0L
        || clearedAtPosition < UploadProgress.NO_CLEAR_POSITION
        || index < 1L
        || (rawPosition != NO_POSITION && rawPosition < 1L)
        || (flags & ~FLAG_CONTIGUOUS) != 0
        || historyLength <= 0
        || historyLength > MAX_HISTORY_ID_BYTES
        || buffer.remaining() != historyLength) {
      return Optional.empty();
    }

    final byte[] historyBytes = new byte[historyLength];
    buffer.get(historyBytes);
    final String historyId;
    try {
      historyId =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(historyBytes))
              .toString();
    } catch (final CharacterCodingException e) {
      return Optional.empty();
    }
    if (historyId.isBlank()) {
      return Optional.empty();
    }

    final var position =
        rawPosition == NO_POSITION ? OptionalLong.empty() : OptionalLong.of(rawPosition);
    final boolean contiguous = (flags & FLAG_CONTIGUOUS) != 0;
    return Optional.of(
        new UploadProgressMessage(
            term, clearedAtPosition, new UploadedPosition(historyId, index, position, contiguous)));
  }
}

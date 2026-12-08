/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import static java.nio.ByteOrder.LITTLE_ENDIAN;

import io.camunda.zeebe.journal.file.MessageHeaderDecoder;
import org.agrona.DirectBuffer;
import org.agrona.sbe.MessageDecoderFlyweight;

/**
 * Shared SBE wrapping and buffer-bounds helpers for wire-level log readers.
 *
 * <p>Error messages are only built on failure, so successful reads stay allocation-free.
 */
final class SbeUtil {

  private SbeUtil() {}

  /**
   * Wraps {@code decoder} over the message at {@code offset} after checking its header, reusing the
   * caller's {@code header} decoder.
   *
   * @param minBlockLength the fixed-field extent of the message's version 0; newer versions may
   *     advertise longer blocks, but never shorter ones
   */
  static <T extends MessageDecoderFlyweight> T wrapSafely(
      final DirectBuffer buffer,
      final int offset,
      final MessageHeaderDecoder header,
      final T decoder,
      final int minBlockLength,
      final String message) {
    if (!fits(buffer, offset, MessageHeaderDecoder.ENCODED_LENGTH)) {
      throw outOfBounds(
          buffer, offset, MessageHeaderDecoder.ENCODED_LENGTH, "the " + message + "'s header");
    }
    header.wrap(buffer, offset);
    if (header.schemaId() != decoder.sbeSchemaId()
        || header.templateId() != decoder.sbeTemplateId()) {
      throw new MalformedLogEntryException(
          "Expected a %s (schema %d, template %d), but got schema %d, template %d"
              .formatted(
                  message,
                  decoder.sbeSchemaId(),
                  decoder.sbeTemplateId(),
                  header.schemaId(),
                  header.templateId()));
    }
    if (header.blockLength() < minBlockLength) {
      throw new MalformedLogEntryException(
          "Expected the %s's block length to be at least %d, but got %d"
              .formatted(message, minBlockLength, header.blockLength()));
    }
    final int blockOffset = offset + header.encodedLength();
    if (!fits(buffer, blockOffset, header.blockLength())) {
      throw outOfBounds(buffer, blockOffset, header.blockLength(), "the " + message + "'s block");
    }
    decoder.wrap(buffer, blockOffset, header.blockLength(), header.version());
    return decoder;
  }

  /**
   * Rejects bytes after a fully decoded message whose schema version this reader knows. Newer
   * versions may append fields this reader cannot decode, so their trailing bytes are accepted.
   */
  static void requireDecodedEnd(
      final DirectBuffer buffer,
      final int decodedEnd,
      final int actingVersion,
      final int schemaVersion,
      final String message) {
    if (actingVersion <= schemaVersion && decodedEnd != buffer.capacity()) {
      throw new MalformedLogEntryException(
          "Expected the %s (version %d) to end at byte %d, but it ends at byte %d"
              .formatted(message, actingVersion, buffer.capacity(), decodedEnd));
    }
  }

  static void requireVarData(
      final DirectBuffer buffer, final int offset, final int headerLength, final String data) {
    if (!fits(buffer, offset, headerLength)) {
      throw outOfBounds(buffer, offset, headerLength, "the length of the " + data);
    }
    final long length = Integer.toUnsignedLong(buffer.getInt(offset, LITTLE_ENDIAN));
    if (!fits(buffer, offset + headerLength, length)) {
      throw outOfBounds(buffer, offset + headerLength, length, "the " + data);
    }
  }

  static void requireBounds(
      final DirectBuffer buffer, final int offset, final long length, final String what) {
    if (!fits(buffer, offset, length)) {
      throw outOfBounds(buffer, offset, length, what);
    }
  }

  private static boolean fits(final DirectBuffer buffer, final int offset, final long length) {
    return offset >= 0 && length >= 0 && length <= (long) buffer.capacity() - offset;
  }

  private static MalformedLogEntryException outOfBounds(
      final DirectBuffer buffer, final int offset, final long length, final String what) {
    final long remaining = (long) buffer.capacity() - offset;
    return new MalformedLogEntryException(
        "Expected %s of %d bytes at byte %d, but only %d bytes remain"
            .formatted(what, length, offset, Math.max(0L, remaining)));
  }
}

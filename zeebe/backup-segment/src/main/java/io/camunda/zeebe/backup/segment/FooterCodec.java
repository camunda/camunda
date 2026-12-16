/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * Binary codec for the fixed 79-byte {@code .seg} v1 footer:
 *
 * <pre>
 *  0  16  historyId (UUID, RFC 9562 big-endian byte order)
 * 16   8  firstIndex
 * 24   8  lastIndex
 * 32   8  firstPosition, or -1
 * 40   8  lastPosition, or -1
 * 48   8  latestRecordTimestamp, or -1 (when positions are absent)
 * 56   8  bodyLength
 * 64   4  metadataCrc32c (CRC32C of the metadata block)
 * 68   1  level (0 = broker object, 1 = rollup)
 * 69   1  bodyFormatVersion (= 1)
 * 70   4  footerCrc32c (CRC32C of footer bytes [0..70))
 * 74   4  magic ("ZSEG")
 * 78   1  formatVersion (= 1)
 * </pre>
 */
final class FooterCodec {

  static final byte[] MAGIC = "ZSEG".getBytes(StandardCharsets.US_ASCII);
  static final int TRAILER_SIGNATURE_LENGTH = MAGIC.length + 1;

  private static final long WIRE_NONE = -1L;
  private static final int FOOTER_CRC_OFFSET = 70;

  private FooterCodec() {}

  static byte[] encode(final BackupSegmentFooter footer) {
    final var bytes = new byte[BackupSegmentFooter.LENGTH];
    final var uuid = ByteBuffer.wrap(bytes, 0, 16).order(ByteOrder.BIG_ENDIAN);
    uuid.putLong(footer.historyId().getMostSignificantBits())
        .putLong(footer.historyId().getLeastSignificantBits());

    final long firstPos = footer.positions().map(PositionRange::first).orElse(WIRE_NONE);
    final long lastPos = footer.positions().map(PositionRange::last).orElse(WIRE_NONE);
    final long latestTs = footer.latestRecordTimestamp().orElse(WIRE_NONE);

    final var fields =
        ByteBuffer.wrap(bytes, 16, BackupSegmentFooter.LENGTH - 16).order(ByteOrder.LITTLE_ENDIAN);
    fields
        .putLong(footer.indices().first())
        .putLong(footer.indices().last())
        .putLong(firstPos)
        .putLong(lastPos)
        .putLong(latestTs)
        .putLong(footer.bodyLength())
        .putInt(footer.metadataCrc32c())
        .put((byte) footer.level().code())
        .put((byte) footer.bodyFormatVersion());

    final int footerCrc = (int) Crc32c.of(bytes, 0, FOOTER_CRC_OFFSET);
    fields.putInt(footerCrc).put(MAGIC).put((byte) footer.formatVersion());
    return bytes;
  }

  static BackupSegmentFooter decode(final byte[] tail) throws BackupSegmentException {
    final int version = verifyTrailerSignature(tail);
    if (tail.length < BackupSegmentFooter.LENGTH) {
      throw new BackupSegmentException.Corrupt(
          "Expected a .seg footer of %d bytes, but got %d bytes"
              .formatted(BackupSegmentFooter.LENGTH, tail.length));
    }
    final int start = tail.length - BackupSegmentFooter.LENGTH;
    final int expectedCrc = (int) Crc32c.of(tail, start, FOOTER_CRC_OFFSET);

    final var uuid = ByteBuffer.wrap(tail, start, 16).order(ByteOrder.BIG_ENDIAN);
    final var historyId = new UUID(uuid.getLong(), uuid.getLong());

    final var fields =
        ByteBuffer.wrap(tail, start + 16, BackupSegmentFooter.LENGTH - 16)
            .order(ByteOrder.LITTLE_ENDIAN);
    final long firstIndex = fields.getLong();
    final long lastIndex = fields.getLong();
    final long firstPosition = fields.getLong();
    final long lastPosition = fields.getLong();
    final long latestTimestamp = fields.getLong();
    final long bodyLength = fields.getLong();
    final int metadataCrc32c = fields.getInt();
    final int levelCode = fields.get() & 0xFF;
    final int bodyFormatVersion = fields.get() & 0xFF;
    final int storedCrc = fields.getInt();

    if (storedCrc != expectedCrc) {
      throw new BackupSegmentException.Corrupt(
          "Footer CRC32C mismatch: expected %08x, but computed %08x"
              .formatted(storedCrc, expectedCrc));
    }
    return buildValidatedFooter(
        historyId,
        firstIndex,
        lastIndex,
        firstPosition,
        lastPosition,
        latestTimestamp,
        bodyLength,
        metadataCrc32c,
        levelCode,
        bodyFormatVersion,
        version);
  }

  private static int verifyTrailerSignature(final byte[] tail) throws BackupSegmentException {
    if (tail.length < TRAILER_SIGNATURE_LENGTH) {
      throw new BackupSegmentException.Corrupt(
          "Expected a .seg footer of %d bytes, but got %d bytes"
              .formatted(BackupSegmentFooter.LENGTH, tail.length));
    }
    final int magicOffset = tail.length - TRAILER_SIGNATURE_LENGTH;
    for (int i = 0; i < MAGIC.length; i++) {
      if (tail[magicOffset + i] != MAGIC[i]) {
        throw new BackupSegmentException.Corrupt("Missing .seg footer magic");
      }
    }
    final int version = tail[tail.length - 1] & 0xFF;
    if (version != BackupSegmentFooter.FORMAT_VERSION) {
      throw new BackupSegmentException.UnsupportedVersion(
          BackupSegmentException.UnsupportedVersion.Scope.FORMAT,
          version,
          BackupSegmentFooter.FORMAT_VERSION);
    }
    return version;
  }

  private static BackupSegmentFooter buildValidatedFooter(
      final UUID historyId,
      final long firstIndex,
      final long lastIndex,
      final long firstPosition,
      final long lastPosition,
      final long latestTimestamp,
      final long bodyLength,
      final int metadataCrc32c,
      final int levelCode,
      final int bodyFormatVersion,
      final int version)
      throws BackupSegmentException.Corrupt {
    if (bodyLength <= 0 || firstIndex < 0 || firstIndex > lastIndex) {
      throw new BackupSegmentException.Corrupt(
          "Inconsistent .seg footer bounds: indices=[%d, %d], bodyLength=%d"
              .formatted(firstIndex, lastIndex, bodyLength));
    }
    final Optional<PositionRange> positions;
    final OptionalLong latestRecordTimestamp;
    if (firstPosition == WIRE_NONE && lastPosition == WIRE_NONE) {
      if (latestTimestamp != WIRE_NONE) {
        throw new BackupSegmentException.Corrupt(
            "No-record .seg footer must encode latestRecordTimestamp as -1, but got "
                + latestTimestamp);
      }
      positions = Optional.empty();
      latestRecordTimestamp = OptionalLong.empty();
    } else if (firstPosition >= 0 && firstPosition <= lastPosition) {
      positions = Optional.of(new PositionRange(firstPosition, lastPosition));
      // Disambiguated by position presence: even timestamp -1 round-trips when records exist.
      latestRecordTimestamp = OptionalLong.of(latestTimestamp);
    } else {
      throw new BackupSegmentException.Corrupt(
          "Inconsistent .seg footer positions: [%d, %d]".formatted(firstPosition, lastPosition));
    }
    return new BackupSegmentFooter(
        historyId,
        new IndexRange(firstIndex, lastIndex),
        positions,
        latestRecordTimestamp,
        bodyLength,
        metadataCrc32c,
        BackupSegmentLevel.of(levelCode),
        bodyFormatVersion,
        version);
  }
}

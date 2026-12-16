/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * The fixed 79-byte footer at the end of every {@code .seg} v1 object.
 *
 * <p>{@link #positions()} and {@link #latestRecordTimestamp()} are both empty when the segment
 * contains only non-application Raft entries (encoded on the wire as {@code -1}), and both present
 * when the segment contains at least one application record.
 *
 * <p>{@link #formatVersion()} versions the tail (footer and metadata block layout), while {@link
 * #bodyFormatVersion()} versions the compressed body encoding independently so tail-only readers
 * can inspect segments whose body uses a newer format version.
 */
public record BackupSegmentFooter(
    UUID historyId,
    IndexRange indices,
    Optional<PositionRange> positions,
    OptionalLong latestRecordTimestamp,
    long bodyLength,
    int metadataCrc32c,
    BackupSegmentLevel level,
    int bodyFormatVersion,
    int formatVersion) {

  public static final int LENGTH = 79;
  public static final int FORMAT_VERSION = 1;
  public static final int BODY_FORMAT_VERSION = 1;

  public BackupSegmentFooter {
    Objects.requireNonNull(historyId, "historyId");
    Objects.requireNonNull(indices, "indices");
    Objects.requireNonNull(positions, "positions");
    Objects.requireNonNull(latestRecordTimestamp, "latestRecordTimestamp");
    Objects.requireNonNull(level, "level");
    if (positions.isEmpty() != latestRecordTimestamp.isEmpty()) {
      throw new IllegalArgumentException(
          "positions and latestRecordTimestamp must both be present or both be empty");
    }
    if (bodyLength <= 0) {
      throw new IllegalArgumentException("bodyLength must be positive, but got " + bodyLength);
    }
    if (bodyFormatVersion < 0 || bodyFormatVersion > 0xFF) {
      throw new IllegalArgumentException(
          "bodyFormatVersion must fit in an unsigned byte, but got " + bodyFormatVersion);
    }
    if (formatVersion < 0 || formatVersion > 0xFF) {
      throw new IllegalArgumentException(
          "formatVersion must fit in an unsigned byte, but got " + formatVersion);
    }
  }

  /**
   * Decodes and verifies the footer from the end of {@code tail}, which may be longer than {@value
   * #LENGTH} bytes.
   *
   * <p>The final 5 bytes ({@code "ZSEG" + formatVersion}) are checked first so a longer or shorter
   * future footer with a newer tail version fails with {@link
   * BackupSegmentException.UnsupportedVersion} ({@link
   * BackupSegmentException.UnsupportedVersion.Scope#FORMAT}) rather than a truncation or checksum
   * error. Any {@link #bodyFormatVersion()} value is accepted on decode so tail-only readers remain
   * compatible across body-only format changes.
   */
  public static BackupSegmentFooter decode(final byte[] tail) throws BackupSegmentException {
    Objects.requireNonNull(tail, "tail");
    return FooterCodec.decode(tail);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The canonical object-store key of one {@code .seg} object: {@code
 * {cluster}/{tenant}/{partition}/{history}/{lastIndex:020d}-{rand:12hex}.seg}.
 *
 * <p>Formatting is independent of the JVM default locale. {@link #tryParse(String)} validates every
 * component canonically in place so every parsed key round-trips to the exact listed object key
 * ({@code parsed.key().equals(rawKey)}).
 */
public record BackupSegmentKey(LogId logId, UUID historyId, long lastIndex, String rand) {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();
  private static final String SUFFIX = ".seg";
  private static final int RAND_LENGTH = 12;
  private static final int INDEX_LENGTH = 20;
  private static final int FILENAME_STEM_LENGTH = INDEX_LENGTH + 1 + RAND_LENGTH;

  public BackupSegmentKey {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    Objects.requireNonNull(rand, "rand");
    if (lastIndex < 0) {
      throw new IllegalArgumentException("Expected a non-negative index, but got " + lastIndex);
    }
    if (!KeyEncoding.isLowerHex(rand, RAND_LENGTH)) {
      throw new IllegalArgumentException("Expected 12 lowercase hex characters, but got " + rand);
    }
  }

  public static BackupSegmentKey random(
      final LogId logId, final UUID historyId, final long lastIndex) {
    final var bytes = new byte[RAND_LENGTH / 2];
    RANDOM.nextBytes(bytes);
    return new BackupSegmentKey(logId, historyId, lastIndex, HEX.formatHex(bytes));
  }

  public String key() {
    return logId.segmentsPrefix(historyId)
        + KeyEncoding.formatIndex20(lastIndex)
        + "-"
        + rand
        + SUFFIX;
  }

  /**
   * Parses a canonical {@code .seg} object key, or returns {@link Optional#empty()} if {@code key}
   * does not match the segment key layout (allowing callers to skip unrecognized files cleanly).
   */
  public static Optional<BackupSegmentKey> tryParse(final String key) {
    Objects.requireNonNull(key, "key");
    final int slash1 = key.indexOf('/');
    if (slash1 <= 0) {
      return Optional.empty();
    }
    final int slash2 = key.indexOf('/', slash1 + 1);
    if (slash2 <= slash1 + 1) {
      return Optional.empty();
    }
    final int slash3 = key.indexOf('/', slash2 + 1);
    if (slash3 <= slash2 + 1) {
      return Optional.empty();
    }
    final int slash4 = key.indexOf('/', slash3 + 1);
    if (slash4 <= slash3 + 1 || key.indexOf('/', slash4 + 1) >= 0) {
      return Optional.empty();
    }

    final var filename = key.substring(slash4 + 1);
    if (!filename.endsWith(SUFFIX)
        || filename.length() != FILENAME_STEM_LENGTH + SUFFIX.length()
        || filename.charAt(INDEX_LENGTH) != '-') {
      return Optional.empty();
    }
    final var indexOpt = KeyEncoding.parseIndex20(filename.substring(0, INDEX_LENGTH));
    final var randPart = filename.substring(INDEX_LENGTH + 1, FILENAME_STEM_LENGTH);
    if (indexOpt.isEmpty() || !KeyEncoding.isLowerHex(randPart, RAND_LENGTH)) {
      return Optional.empty();
    }

    final var partitionOpt = KeyEncoding.parseCanonicalPartition(key.substring(slash2 + 1, slash3));
    final var historyPart = key.substring(slash3 + 1, slash4);
    if (partitionOpt.isEmpty() || !KeyEncoding.isCanonicalUuid(historyPart)) {
      return Optional.empty();
    }

    final String cluster;
    final String tenant;
    try {
      cluster = KeyEncoding.decodeCanonical(key.substring(0, slash1));
      tenant = KeyEncoding.decodeCanonical(key.substring(slash1 + 1, slash2));
    } catch (final IllegalArgumentException e) {
      return Optional.empty();
    }

    return Optional.of(
        new BackupSegmentKey(
            new LogId(cluster, tenant, partitionOpt.getAsInt()),
            UUID.fromString(historyPart),
            indexOpt.getAsLong(),
            randPart));
  }

  public static BackupSegmentKey parse(final String key) {
    return tryParse(key)
        .orElseThrow(() -> new IllegalArgumentException("Not a backup segment key: " + key));
  }

  @Override
  public String toString() {
    return key();
  }
}

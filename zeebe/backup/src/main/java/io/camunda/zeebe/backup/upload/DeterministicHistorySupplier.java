/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Single-history {@link HistorySupplier} used until history forks land (Alpha 5, {@code #71721}),
 * which keeps Alpha 3 free of system-partition dependencies. It derives one history ID per {@code
 * (clusterId, tenantId)} as RFC 4122 UUIDv5.
 *
 * <p>{@code createdAt} is fixed at {@code 2000-01-01T00:00:00Z} because no broker can pick a real
 * creation time without coordinating with the others. A constant lets every broker, replica, and
 * restart independently derive a byte-identical {@code HistoryManifest} JSON.
 *
 * <p>Restore, purge, and {@code CLEAR_STATE} history forks ({@code #71721}) replace this
 * implementation behind {@link HistorySupplier}.
 *
 * <p>Returns {@link Optional#empty()} until {@code clusterIdSupplier} yields a non-blank cluster
 * identifier, never hashing an empty string.
 */
public final class DeterministicHistorySupplier implements HistorySupplier {

  public static final Instant FIXED_CREATED_AT = Instant.parse("2000-01-01T00:00:00Z");

  /** Fixed namespace UUID for deterministic Camunda backup log histories. */
  private static final UUID NAMESPACE = UUID.fromString("6f0c1c1e-5d8b-4c57-9a47-2f6d3a8d4b11");

  private final Supplier<Optional<String>> clusterIdSupplier;
  private final String tenantId;

  private volatile @Nullable HistoryInfo cached;

  public DeterministicHistorySupplier(
      final Supplier<Optional<String>> clusterIdSupplier, final String tenantId) {
    this.clusterIdSupplier = Objects.requireNonNull(clusterIdSupplier, "clusterIdSupplier");
    this.tenantId = Objects.requireNonNull(tenantId, "tenantId");
    if (tenantId.isBlank()) {
      throw new IllegalArgumentException("Expected non-blank tenantId");
    }
  }

  /** Convenience constructor for a known, non-blank {@code clusterId}. */
  public DeterministicHistorySupplier(final String clusterId, final String tenantId) {
    this(() -> Optional.of(clusterId), tenantId);
    if (Objects.requireNonNull(clusterId, "clusterId").isBlank()) {
      throw new IllegalArgumentException("Expected non-blank clusterId");
    }
  }

  /**
   * Computes the deterministic RFC 4122 UUIDv5 history identifier for {@code (clusterId,
   * tenantId)}. Length-prefixing {@code clusterId} guarantees {@code ("a/b", "c")} and {@code ("a",
   * "b/c")} never collide.
   */
  public static UUID historyId(final String clusterId, final String tenantId) {
    Objects.requireNonNull(clusterId, "clusterId");
    Objects.requireNonNull(tenantId, "tenantId");
    if (clusterId.isBlank() || tenantId.isBlank()) {
      throw new IllegalArgumentException("Expected non-blank clusterId and tenantId");
    }
    return uuidV5(NAMESPACE, clusterId.length() + ":" + clusterId + "/" + tenantId);
  }

  @Override
  public Optional<HistoryInfo> current() {
    final var resolved = clusterIdSupplier.get();
    if (resolved == null || resolved.isEmpty()) {
      return Optional.empty();
    }
    final var clusterId = resolved.get();
    if (clusterId.isBlank()) {
      return Optional.empty();
    }
    final var existing = cached;
    if (existing != null && existing.clusterId().equals(clusterId)) {
      return Optional.of(existing);
    }
    final var computed =
        new HistoryInfo(clusterId, tenantId, historyId(clusterId, tenantId), FIXED_CREATED_AT);
    cached = computed;
    return Optional.of(computed);
  }

  static UUID uuidV5(final UUID namespace, final String name) {
    try {
      final var sha1 = MessageDigest.getInstance("SHA-1");
      sha1.update(uuidToBytes(namespace));
      final byte[] digest = sha1.digest(name.getBytes(StandardCharsets.UTF_8));
      digest[6] = (byte) ((digest[6] & 0x0f) | 0x50); // version 5
      digest[8] = (byte) ((digest[8] & 0x3f) | 0x80); // RFC 4122 variant
      long msb = 0L;
      long lsb = 0L;
      for (int i = 0; i < 8; i++) {
        msb = (msb << 8) | (digest[i] & 0xffL);
      }
      for (int i = 8; i < 16; i++) {
        lsb = (lsb << 8) | (digest[i] & 0xffL);
      }
      return new UUID(msb, lsb);
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-1 unavailable", e);
    }
  }

  private static byte[] uuidToBytes(final UUID uuid) {
    final byte[] bytes = new byte[16];
    final long msb = uuid.getMostSignificantBits();
    final long lsb = uuid.getLeastSignificantBits();
    for (int i = 0; i < 8; i++) {
      bytes[i] = (byte) (msb >>> (8 * (7 - i)));
      bytes[8 + i] = (byte) (lsb >>> (8 * (7 - i)));
    }
    return bytes;
  }
}

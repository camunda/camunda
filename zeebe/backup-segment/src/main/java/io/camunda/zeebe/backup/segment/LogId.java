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
import java.util.UUID;

/**
 * Identity of one partition's replicated log within a backup store: {@code (clusterId, tenantId,
 * partitionId)}.
 *
 * <p>Also defines the object-store key prefixes and manifest paths for that partition's streaming
 * backup objects, percent-encoding identifier segments per RFC 3986 (including lone {@code .} and
 * {@code ..} segments) and formatting partition IDs in ASCII independent of the JVM locale.
 */
public record LogId(String clusterId, String tenantId, int partitionId) {

  private static final String SNAPSHOT_MANIFEST_SUFFIX = ".json";

  public LogId {
    Objects.requireNonNull(clusterId, "clusterId");
    Objects.requireNonNull(tenantId, "tenantId");
    if (clusterId.isEmpty() || tenantId.isEmpty()) {
      throw new IllegalArgumentException("clusterId and tenantId must not be empty");
    }
    if (partitionId < 0) {
      throw new IllegalArgumentException(
          "partitionId must be non-negative, but got " + partitionId);
    }
  }

  /** {@code {cluster}/{tenant}/histories/}, the prefix of all history manifests for a tenant. */
  public static String historiesPrefix(final String clusterId, final String tenantId) {
    Objects.requireNonNull(clusterId, "clusterId");
    Objects.requireNonNull(tenantId, "tenantId");
    return KeyEncoding.encode(clusterId) + "/" + KeyEncoding.encode(tenantId) + "/histories/";
  }

  /** {@code {cluster}/{tenant}/{partition}/{history}/}, the prefix of one history's segments. */
  public String segmentsPrefix(final UUID historyId) {
    Objects.requireNonNull(historyId, "historyId");
    return partitionPrefix() + historyId + "/";
  }

  /** {@code {cluster}/{tenant}/histories/{history}/{partition}.json}. */
  public String historyManifestKey(final UUID historyId) {
    Objects.requireNonNull(historyId, "historyId");
    return historiesPrefix(clusterId, tenantId) + historyId + "/" + partitionId + ".json";
  }

  /** {@code {cluster}/{tenant}/{partition}/snapshots/}, the prefix of all archived snapshots. */
  public String snapshotsPrefix() {
    return partitionPrefix() + "snapshots/";
  }

  /** List this prefix to discover complete snapshots without enumerating their data files. */
  public String snapshotManifestsPrefix() {
    return snapshotsPrefix() + "manifests/";
  }

  /** Prefix of all archived snapshot data files, excluding manifests. */
  public String snapshotDataPrefix() {
    return snapshotsPrefix() + "data/";
  }

  /** {@code {cluster}/{tenant}/{partition}/snapshots/data/{snapshotId}/}. */
  public String snapshotPrefix(final String snapshotId) {
    Objects.requireNonNull(snapshotId, "snapshotId");
    return snapshotDataPrefix() + KeyEncoding.encode(snapshotId) + "/";
  }

  /** {@code {cluster}/{tenant}/{partition}/snapshots/manifests/{snapshotId}.json}. */
  public String snapshotManifestKey(final String snapshotId) {
    Objects.requireNonNull(snapshotId, "snapshotId");
    return snapshotManifestsPrefix() + KeyEncoding.encode(snapshotId) + SNAPSHOT_MANIFEST_SUFFIX;
  }

  /** Returns the decoded snapshot ID only for canonical manifest keys of this partition. */
  public Optional<String> tryParseSnapshotManifestKey(final String key) {
    final String prefix = snapshotManifestsPrefix();
    if (!key.startsWith(prefix) || !key.endsWith(SNAPSHOT_MANIFEST_SUFFIX)) {
      return Optional.empty();
    }
    return decodeSnapshotId(
        key.substring(prefix.length(), key.length() - SNAPSHOT_MANIFEST_SUFFIX.length()));
  }

  /**
   * Returns the original snapshot ID for a direct file under this partition's snapshot data prefix.
   */
  public Optional<String> tryParseSnapshotDataKey(final String key) {
    final String prefix = snapshotDataPrefix();
    if (!key.startsWith(prefix)) {
      return Optional.empty();
    }
    final int slash = key.indexOf('/', prefix.length());
    if (slash < 0 || slash == key.length() - 1 || slash != key.lastIndexOf('/')) {
      return Optional.empty();
    }
    return decodeSnapshotId(key.substring(prefix.length(), slash));
  }

  private static Optional<String> decodeSnapshotId(final String id) {
    try {
      return Optional.of(KeyEncoding.decodeCanonical(id));
    } catch (final IllegalArgumentException ignored) {
      return Optional.empty();
    }
  }

  private String partitionPrefix() {
    return KeyEncoding.encode(clusterId)
        + "/"
        + KeyEncoding.encode(tenantId)
        + "/"
        + partitionId
        + "/";
  }
}

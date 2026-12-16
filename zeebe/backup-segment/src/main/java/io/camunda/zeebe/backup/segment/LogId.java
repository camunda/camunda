/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.util.Objects;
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

  /** {@code {cluster}/{tenant}/{partition}/snapshots/{snapshotId}/}. */
  public String snapshotPrefix(final String snapshotId) {
    Objects.requireNonNull(snapshotId, "snapshotId");
    return snapshotsPrefix() + KeyEncoding.encode(snapshotId) + "/";
  }

  /** {@code {cluster}/{tenant}/{partition}/snapshots/{snapshotId}/manifest.json}. */
  public String snapshotManifestKey(final String snapshotId) {
    return snapshotPrefix(snapshotId) + "manifest.json";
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

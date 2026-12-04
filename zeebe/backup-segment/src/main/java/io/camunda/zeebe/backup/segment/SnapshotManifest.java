/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code manifest.json} of an archived snapshot. Written last and deleted first: a snapshot is
 * complete if and only if its manifest exists. Unknown JSON fields are ignored on read.
 */
public record SnapshotManifest(
    String snapshotId,
    long index,
    long term,
    long processedPosition,
    long minExportedPosition,
    long maxExportedPosition,
    long lastFollowupEventPosition,
    Optional<UUID> historyId,
    Instant uploadedAt,
    List<FileEntry> files) {

  public SnapshotManifest {
    Objects.requireNonNull(snapshotId, "snapshotId");
    if (snapshotId.isEmpty()) {
      throw new IllegalArgumentException("snapshotId must not be empty");
    }
    Objects.requireNonNull(historyId, "historyId");
    Objects.requireNonNull(uploadedAt, "uploadedAt");
    Objects.requireNonNull(files, "files");
    files = List.copyOf(files);
  }

  /** Whether this snapshot precedes {@code checkpointPosition} so log replay reaches it. */
  public boolean isBefore(final long checkpointPosition) {
    return processedPosition < checkpointPosition
        && lastFollowupEventPosition < checkpointPosition
        && maxExportedPosition < checkpointPosition;
  }

  public byte[] toJson() {
    return ManifestCodec.writeSnapshot(this);
  }

  public static SnapshotManifest fromJson(final byte[] json) throws IOException {
    Objects.requireNonNull(json, "json");
    return ManifestCodec.readSnapshot(json);
  }

  public record FileEntry(String name, long size) {
    public FileEntry {
      Objects.requireNonNull(name, "name");
      if (name.isEmpty()) {
        throw new IllegalArgumentException("name must not be empty");
      }
      if (size < 0) {
        throw new IllegalArgumentException("size must be non-negative, but got " + size);
      }
    }
  }
}

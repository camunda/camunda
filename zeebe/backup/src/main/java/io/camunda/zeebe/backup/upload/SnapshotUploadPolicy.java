/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.snapshots.PersistedSnapshot;
import java.time.Instant;
import java.util.Optional;

/**
 * Policy deciding whether a newly persisted local snapshot should be uploaded to {@link
 * SnapshotArchive} in the background.
 */
@FunctionalInterface
public interface SnapshotUploadPolicy {

  /**
   * Decides whether {@code snapshot} should be uploaded now.
   *
   * @param snapshot newly persisted local snapshot candidate
   * @param lastUploadedAt timestamp of the previous snapshot uploaded by this leader, or empty if
   *     none has been uploaded yet
   * @param now current wall-clock instant
   * @return {@code true} to upload {@code snapshot} now, {@code false} to skip it
   */
  boolean shouldUploadSnapshot(
      PersistedSnapshot snapshot, Optional<Instant> lastUploadedAt, Instant now);

  /** Policy that uploads every newly persisted local snapshot. */
  static SnapshotUploadPolicy uploadEverySnapshot() {
    return (snapshot, lastUploadedAt, now) -> true;
  }
}

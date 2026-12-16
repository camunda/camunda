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

/** Controls background uploads only; backups may still upload a snapshot on demand. */
@FunctionalInterface
public interface SnapshotUploadPolicy {

  boolean shouldUploadSnapshot(
      PersistedSnapshot snapshot, Optional<Instant> lastUploadedAt, Instant now);

  static SnapshotUploadPolicy uploadEverySnapshot() {
    return (snapshot, lastUploadedAt, now) -> true;
  }
}

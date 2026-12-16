/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStore;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Admission check shared by every store's {@link BackupStore#completeInProgress(Backup)}.
 * Completing an in-progress backup only rewrites its manifest and uploads nothing, so a backup that
 * carries snapshot or segment files would publish file sets whose objects were never written.
 */
public final class InProgressCompletion {

  private InProgressCompletion() {}

  /**
   * Returns {@code completion}'s result if {@code backup} carries no snapshot or segment files, and
   * otherwise a future failed with {@link IllegalArgumentException} without running it.
   */
  public static CompletableFuture<Void> withoutFiles(
      final Backup backup, final Supplier<CompletableFuture<Void>> completion) {
    final var snapshotFiles = backup.snapshot().names();
    final var segmentFiles = backup.segments().names();
    if (!snapshotFiles.isEmpty() || !segmentFiles.isEmpty()) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException(
              ("Expected to complete in-progress backup %s without files, but it has snapshot files"
                      + " %s and segment files %s; completing only writes the manifest, so they"
                      + " would never be uploaded")
                  .formatted(backup.id(), snapshotFiles, segmentFiles)));
    }
    return completion.get();
  }
}

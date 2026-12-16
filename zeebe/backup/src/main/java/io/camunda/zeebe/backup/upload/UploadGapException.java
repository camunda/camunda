/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.util.OptionalLong;

/**
 * Thrown when continuous log upload detects an unrecoverable compaction gap between the highest
 * uploaded Raft index (verified against both local {@link UploadProgress} and the {@link
 * io.camunda.zeebe.backup.api.ObjectStore}) and the earliest index still available in the local
 * journal.
 */
public final class UploadGapException extends RuntimeException {

  private final long expectedNextIndex;
  private final long journalFirstIndex;
  private final OptionalLong storeLastIndex;

  public UploadGapException(
      final long expectedNextIndex,
      final long journalFirstIndex,
      final OptionalLong storeLastIndex) {
    super(
        ("Unrecoverable log upload gap: expected next index %d, but local journal starts at %d"
                + " (object store latest index: %s). Log compaction is held and disk usage will"
                + " grow until the gap is resolved. To recover, either temporarily unset"
                + " log-upload-interval and take a backup whose checkpoint supersedes the gap, or"
                + " switch the backup store base path.")
            .formatted(
                expectedNextIndex,
                journalFirstIndex,
                storeLastIndex.isPresent() ? Long.toString(storeLastIndex.getAsLong()) : "none"));
    this.expectedNextIndex = expectedNextIndex;
    this.journalFirstIndex = journalFirstIndex;
    this.storeLastIndex = storeLastIndex;
  }

  public long expectedNextIndex() {
    return expectedNextIndex;
  }

  public long journalFirstIndex() {
    return journalFirstIndex;
  }

  public OptionalLong storeLastIndex() {
    return storeLastIndex;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Immutable progress point indicating how far committed Raft entries for a partition have been
 * uploaded to the backup object store.
 *
 * @param historyId active backup history identifier (non-blank)
 * @param index Raft log index of the last uploaded entry ({@code >= 1})
 * @param position highest application record position covered up through {@code index}, or empty if
 *     only non-record Raft entries have been uploaded so far
 * @param contiguous whether the uploaded log has remained gap-free since the previous confirmed
 *     backup boundary (used for range contiguity without overloading {@code firstLogPosition})
 */
public record UploadedPosition(
    String historyId, long index, OptionalLong position, boolean contiguous) {

  public UploadedPosition {
    Objects.requireNonNull(historyId, "historyId");
    if (historyId.isBlank()) {
      throw new IllegalArgumentException("Expected non-blank historyId");
    }
    if (index < 1L) {
      throw new IllegalArgumentException("Expected index >= 1, got " + index);
    }
    Objects.requireNonNull(position, "position");
    if (position.isPresent() && position.getAsLong() < 1L) {
      throw new IllegalArgumentException(
          "Expected position >= 1 when present, got " + position.getAsLong());
    }
  }

  /** Creates an {@link UploadedPosition} covering application records up to {@code position}. */
  public static UploadedPosition of(
      final String historyId, final long index, final long position, final boolean contiguous) {
    return new UploadedPosition(historyId, index, OptionalLong.of(position), contiguous);
  }

  /** Creates an {@link UploadedPosition} when only non-record Raft entries have been uploaded. */
  public static UploadedPosition withoutRecords(
      final String historyId, final long index, final boolean contiguous) {
    return new UploadedPosition(historyId, index, OptionalLong.empty(), contiguous);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A partition's checkpoints and backup ranges as committed by its stream processor. The {@code
 * revision} increases with every committed change, so of two snapshots the one with the higher
 * revision is the newer state.
 *
 * <p>A snapshot made by {@link #withCheckpoint} shares the checkpoints of the snapshot it appends
 * to instead of copying them, so appending a checkpoint, such as on every marker, takes constant
 * time and memory on the stream processor. Its checkpoints are only put together into one list by
 * {@link #checkpoints()}, when the snapshot is written. Snapshots are immutable, so appending to a
 * snapshot never changes it or another snapshot appended to it.
 */
public final class BackupMetadataSnapshot {

  private final long revision;
  private final List<BackupRange> ranges;

  /** The snapshot this one appends {@link #checkpoints} to, or {@code null} if it holds all. */
  private final @Nullable BackupMetadataSnapshot appendedTo;

  /** All checkpoints, or the one appended to {@link #appendedTo}. */
  private final List<Checkpoint> checkpoints;

  private final int checkpointCount;

  public BackupMetadataSnapshot(
      final long revision, final List<Checkpoint> checkpoints, final List<BackupRange> ranges) {
    this(revision, null, List.copyOf(checkpoints), List.copyOf(ranges));
  }

  private BackupMetadataSnapshot(
      final long revision,
      final @Nullable BackupMetadataSnapshot appendedTo,
      final List<Checkpoint> checkpoints,
      final List<BackupRange> ranges) {
    this.revision = revision;
    this.appendedTo = appendedTo;
    this.checkpoints = checkpoints;
    this.ranges = ranges;
    checkpointCount =
        appendedTo == null ? checkpoints.size() : appendedTo.checkpointCount + checkpoints.size();
  }

  /**
   * Returns the snapshot of {@code revision} that holds this snapshot's checkpoints followed by
   * {@code added}, and its ranges, sharing them instead of copying them.
   */
  public BackupMetadataSnapshot withCheckpoint(final long revision, final Checkpoint added) {
    return new BackupMetadataSnapshot(
        revision, this, List.of(Objects.requireNonNull(added, "added")), ranges);
  }

  public long revision() {
    return revision;
  }

  /**
   * Returns the checkpoints in the order they were added. For a snapshot made by {@link
   * #withCheckpoint}, they are put together on every call, in time linear in their number.
   */
  public List<Checkpoint> checkpoints() {
    if (appendedTo == null) {
      return checkpoints;
    }
    final List<Checkpoint> appended = new ArrayList<>();
    BackupMetadataSnapshot snapshot = this;
    while (snapshot.appendedTo != null) {
      appended.add(snapshot.checkpoints.getFirst());
      snapshot = snapshot.appendedTo;
    }
    final List<Checkpoint> all = new ArrayList<>(checkpointCount);
    all.addAll(snapshot.checkpoints);
    all.addAll(appended.reversed());
    return Collections.unmodifiableList(all);
  }

  public List<BackupRange> ranges() {
    return ranges;
  }

  @Override
  public boolean equals(final @Nullable Object other) {
    return this == other
        || other instanceof final BackupMetadataSnapshot snapshot
            && revision == snapshot.revision
            && checkpoints().equals(snapshot.checkpoints())
            && ranges.equals(snapshot.ranges);
  }

  @Override
  public int hashCode() {
    return Objects.hash(revision, checkpoints(), ranges);
  }

  @Override
  public String toString() {
    return "BackupMetadataSnapshot[revision=%d, checkpoints=%s, ranges=%s]"
        .formatted(revision, checkpoints(), ranges);
  }
}

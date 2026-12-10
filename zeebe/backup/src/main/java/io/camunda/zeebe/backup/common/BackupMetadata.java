/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Per-partition JSON manifest containing checkpoint metadata and pre-computed backup ranges. Synced
 * to the backup store on every mutation (backup confirmation, deletion).
 */
public record BackupMetadata(
    @JsonProperty("version") int version,
    @JsonProperty("partitionId") int partitionId,
    @JsonProperty("lastUpdated") Instant lastUpdated,
    @JsonProperty("checkpoints") List<CheckpointEntry> checkpoints,
    @JsonProperty("ranges") List<RangeEntry> ranges,
    @JsonProperty("clusterId") @JsonInclude(Include.NON_ABSENT) Optional<String> clusterId,
    @JsonProperty("tenantId") @JsonInclude(Include.NON_ABSENT) Optional<String> tenantId) {

  public static final int VERSION = 1;

  public BackupMetadata {
    clusterId = clusterId == null ? Optional.empty() : clusterId;
    tenantId = tenantId == null ? Optional.empty() : tenantId;
  }

  public BackupMetadata(
      final int version,
      final int partitionId,
      final Instant lastUpdated,
      final List<CheckpointEntry> checkpoints,
      final List<RangeEntry> ranges) {
    this(
        version, partitionId, lastUpdated, checkpoints, ranges, Optional.empty(), Optional.empty());
  }

  /**
   * A single checkpoint entry with full metadata.
   *
   * @param numberOfPartitions the number of partitions the group had when the marker was created;
   *     empty for backups, whose descriptor records it, and for markers created while scaling or
   *     before it was recorded
   */
  public record CheckpointEntry(
      @JsonProperty("checkpointId") long checkpointId,
      @JsonProperty("checkpointPosition") long checkpointPosition,
      @JsonProperty("checkpointTimestamp") Instant checkpointTimestamp,
      @JsonProperty("checkpointType") CheckpointType checkpointType,
      @JsonProperty("firstLogPosition") @JsonInclude(Include.NON_ABSENT)
          OptionalLong firstLogPosition,
      @JsonProperty("contiguous") @JsonInclude(Include.NON_ABSENT) Optional<Boolean> contiguous,
      @JsonProperty("numberOfPartitions") @JsonInclude(Include.NON_ABSENT)
          OptionalInt numberOfPartitions) {

    public CheckpointEntry {
      firstLogPosition = firstLogPosition == null ? OptionalLong.empty() : firstLogPosition;
      contiguous = contiguous == null ? Optional.empty() : contiguous;
      numberOfPartitions = numberOfPartitions == null ? OptionalInt.empty() : numberOfPartitions;
    }

    public CheckpointEntry(
        final long checkpointId,
        final long checkpointPosition,
        final Instant checkpointTimestamp,
        final CheckpointType checkpointType,
        final OptionalLong firstLogPosition,
        final Optional<Boolean> contiguous) {
      this(
          checkpointId,
          checkpointPosition,
          checkpointTimestamp,
          checkpointType,
          firstLogPosition,
          contiguous,
          OptionalInt.empty());
    }

    public CheckpointEntry(
        final long checkpointId,
        final long checkpointPosition,
        final Instant checkpointTimestamp,
        final CheckpointType checkpointType,
        final OptionalLong firstLogPosition) {
      this(
          checkpointId,
          checkpointPosition,
          checkpointTimestamp,
          checkpointType,
          firstLogPosition,
          Optional.empty());
    }

    /**
     * Returns the first log position if present, or -1 if not. -1 is the value for {@link
     * CheckpointType#MARKER} checkpoints
     */
    @JsonIgnore
    public long getFirstLogPositionOrDefault() {
      return firstLogPosition.orElse(-1L);
    }

    /**
     * Whether range contiguity with the previous backup was explicitly established independently of
     * {@code firstLogPosition} (e.g., streaming backups where {@code firstLogPosition} reflects a
     * newer standalone snapshot boundary while continuous {@code .seg} objects bridge from the
     * previous backup).
     */
    @JsonIgnore
    public boolean isExplicitlyContiguous() {
      return Boolean.TRUE.equals(contiguous.orElse(null));
    }
  }

  /** A contiguous backup range [start, end]. */
  public record RangeEntry(@JsonProperty("start") long start, @JsonProperty("end") long end) {}
}

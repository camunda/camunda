/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * Additional information about the backup that might be required for restoring or querying the
 * status
 */
public interface BackupDescriptor {
  /**
   * @return id of the snapshot included in the backup
   */
  Optional<String> snapshotId();

  /**
   * @return the position of the first known log entry included in the backup. Because we back up
   *     entire segments, the actual first log position might be lower. May be empty if the first
   *     log position is not known.
   */
  OptionalLong firstLogPosition();

  /**
   * @return the checkpoint position of the checkpoint included in the backup
   */
  long checkpointPosition();

  /**
   * The number of partitions configured in the system at the time the backup is taken. This is
   * useful when the system supports dynamic configuration and the system restores from a backup at
   * a time when the number of partitions was different.
   *
   * @return number of partitions at the time backup is taken.
   */
  int numberOfPartitions();

  /**
   * Describes the version of the broker that took the backup. This may be a semver version (for
   * example '8.1.0') or an arbitrary string (for example 'dev').
   *
   * <p>Including the version might be useful for backwards compatability, for example to restore
   * backups of an old broker.
   *
   * @return The version of the broker that took the backup.
   */
  String brokerVersion();

  /**
   * @return the timestamp at which the related checkpoint was created can be null for backups
   *     created before 8.9
   */
  Instant checkpointTimestamp();

  /**
   * @return the type of the checkpoint that triggered the backup
   */
  CheckpointType checkpointType();

  /**
   * @return the log history id for streaming-layout backups, or empty for legacy backups that copy
   *     segment files under {@code contents/}
   */
  default Optional<UUID> historyId() {
    return Optional.empty();
  }

  /**
   * @return the cluster id under which the streaming backup log and snapshots were uploaded, or
   *     empty for legacy backups
   */
  default Optional<String> clusterId() {
    return Optional.empty();
  }

  /**
   * @return the physical tenant id under which the streaming backup log and snapshots were
   *     uploaded, or empty for legacy backups
   */
  default Optional<String> tenantId() {
    return Optional.empty();
  }
}

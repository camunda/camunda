/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

public record BackupDescriptorImpl(
    Optional<String> snapshotId,
    OptionalLong firstLogPosition,
    long checkpointPosition,
    int numberOfPartitions,
    String brokerVersion,
    Instant checkpointTimestamp,
    @JsonDeserialize(using = CheckpointTypeDeserializer.class) CheckpointType checkpointType,
    @JsonInclude(Include.NON_ABSENT) Optional<UUID> historyId,
    @JsonInclude(Include.NON_ABSENT) Optional<String> clusterId,
    @JsonInclude(Include.NON_ABSENT) Optional<String> tenantId)
    implements BackupDescriptor {

  public BackupDescriptorImpl {
    snapshotId = snapshotId == null ? Optional.empty() : snapshotId;
    firstLogPosition = firstLogPosition == null ? OptionalLong.empty() : firstLogPosition;
    historyId = historyId == null ? Optional.empty() : historyId;
    clusterId = clusterId == null ? Optional.empty() : clusterId;
    tenantId = tenantId == null ? Optional.empty() : tenantId;
  }

  public BackupDescriptorImpl(
      final Optional<String> snapshotId,
      final OptionalLong firstLogPosition,
      final long checkpointPosition,
      final int numberOfPartitions,
      final String brokerVersion,
      final Instant checkpointTimestamp,
      final CheckpointType checkpointType) {
    this(
        snapshotId,
        firstLogPosition,
        checkpointPosition,
        numberOfPartitions,
        brokerVersion,
        checkpointTimestamp,
        checkpointType,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  public BackupDescriptorImpl(
      final String snapshotId,
      final long checkpointPosition,
      final int numberOfPartitions,
      final String brokerVersion,
      final Instant checkpointTimestamp,
      final CheckpointType checkpointType) {
    this(
        Optional.of(snapshotId),
        OptionalLong.empty(),
        checkpointPosition,
        numberOfPartitions,
        brokerVersion,
        checkpointTimestamp,
        checkpointType);
  }

  public BackupDescriptorImpl(
      final long checkpointPosition,
      final int numberOfPartitions,
      final String brokerVersion,
      final Instant checkpointTimestamp,
      final CheckpointType checkpointType) {
    this(
        Optional.empty(),
        OptionalLong.empty(),
        checkpointPosition,
        numberOfPartitions,
        brokerVersion,
        checkpointTimestamp,
        checkpointType);
  }

  public static BackupDescriptorImpl from(final BackupDescriptor descriptor) {
    return new BackupDescriptorImpl(
        descriptor.snapshotId(),
        descriptor.firstLogPosition(),
        descriptor.checkpointPosition(),
        descriptor.numberOfPartitions(),
        descriptor.brokerVersion(),
        descriptor.checkpointTimestamp(),
        descriptor.checkpointType(),
        descriptor.historyId(),
        descriptor.clusterId(),
        descriptor.tenantId());
  }

  public static BackupDescriptorImpl from(
      final Record<CheckpointRecord> record,
      final long latestBackupPosition,
      final int partitionCount) {
    final var snapshotId = record.getValue().getSnapshotId();
    return new BackupDescriptorImpl(
        snapshotId.isEmpty() ? Optional.empty() : Optional.of(snapshotId),
        OptionalLong.of(latestBackupPosition),
        record.getPosition(),
        partitionCount,
        record.getBrokerVersion(),
        Instant.ofEpochMilli(record.getTimestamp()),
        record.getValue().getCheckpointType());
  }

  /**
   * CheckpointType backwards compatibility deserializer to handle missing fields and properly
   * assign the {@link CheckpointType#MANUAL_BACKUP} value since checkpoints were previously
   * directly associated with backups
   */
  static class CheckpointTypeDeserializer extends JsonDeserializer<CheckpointType> {

    @Override
    public CheckpointType deserialize(final JsonParser p, final DeserializationContext ctx)
        throws IOException {
      final String value = p.getText();
      return CheckpointType.valueOf(value);
    }

    @Override
    public CheckpointType getNullValue(final DeserializationContext ctx) {
      return CheckpointType.MANUAL_BACKUP;
    }
  }
}

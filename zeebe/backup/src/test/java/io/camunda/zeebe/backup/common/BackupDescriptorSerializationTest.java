/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class BackupDescriptorSerializationTest {

  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new Jdk8Module()).registerModule(new JavaTimeModule());

  @Test
  void shouldRoundTripDescriptorWithStreamingLayoutFields() throws Exception {
    // given
    final var historyId = UUID.fromString("12345678-1234-5678-1234-567812345678");
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.of("10-1-5-100"),
            OptionalLong.of(42L),
            100L,
            3,
            "8.11.0",
            Instant.parse("2026-04-01T12:00:00Z"),
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(historyId),
            Optional.of("cluster-1"),
            Optional.of("tenant-a"));

    // when
    final String json = MAPPER.writeValueAsString(descriptor);
    final BackupDescriptorImpl decoded = MAPPER.readValue(json, BackupDescriptorImpl.class);

    // then
    assertThat(decoded).isEqualTo(descriptor);
    assertThat(json)
        .contains("\"historyId\":\"12345678-1234-5678-1234-567812345678\"")
        .contains("\"clusterId\":\"cluster-1\"")
        .contains("\"tenantId\":\"tenant-a\"");
  }

  @Test
  void shouldOmitAbsentStreamingLayoutFieldsFromDescriptorJson() throws Exception {
    // given
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.of("10-1-5-100"),
            OptionalLong.of(42L),
            100L,
            3,
            "8.10.0",
            Instant.parse("2026-04-01T12:00:00Z"),
            CheckpointType.MANUAL_BACKUP);

    // when
    final String json = MAPPER.writeValueAsString(descriptor);

    // then
    assertThat(json)
        .doesNotContain("historyId")
        .doesNotContain("clusterId")
        .doesNotContain("tenantId");
  }

  @Test
  void shouldDeserializeLegacyDescriptorJsonWithoutStreamingLayoutFields() throws Exception {
    // given
    final String legacyJson =
        """
        {
          "snapshotId": "10-1-5-100",
          "firstLogPosition": 42,
          "checkpointPosition": 100,
          "numberOfPartitions": 3,
          "brokerVersion": "8.10.0",
          "checkpointTimestamp": "2026-04-01T12:00:00Z",
          "checkpointType": "MANUAL_BACKUP"
        }
        """;

    // when
    final BackupDescriptorImpl decoded = MAPPER.readValue(legacyJson, BackupDescriptorImpl.class);

    // then
    assertThat(decoded.snapshotId()).contains("10-1-5-100");
    assertThat(decoded.firstLogPosition()).hasValue(42L);
    assertThat(decoded.historyId()).isEmpty();
    assertThat(decoded.clusterId()).isEmpty();
    assertThat(decoded.tenantId()).isEmpty();
  }

  @Test
  void shouldRoundTripBackupMetadataWithClusterAndTenantIds() throws Exception {
    // given
    final var metadata =
        new BackupMetadata(
            BackupMetadata.VERSION,
            1,
            Instant.parse("2026-04-01T12:00:00Z"),
            List.of(),
            List.of(),
            Optional.of("cluster-1"),
            Optional.of("tenant-a"));

    // when
    final String json = MAPPER.writeValueAsString(metadata);
    final BackupMetadata decoded = MAPPER.readValue(json, BackupMetadata.class);

    // then
    assertThat(decoded).isEqualTo(metadata);
    assertThat(json).contains("\"clusterId\":\"cluster-1\"").contains("\"tenantId\":\"tenant-a\"");
  }

  @Test
  void shouldOmitAbsentClusterAndTenantIdsFromBackupMetadataJson() throws Exception {
    // given
    final var metadata =
        new BackupMetadata(
            BackupMetadata.VERSION, 1, Instant.parse("2026-04-01T12:00:00Z"), List.of(), List.of());

    // when
    final String json = MAPPER.writeValueAsString(metadata);

    // then
    assertThat(json).doesNotContain("clusterId").doesNotContain("tenantId");
  }

  @Test
  void shouldDeserializeLegacyBackupMetadataWithoutClusterAndTenantIds() throws Exception {
    // given
    final String legacyJson =
        """
        {
          "version": 1,
          "partitionId": 2,
          "lastUpdated": "2026-04-01T12:00:00Z",
          "checkpoints": [],
          "ranges": []
        }
        """;

    // when
    final BackupMetadata decoded = MAPPER.readValue(legacyJson, BackupMetadata.class);

    // then
    assertThat(decoded.partitionId()).isEqualTo(2);
    assertThat(decoded.clusterId()).isEmpty();
    assertThat(decoded.tenantId()).isEmpty();
  }
}

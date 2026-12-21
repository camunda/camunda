/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.io.IOException;
import java.time.Instant;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

final class BackupMetadataUnknownFieldsTest {

  @Test
  void shouldIgnoreFieldsAddedByALaterVersion() throws IOException {
    // given metadata with an unknown field at every level, as a later version could write it
    final var json =
        """
        {
          "version": 1,
          "partitionId": 1,
          "lastUpdated": "2026-01-01T00:00:00Z",
          "addedToMetadata": "x",
          "checkpoints": [
            {
              "checkpointId": 10,
              "checkpointPosition": 100,
              "checkpointTimestamp": "2026-01-01T00:00:00Z",
              "checkpointType": "MARKER",
              "addedToCheckpoint": 42
            }
          ],
          "ranges": [{"start": 10, "end": 10, "addedToRange": true}]
        }
        """;

    // when
    final var metadata = BackupMetadataSyncer.MAPPER.readValue(json, BackupMetadata.class);

    // then the known fields are read and the unknown ones are dropped
    assertThat(metadata.checkpoints())
        .containsExactly(
            new CheckpointEntry(
                10,
                100,
                Instant.parse("2026-01-01T00:00:00Z"),
                CheckpointType.MARKER,
                OptionalLong.empty()));
    assertThat(metadata.ranges()).containsExactly(new RangeEntry(10, 10));
    assertThat(metadata.partitionId()).isEqualTo(1);
  }
}

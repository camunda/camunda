/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing.state;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * Guards the checkpoint state a marker is stored with across versions. An updated broker reads the
 * state an earlier version stored.
 *
 * <p>{@code compatibility/checkpoint-metadata-marker-8.10.13.msgpack} was written by the released
 * 8.10.13 {@link CheckpointMetadataValue}, before markers recorded the partitions they were taken
 * with. Do not regenerate it.
 */
final class CheckpointMetadataValueCompatibilityTest {

  @Test
  void shouldReadAMarkerStoredBeforeMarkersRecordedTheirPartitions() {
    // given
    final var bytes = fixture("checkpoint-metadata-marker-8.10.13.msgpack");
    final var value = new CheckpointMetadataValue();

    // when
    value.wrap(new UnsafeBuffer(bytes), 0, bytes.length);

    // then
    assertThat(value.getCheckpointPosition()).isEqualTo(150L);
    assertThat(value.getCheckpointType()).isEqualTo(CheckpointType.MARKER);
    assertThat(value.getNumberOfPartitions())
        .isEqualTo(CheckpointRecord.UNKNOWN_NUMBER_OF_PARTITIONS);
  }

  private static byte[] fixture(final String name) {
    try (final var stream =
        CheckpointMetadataValueCompatibilityTest.class.getResourceAsStream(
            "/compatibility/" + name)) {
      return Objects.requireNonNull(stream, "Missing fixture " + name).readAllBytes();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}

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
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Guards the backup metadata JSON that range restores read across versions. A restore reads
 * metadata that brokers of an earlier version may have written, and a backport has to write the
 * fields under the same names as later versions, or those cannot read it: the metadata reader
 * rejects unknown fields.
 *
 * <p>{@code compatibility/backup-metadata-8.10.13.json} was written by the released 8.10.13
 * serializer, before markers recorded the partitions they were taken with. Do not regenerate it.
 * {@code compatibility/backup-metadata-marker-partition-count.json} pins the format markers record
 * their partition count in; change it only together with a reader that still reads the old format.
 */
final class BackupMetadataCompatibilityTest {

  private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void shouldReadMetadataWrittenBeforeMarkersRecordedTheirPartitions() throws IOException {
    // given
    final var json = fixture("backup-metadata-8.10.13.json");

    // when
    final var metadata = BackupMetadataSyncer.MAPPER.readValue(json, BackupMetadata.class);

    // then - the marker is read without a partition count, so restores fall back to the backups
    assertThat(metadata).isEqualTo(metadataWithMarker(OptionalInt.empty()));
  }

  @Test
  void shouldReadTheRecordedPartitionsOfAMarker() throws IOException {
    // given
    final var json = fixture("backup-metadata-marker-partition-count.json");

    // when
    final var metadata = BackupMetadataSyncer.MAPPER.readValue(json, BackupMetadata.class);

    // then
    assertThat(metadata).isEqualTo(metadataWithMarker(OptionalInt.of(2)));
  }

  @Test
  void shouldWriteTheRecordedPartitionsOfAMarkerInThePinnedFormat() throws IOException {
    // given
    final var metadata = metadataWithMarker(OptionalInt.of(2));

    // when
    final var json = BackupMetadataSyncer.MAPPER.writeValueAsBytes(metadata);

    // then - a renamed or reshaped field makes the metadata unreadable for the other versions
    assertThat(BackupMetadataSyncer.MAPPER.readTree(json))
        .isEqualTo(
            BackupMetadataSyncer.MAPPER.readTree(
                fixture("backup-metadata-marker-partition-count.json")));
  }

  @Test
  void shouldWriteAMarkerWithoutRecordedPartitionsLikeBeforeTheyWereRecorded() throws IOException {
    // given - a marker created while scaling records no partition count
    final var metadata = metadataWithMarker(OptionalInt.empty());

    // when
    final var json = BackupMetadataSyncer.MAPPER.writeValueAsBytes(metadata);

    // then - versions before the partition count was recorded can still read it
    assertThat(BackupMetadataSyncer.MAPPER.readTree(json))
        .isEqualTo(BackupMetadataSyncer.MAPPER.readTree(fixture("backup-metadata-8.10.13.json")));
  }

  /** Backup 10, marker 15 with the given partition count and backup 20, of partition 1. */
  private static BackupMetadata metadataWithMarker(final OptionalInt numberOfPartitions) {
    return new BackupMetadata(
        BackupMetadata.VERSION,
        1,
        T.plusSeconds(30),
        List.of(
            new CheckpointEntry(
                10, 100, T.plusSeconds(10), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(1)),
            new CheckpointEntry(
                15,
                150,
                T.plusSeconds(15),
                CheckpointType.MARKER,
                OptionalLong.empty(),
                Optional.empty(),
                numberOfPartitions),
            new CheckpointEntry(
                20, 200, T.plusSeconds(20), CheckpointType.SCHEDULED_BACKUP, OptionalLong.of(101))),
        List.of(new RangeEntry(10, 20)));
  }

  private static byte[] fixture(final String name) {
    try (final var stream =
        BackupMetadataCompatibilityTest.class.getResourceAsStream("/compatibility/" + name)) {
      return Objects.requireNonNull(stream, "Missing fixture " + name).readAllBytes();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}

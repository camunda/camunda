/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class MetadataCodecTest {

  @Test
  void shouldNotWriteMetadataLargerThanTheReaderAccepts() {
    // given
    final var sample = sampleMetadata();
    final var identity = MetadataCodec.encodeIdentity(sample.logId());
    final var unknown = Map.of(900, new byte[16 * 1024 * 1024]);

    // when / then
    assertThatThrownBy(() -> MetadataCodec.encode(identity, sample.frameIndex(), unknown))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("maximum size");
  }

  @Test
  void shouldRoundTripMetadataPreservingUnknownKeys() throws BackupSegmentException.Corrupt {
    // given
    final var metadata = sampleMetadata();

    // when
    final var encoded = MetadataCodec.encode(metadata);
    final var decoded = MetadataCodec.decode(encoded, 500);

    // then
    assertThat(decoded).isEqualTo(metadata);
    assertThat(decoded.unknown()).containsOnlyKeys(900, 65535);
    assertThat(decoded.unknown().get(900)).containsExactly(1, 2, 3);
    assertThat(decoded.unknown().get(65535)).isEmpty();
  }

  @Test
  void shouldDefensivelyCopyUnknownMetadataValues() throws BackupSegmentException.Corrupt {
    // given
    final var decoded = MetadataCodec.decode(MetadataCodec.encode(sampleMetadata()), 500);

    // when
    decoded.unknown().get(900)[0] = 99;

    // then
    assertThat(decoded.unknown().get(900)).containsExactly(1, 2, 3);
  }

  @Test
  void shouldEncodeV1MetadataBlockAsFrozenBytes() {
    // given
    final var metadata = sampleMetadata();

    // when
    final var encoded = MetadataCodec.encode(metadata);

    // then
    assertThat(encoded).isEqualTo(frozenV1MetadataBytes());
  }

  @Test
  void shouldDecodeV1MetadataBlockFromFrozenBytes() throws BackupSegmentException {
    // given
    final var frozen = frozenV1MetadataBytes();

    // when
    final var decoded = MetadataCodec.decode(frozen, 500);

    // then
    assertThat(decoded).isEqualTo(sampleMetadata());
  }

  @Test
  void shouldRejectEmptyMetadataDirectoryMissingRequiredKeys() {
    // given
    final var emptyDirectory =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array();

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(emptyDirectory, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldRejectDuplicateMetadataKeys() {
    // given
    final var duplicateDirectory =
        ByteBuffer.allocate(4 + 20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) 500)
            .putInt(0)
            .putInt(0)
            .putShort((short) 500)
            .putInt(0)
            .putInt(0)
            .array();

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(duplicateDirectory, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("repeats key");
  }

  @Test
  void shouldRejectOverlappingNonEmptyMetadataExtents() {
    // given
    final var overlappingDirectory =
        ByteBuffer.allocate(4 + 20 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) 500)
            .putInt(0)
            .putInt(4)
            .putShort((short) 501)
            .putInt(1)
            .putInt(3)
            .putInt(0x11223344)
            .array();

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(overlappingDirectory, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("overlapping");
  }

  @Test
  void shouldRejectNonZeroFirstFrameOffset() {
    // given
    final var encoded =
        MetadataCodec.encode(
            new BackupSegmentMetadata(
                TestJournals.LOG_ID,
                List.of(new FrameIndexEntry(OptionalLong.of(1), 5)),
                Map.of()));

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(encoded, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("offset 0");
  }

  @ParameterizedTest
  @MethodSource("repeatedFirstPositionFrames")
  void shouldRejectRepeatedFirstPositionsAcrossRecordBearingFrames(
      final List<FrameIndexEntry> frames) {
    // given
    final var encoded =
        MetadataCodec.encode(new BackupSegmentMetadata(TestJournals.LOG_ID, frames, Map.of()));

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(encoded, 500))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessage("The .seg frame index has an invalid position 10");
  }

  @Test
  void shouldRejectUnpairedUtf16SurrogateInLogIdOnEncode() {
    // given
    final var metadata =
        new BackupSegmentMetadata(
            new LogId("bad-\uD800-cluster", "tenant", 1),
            List.of(new FrameIndexEntry(OptionalLong.of(1), 0)),
            Map.of());

    // when / then
    assertThatThrownBy(() -> MetadataCodec.encode(metadata))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectMalformedUtf8InIdentityOnDecode() {
    // given
    final var badUtf8Identity =
        ByteBuffer.allocate(4 + 2 + 2 + 2 + 1)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1)
            .putShort((short) 2)
            .put((byte) 0xFF)
            .put((byte) 0xFE)
            .putShort((short) 1)
            .put((byte) 't')
            .array();
    final var validFrameBytes =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(1L).putLong(0L).array();
    final var encoded =
        ByteBuffer.allocate(4 + 20 + badUtf8Identity.length + validFrameBytes.length)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putShort((short) BackupSegmentMetadata.KEY_IDENTITY)
            .putInt(0)
            .putInt(badUtf8Identity.length)
            .putShort((short) BackupSegmentMetadata.KEY_FRAME_INDEX)
            .putInt(badUtf8Identity.length)
            .putInt(validFrameBytes.length)
            .put(badUtf8Identity)
            .put(validFrameBytes)
            .array();

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(encoded, 100))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("UTF-8");
  }

  @Test
  void shouldRejectMetadataDirectoryExceedingMaximumUniqueU16Keys() {
    // given - 65,537 entries fits in blockLength, but u16 keys allow at most 65,536 entries
    final int impossibleCount = 0x1_0001;
    final var block = new byte[4 + impossibleCount * 10];
    ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).putInt(impossibleCount);

    // when / then
    assertThatThrownBy(() -> MetadataCodec.decode(block, 1))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("invalid count");
  }

  private static Stream<List<FrameIndexEntry>> repeatedFirstPositionFrames() {
    return Stream.of(
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.of(10), 120)),
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.empty(), 120),
            new FrameIndexEntry(OptionalLong.of(10), 240)));
  }

  private static BackupSegmentMetadata sampleMetadata() {
    return new BackupSegmentMetadata(
        TestJournals.LOG_ID,
        List.of(
            new FrameIndexEntry(OptionalLong.of(10), 0),
            new FrameIndexEntry(OptionalLong.empty(), 120),
            new FrameIndexEntry(OptionalLong.of(25), 240)),
        Map.of(900, new byte[] {1, 2, 3}, 65535, new byte[0]));
  }

  private static byte[] frozenV1MetadataBytes() {
    return hex(
        "04000000", // entryCount = 4
        "0100 00000000 1a000000", // key 1 (identity): offset 0, length 26
        "0200 1a000000 30000000", // key 2 (frame index): offset 26, length 48
        "8403 4a000000 03000000", // key 900: offset 74, length 3
        "ffff 4d000000 00000000", // key 65535: offset 77, length 0
        "03000000", // identity: partitionId = 3
        "0c00 636c757374657220612fc3bc", // clusterId = "cluster a/ü" (UTF-8)
        "0600 74656e616e74", // tenantId = "tenant"
        "0a00000000000000 0000000000000000", // frame 0: position 10, offset 0
        "ffffffffffffffff 7800000000000000", // frame 1: no records, offset 120
        "1900000000000000 f000000000000000", // frame 2: position 25, offset 240
        "010203"); // key 900 value
  }

  private static byte[] hex(final String... fields) {
    return HexFormat.of().parseHex(String.join("", fields).replace(" ", ""));
  }
}

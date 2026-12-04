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

import com.github.luben.zstd.ZstdOutputStreamNoFinalizer;
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class BackupSegmentCompatibilityTest {

  @Test
  void shouldSkipAndPreserveUnknownMetadataKeysViaOpen() throws IOException {
    final var journal = TestJournals.journal(List.of(1, 2), 1, 1);
    final var object =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(900, new byte[] {1, 2, 3}, 65535, new byte[0]));

    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final var all =
        BackupSegment.readAll(new ByteArrayInputStream(object), segment.footer().bodyLength());

    assertThat(segment.metadata().unknown()).containsOnlyKeys(900, 65535);
    assertThat(segment.metadata().unknown().get(900)).containsExactly(1, 2, 3);
    assertThat(segment.metadata().unknown().get(65535)).isEmpty();
    assertThat(segment.metadata().frameIndex())
        .containsExactly(new FrameIndexEntry(OptionalLong.of(1), 0));
    assertThat(all).isEqualTo(journal);
  }

  @Test
  void shouldOpenTypicalBrokerAndLargeRollupSegmentsInOneRangeFetch() throws IOException {
    // Realistic broker L0 (1 frame), 1 GiB L1 rollup (256 x 4 MiB frames), and ~4 GiB L1 rollup
    // (1,000 x 4 MiB frames) should all fit within the 16 KiB initial tail fetch (1 request).
    final var longIdentity =
        new LogId("prod-eu-central-cluster-01", "physical-tenant-default-01", 32);
    final var singleEntry = TestJournals.journal(List.of(1), 1, 1);
    final var baseObj = TestJournals.write(singleEntry, BackupSegmentLevel.BROKER, 1_000);
    final long bodyLen = BackupSegmentFooter.decode(baseObj).bodyLength();

    for (final int frameCount : List.of(1, 256, 1_000)) {
      final var frameIndex = new java.util.ArrayList<FrameIndexEntry>(frameCount);
      for (int i = 0; i < frameCount; i++) {
        frameIndex.add(new FrameIndexEntry(OptionalLong.of(i + 1L), i));
      }
      final var metadataBytes =
          MetadataCodec.encode(new BackupSegmentMetadata(longIdentity, frameIndex, Map.of()));
      final long syntheticBodyLen = Math.max(bodyLen, frameCount + 1L);
      final var footerBytes =
          FooterCodec.encode(
              new BackupSegmentFooter(
                  TestJournals.HISTORY,
                  new IndexRange(1, frameCount),
                  java.util.Optional.of(new PositionRange(1, frameCount)),
                  OptionalLong.of(1_000L + frameCount),
                  syntheticBodyLen,
                  (int) Crc32c.of(metadataBytes),
                  frameCount == 1 ? BackupSegmentLevel.BROKER : BackupSegmentLevel.ROLLUP,
                  BackupSegmentFooter.FORMAT_VERSION));

      final long objectSize = syntheticBodyLen + metadataBytes.length + footerBytes.length;
      final var trailer = new byte[metadataBytes.length + footerBytes.length];
      System.arraycopy(metadataBytes, 0, trailer, 0, metadataBytes.length);
      System.arraycopy(footerBytes, 0, trailer, metadataBytes.length, footerBytes.length);

      final var fetches = new AtomicInteger();
      final var segment =
          BackupSegment.open(
              objectSize,
              (offset, length) -> {
                fetches.incrementAndGet();
                final var chunk = new byte[(int) length];
                final long trailerStart = syntheticBodyLen;
                if (offset + length > trailerStart) {
                  final int srcStart = (int) Math.max(0, offset - trailerStart);
                  final int dstStart = (int) Math.max(0, trailerStart - offset);
                  final int copyLen = (int) (offset + length - Math.max(offset, trailerStart));
                  System.arraycopy(trailer, srcStart, chunk, dstStart, copyLen);
                }
                return chunk;
              });

      assertThat(fetches.get())
          .as("TAIL_GUESS=16 KiB should open %d-frame segment in 1 fetch", frameCount)
          .isEqualTo(1);
      assertThat(segment.logId()).isEqualTo(longIdentity);
      assertThat(segment.metadata().frameIndex()).hasSize(frameCount);
    }
  }

  @Test
  void shouldFetchOnceAtExactTailGuessBoundaryAndTwiceOneByteAbove() throws IOException {
    final var journal = TestJournals.journal(List.of(1), 1, 1);

    // Measure exact metadata overhead for one extra key (key 500 with 0-byte payload)
    final var baselineObj =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, new byte[0]));
    final int baselineMetaLen =
        baselineObj.length
            - BackupSegmentFooter.LENGTH
            - (int) BackupSegmentFooter.decode(baselineObj).bodyLength();
    final int exactFitPayloadLen =
        BackupSegment.TAIL_GUESS - BackupSegmentFooter.LENGTH - baselineMetaLen;

    // 1. Exact fit: metadataLength + FOOTER_LENGTH == TAIL_GUESS -> 1 range fetch
    final var exactPayload = new byte[exactFitPayloadLen];
    Arrays.fill(exactPayload, (byte) 0x3C);
    final var exactObj =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, exactPayload));
    final int exactMetaLen =
        exactObj.length
            - BackupSegmentFooter.LENGTH
            - (int) BackupSegmentFooter.decode(exactObj).bodyLength();
    assertThat(exactMetaLen + BackupSegmentFooter.LENGTH).isEqualTo(BackupSegment.TAIL_GUESS);

    final var fetches = new AtomicInteger();
    final var exactSegment =
        BackupSegment.open(
            exactObj.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(exactObj, (int) offset, (int) (offset + length));
            });
    assertThat(fetches.get()).isEqualTo(1);
    assertThat(exactSegment.metadata().unknown().get(500)).isEqualTo(exactPayload);

    // 2. One byte above: metadataLength < TAIL_GUESS, metadataLength + FOOTER_LENGTH == TAIL_GUESS
    // + 1 -> 2 fetches
    final var oneOverPayload = new byte[exactFitPayloadLen + 1];
    Arrays.fill(oneOverPayload, (byte) 0x4D);
    final var oneOverObj =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, oneOverPayload));
    final int oneOverMetaLen =
        oneOverObj.length
            - BackupSegmentFooter.LENGTH
            - (int) BackupSegmentFooter.decode(oneOverObj).bodyLength();
    assertThat(oneOverMetaLen).isLessThan(BackupSegment.TAIL_GUESS);
    assertThat(oneOverMetaLen + BackupSegmentFooter.LENGTH).isEqualTo(BackupSegment.TAIL_GUESS + 1);

    fetches.set(0);
    final var oneOverSegment =
        BackupSegment.open(
            oneOverObj.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(oneOverObj, (int) offset, (int) (offset + length));
            });
    assertThat(fetches.get()).isEqualTo(2);
    assertThat(oneOverSegment.metadata().unknown().get(500)).isEqualTo(oneOverPayload);

    // 3. Metadata strictly larger than TAIL_GUESS -> 2 fetches
    final var bigMeta = new byte[BackupSegment.TAIL_GUESS + 4096];
    Arrays.fill(bigMeta, (byte) 0x5A);
    final var bigObj =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, bigMeta));
    fetches.set(0);
    final var bigSegment =
        BackupSegment.open(
            bigObj.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(bigObj, (int) offset, (int) (offset + length));
            });
    assertThat(fetches.get()).isEqualTo(2);
    assertThat(bigSegment.metadata().unknown().get(500)).isEqualTo(bigMeta);
  }

  @Test
  void shouldClassifyShortFutureTrailersConsistentlyBetweenOpenAndReadFooter() throws IOException {
    final var shortV3 = new byte[] {'Z', 'S', 'E', 'G', 3};

    assertThatThrownBy(() -> BackupSegmentFooter.decode(shortV3))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .extracting(e -> ((BackupSegmentException.UnsupportedVersion) e).foundVersion())
        .isEqualTo(3);
    assertThatThrownBy(
            () -> BackupSegment.open(shortV3.length, BackupSegmentPropertyTest.range(shortV3)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .extracting(e -> ((BackupSegmentException.UnsupportedVersion) e).foundVersion())
        .isEqualTo(3);

    // Objects shorter than the 5-byte trailer signature are corrupt
    assertThatThrownBy(() -> BackupSegment.open(4, (o, l) -> new byte[(int) l]))
        .isInstanceOf(BackupSegmentException.Corrupt.class);

    // Objects with v1 magic/version but shorter than 78 bytes are corrupt
    final var shortV1 = new byte[] {'Z', 'S', 'E', 'G', 1};
    assertThatThrownBy(
            () -> BackupSegment.open(shortV1.length, BackupSegmentPropertyTest.range(shortV1)))
        .isInstanceOf(BackupSegmentException.Corrupt.class);

    final var object =
        TestJournals.write(TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 100);
    final var footer = BackupSegmentFooter.decode(object);

    // Flipped metadata byte fails metadata CRC32C check
    final var badMetadata = object.clone();
    badMetadata[(int) footer.bodyLength()] ^= 0x01;
    assertThatThrownBy(
            () ->
                BackupSegment.open(
                    badMetadata.length, BackupSegmentPropertyTest.range(badMetadata)))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Metadata CRC32C");

    // Higher version byte on full-size object fails with UnsupportedVersion
    final var future = object.clone();
    future[future.length - 1] = 2;
    assertThatThrownBy(
            () -> BackupSegment.open(future.length, BackupSegmentPropertyTest.range(future)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .hasMessageContaining("version 2");
  }

  @Test
  void shouldRejectCorruptEntryInsideValidZstdStream() throws IOException {
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();

    final var badChecksumBody = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(badChecksumBody)) {
      zstd.setChecksum(true);
      EntryCodec.write(
          zstd,
          new BackupSegmentEntry(
              entry.index(),
              entry.asqn(),
              entry.checksum() ^ 1L,
              TestJournals.bytes(entry.serializedRecord()),
              0,
              0));
    }
    final var body1 = badChecksumBody.toByteArray();
    assertThatThrownBy(() -> BackupSegment.readAll(new ByteArrayInputStream(body1), body1.length))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("checksum");

    final var badVersionBody = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(badVersionBody)) {
      zstd.setChecksum(true);
      zstd.write(99);
    }
    final var body2 = badVersionBody.toByteArray();
    assertThatThrownBy(() -> BackupSegment.readAll(new ByteArrayInputStream(body2), body2.length))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("frame version");
  }
}

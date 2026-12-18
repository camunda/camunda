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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupSegmentCompatibilityTest {

  @Test
  void shouldRejectOversizedMetadataBeforeFetchingIt() throws IOException {
    // given - a valid footer but an object size implying 16 MiB + 1 byte of metadata
    final var object =
        TestJournals.write(TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 1000);
    final long bodyLength = BackupSegmentFooter.decode(object).bodyLength();
    final long metadataLength = 16 * 1024 * 1024 + 1;
    final long objectSize = bodyLength + metadataLength + BackupSegmentFooter.LENGTH;
    final var tail = new byte[BackupSegment.TAIL_GUESS];
    System.arraycopy(object, 0, tail, tail.length - object.length, object.length);

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.open(
                    objectSize,
                    (offset, length) -> {
                      assertThat(offset).isEqualTo(objectSize - tail.length);
                      return tail;
                    }))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining(Long.toString(metadataLength));
  }

  @Test
  void shouldPreserveUnknownMetadataKeysWhenOpeningSegment() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 2), 1, 1);
    final var object =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(900, new byte[] {1, 2, 3}, 65535, new byte[0]));

    // when
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final var all = segment.readAll(new ByteArrayInputStream(object));

    // then
    assertThat(segment.metadata().unknown()).containsOnlyKeys(900, 65535);
    assertThat(segment.metadata().unknown().get(900)).containsExactly(1, 2, 3);
    assertThat(segment.metadata().unknown().get(65535)).isEmpty();
    assertThat(segment.metadata().frameIndex())
        .containsExactly(new FrameIndexEntry(OptionalLong.of(1), 0));
    assertThat(all).isEqualTo(journal);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 256, 1_000})
  void shouldOpenSegmentWithinTailGuessInSingleRangeFetch(final int frameCount) throws IOException {
    // given - broker L0 (1 frame), 1 GiB L1 rollup (256 frames), and ~4 GiB L1 rollup (1,000)
    final var longIdentity =
        new LogId("prod-eu-central-cluster-01", "physical-tenant-default-01", 32);
    final var singleEntry = TestJournals.journal(List.of(1), 1, 1);
    final var baseObj = TestJournals.write(singleEntry, BackupSegmentLevel.BROKER, 1_000);
    final long bodyLen = BackupSegmentFooter.decode(baseObj).bodyLength();

    final var frameIndex = new ArrayList<FrameIndexEntry>(frameCount);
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
                Optional.of(new PositionRange(1, frameCount)),
                OptionalLong.of(1_000L + frameCount),
                syntheticBodyLen,
                (int) Crc32c.of(metadataBytes),
                frameCount == 1 ? BackupSegmentLevel.BROKER : BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.BODY_FORMAT_VERSION,
                BackupSegmentFooter.FORMAT_VERSION));

    final long objectSize = syntheticBodyLen + metadataBytes.length + footerBytes.length;
    final var trailer = new byte[metadataBytes.length + footerBytes.length];
    System.arraycopy(metadataBytes, 0, trailer, 0, metadataBytes.length);
    System.arraycopy(footerBytes, 0, trailer, metadataBytes.length, footerBytes.length);
    final var fetches = new AtomicInteger();

    // when
    final var segment =
        BackupSegment.open(
            objectSize,
            (offset, length) -> {
              fetches.incrementAndGet();
              final var chunk = new byte[(int) length];
              if (offset + length > syntheticBodyLen) {
                final int srcStart = (int) Math.max(0, offset - syntheticBodyLen);
                final int dstStart = (int) Math.max(0, syntheticBodyLen - offset);
                final int copyLen = (int) (offset + length - Math.max(offset, syntheticBodyLen));
                System.arraycopy(trailer, srcStart, chunk, dstStart, copyLen);
              }
              return chunk;
            });

    // then
    assertThat(fetches.get()).isEqualTo(1);
    assertThat(segment.logId()).isEqualTo(longIdentity);
    assertThat(segment.metadata().frameIndex()).hasSize(frameCount);
  }

  @Test
  void shouldFetchOnceAtExactTailGuessBoundary() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final int exactFitPayloadLen = exactFitMetadataPayloadLength(journal);
    final var payload = new byte[exactFitPayloadLen];
    Arrays.fill(payload, (byte) 0x3C);
    final var object =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, payload));
    final int metaLen =
        object.length
            - BackupSegmentFooter.LENGTH
            - (int) BackupSegmentFooter.decode(object).bodyLength();
    assertThat(metaLen + BackupSegmentFooter.LENGTH).isEqualTo(BackupSegment.TAIL_GUESS);
    final var fetches = new AtomicInteger();

    // when
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then
    assertThat(fetches.get()).isEqualTo(1);
    assertThat(segment.metadata().unknown().get(500)).isEqualTo(payload);
  }

  @Test
  void shouldFetchTwiceWhenTrailerExceedsTailGuessByOneByte() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final int exactFitPayloadLen = exactFitMetadataPayloadLength(journal);
    final var payload = new byte[exactFitPayloadLen + 1];
    Arrays.fill(payload, (byte) 0x4D);
    final var object =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, payload));
    final int metaLen =
        object.length
            - BackupSegmentFooter.LENGTH
            - (int) BackupSegmentFooter.decode(object).bodyLength();
    assertThat(metaLen).isLessThan(BackupSegment.TAIL_GUESS);
    assertThat(metaLen + BackupSegmentFooter.LENGTH).isEqualTo(BackupSegment.TAIL_GUESS + 1);
    final var fetches = new AtomicInteger();

    // when
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then
    assertThat(fetches.get()).isEqualTo(2);
    assertThat(segment.metadata().unknown().get(500)).isEqualTo(payload);
  }

  @Test
  void shouldFetchTwiceAndRoundTripMetadataAtSizeLimit() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final int limit = 16 * 1024 * 1024;
    final var bigMeta = new byte[limit - metadataOverhead(journal)];
    Arrays.fill(bigMeta, (byte) 0x5A);
    final var object =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, bigMeta));
    assertThat(
            object.length
                - BackupSegmentFooter.decode(object).bodyLength()
                - BackupSegmentFooter.LENGTH)
        .isEqualTo(limit);
    final var fetches = new AtomicInteger();

    // when
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then
    assertThat(fetches.get()).isEqualTo(2);
    assertThat(segment.metadata().unknown().get(500)).isEqualTo(bigMeta);
  }

  @Test
  void shouldRejectShortFutureVersionTrailerConsistently() {
    // given
    final var shortV3 = new byte[] {'Z', 'S', 'E', 'G', 3};

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(shortV3))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(3);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
            });
    assertThatThrownBy(
            () -> BackupSegment.open(shortV3.length, BackupSegmentPropertyTest.range(shortV3)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(3);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
            });
  }

  @Test
  void shouldRejectObjectShorterThanTrailerSignatureAsCorrupt() {
    // given / when / then
    assertThatThrownBy(() -> BackupSegment.open(4, (o, l) -> new byte[(int) l]))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldRejectShortV1ObjectAsCorrupt() {
    // given
    final var shortV1 = new byte[] {'Z', 'S', 'E', 'G', 1};

    // when / then
    assertThatThrownBy(
            () -> BackupSegment.open(shortV1.length, BackupSegmentPropertyTest.range(shortV1)))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldRejectSegmentWithCorruptedMetadataChecksum() throws IOException {
    // given
    final var object =
        TestJournals.write(TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 100);
    final var footer = BackupSegmentFooter.decode(object);
    final var badMetadata = object.clone();
    badMetadata[(int) footer.bodyLength()] ^= 0x01;

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.open(
                    badMetadata.length, BackupSegmentPropertyTest.range(badMetadata)))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Metadata CRC32C");
  }

  @Test
  void shouldRejectFullSizedObjectWithHigherFormatVersion() throws IOException {
    // given
    final var object =
        TestJournals.write(TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 100);
    final var future = object.clone();
    future[future.length - 1] = 2;

    // when / then
    assertThatThrownBy(
            () -> BackupSegment.open(future.length, BackupSegmentPropertyTest.range(future)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(2);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
            })
        .hasMessageContaining("version 2");
  }

  @Test
  void shouldOpenTailAndServeRangesForUnsupportedBodyVersionButRejectBodyReads()
      throws IOException {
    // given - valid v1 tail with bodyFormatVersion = 2 and non-zstd body bytes
    final var nonZstdBody = new byte[] {(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF};
    final var metadataBytes =
        MetadataCodec.encode(
            new BackupSegmentMetadata(
                TestJournals.LOG_ID,
                List.of(new FrameIndexEntry(OptionalLong.of(10), 0)),
                Map.of()));
    final var footerBytes =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, 5),
                Optional.of(new PositionRange(10, 50)),
                OptionalLong.of(1_700_000_000_000L),
                nonZstdBody.length,
                (int) Crc32c.of(metadataBytes),
                BackupSegmentLevel.BROKER,
                2,
                BackupSegmentFooter.FORMAT_VERSION));
    final var object = new byte[nonZstdBody.length + metadataBytes.length + footerBytes.length];
    System.arraycopy(nonZstdBody, 0, object, 0, nonZstdBody.length);
    System.arraycopy(metadataBytes, 0, object, nonZstdBody.length, metadataBytes.length);
    System.arraycopy(
        footerBytes, 0, object, nonZstdBody.length + metadataBytes.length, footerBytes.length);
    final var fetches = new AtomicInteger();

    // when - tail-only operations succeed without touching the body format
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then - tail inspection and range calculation succeed
    assertThat(segment.logId()).isEqualTo(TestJournals.LOG_ID);
    assertThat(segment.footer().formatVersion()).isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
    assertThat(segment.footer().bodyFormatVersion()).isEqualTo(2);
    assertThat(segment.footer().indices()).isEqualTo(new IndexRange(1, 5));
    assertThat(segment.footer().positions()).isEqualTo(Optional.of(new PositionRange(10, 50)));
    assertThat(segment.frameRange(0)).isEqualTo(new BackupSegment.ByteRange(0, nonZstdBody.length));
    assertThat(segment.bodyRangeFrom(0))
        .contains(new BackupSegment.ByteRange(0, nonZstdBody.length));

    // and every body-reading method fails fast with UnsupportedVersion(BODY, 2, 1) and zero fetches
    fetches.set(0);
    assertUnsupportedBodyV2(() -> segment.openFrame(0));
    assertUnsupportedBodyV2(() -> segment.openEntriesFrom(0));
    assertUnsupportedBodyV2(() -> segment.openEntriesFrom(Long.MAX_VALUE));
    assertUnsupportedBodyV2(() -> segment.openEntries(new ByteArrayInputStream(nonZstdBody)));
    assertUnsupportedBodyV2(
        () -> segment.openEntries(new ByteArrayInputStream(nonZstdBody), nonZstdBody.length));
    assertUnsupportedBodyV2(() -> segment.readAll(new ByteArrayInputStream(nonZstdBody)));
    assertUnsupportedBodyV2(
        () -> BackupSegment.openEntries(new ByteArrayInputStream(nonZstdBody), segment.footer()));
    assertUnsupportedBodyV2(
        () -> BackupSegment.readAll(new ByteArrayInputStream(nonZstdBody), segment.footer()));
    assertUnsupportedBodyV2(
        () -> BackupSegment.openEntries(new ByteArrayInputStream(nonZstdBody), 4, 2));
    assertUnsupportedBodyV2(
        () -> BackupSegment.readAll(new ByteArrayInputStream(nonZstdBody), 4, 2));
    assertThat(fetches.get()).isZero();
  }

  @Test
  void shouldRejectEntryWithInvalidLengthInsideValidZstdStream() throws IOException {
    // given
    final var bodyOut = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      zstd.setChecksum(true);
      zstd.write(new byte[] {10, 0, 0, 0}); // below v1 28-byte minimum RecordData length
    }
    final var body = bodyOut.toByteArray();

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.readAll(
                    new ByteArrayInputStream(body),
                    body.length,
                    BackupSegmentFooter.BODY_FORMAT_VERSION))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("record length");
  }

  private static void assertUnsupportedBodyV2(final ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.BODY);
              assertThat(unsupported.foundVersion()).isEqualTo(2);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.BODY_FORMAT_VERSION);
            })
        .hasMessageContaining("body format version 2");
  }

  private static int exactFitMetadataPayloadLength(final List<BackupSegmentEntry> journal)
      throws IOException {
    return BackupSegment.TAIL_GUESS - BackupSegmentFooter.LENGTH - metadataOverhead(journal);
  }

  private static int metadataOverhead(final List<BackupSegmentEntry> journal) throws IOException {
    final var baselineObj =
        TestJournals.write(
            journal,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            Map.of(500, new byte[0]));
    return baselineObj.length
        - BackupSegmentFooter.LENGTH
        - (int) BackupSegmentFooter.decode(baselineObj).bodyLength();
  }
}

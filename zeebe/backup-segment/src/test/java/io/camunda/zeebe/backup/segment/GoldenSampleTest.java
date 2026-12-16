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

import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import io.camunda.zeebe.log.records.LogRecord;
import io.camunda.zeebe.log.records.LogRecordReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Frozen v1 {@code .seg} golden samples guarding against accidental wire-format drift.
 *
 * <p>Each frozen sample is decoded directly (without regenerating entries with today's SBE
 * encoders, so additive broker schema bumps do not break historical samples), rewritten from its
 * own frozen entries, and verified byte-for-byte on raw trailer layout (normalizing only
 * compression-dependent {@code bodyLength}, frame offsets, and derived CRCs so {@code zstd-jni}
 * compression-ratio upgrades remain compatible).
 *
 * <p>Set {@code GOLDEN_UPDATE=1} only on an intentional format-fixture refresh.
 */
final class GoldenSampleTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Path GOLDEN_DIR = Path.of("src/test/resources/golden");

  @Test
  void shouldDecodeAndLosslesslyRewriteFrozenBrokerV1Segment() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "broker-v1.seg.hex",
            () ->
                TestJournals.write(
                    TestJournals.journal(List.of(0, 2, 1, 3), 11, 100),
                    BackupSegmentLevel.BROKER,
                    1_000_000));

    // when
    final var segment =
        BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture));
    final var entries = segment.readAll(new ByteArrayInputStream(fixture));
    final var decoded =
        LogRecordReader.readAll(
            segment.logId().partitionId(),
            segment.openEntries(new ByteArrayInputStream(fixture)).records());
    final var rewritten = TestJournals.write(entries, BackupSegmentLevel.BROKER, 1_000_000);

    // then
    assertThat(segment.logId()).isEqualTo(TestJournals.LOG_ID);
    assertThat(segment.footer().historyId()).isEqualTo(TestJournals.HISTORY);
    assertThat(segment.footer().bodyFormatVersion())
        .isEqualTo(BackupSegmentFooter.BODY_FORMAT_VERSION);
    assertThat(segment.footer().formatVersion()).isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
    assertThat(segment.footer().indices()).isEqualTo(new IndexRange(11, 14));
    assertThat(segment.footer().positions()).isEqualTo(Optional.of(new PositionRange(100, 105)));
    assertThat(segment.footer().latestRecordTimestamp()).isEqualTo(OptionalLong.of(1_105L));
    assertThat(segment.footer().level()).isEqualTo(BackupSegmentLevel.BROKER);
    assertThat(segment.metadata().frameIndex())
        .containsExactly(new FrameIndexEntry(OptionalLong.of(100), 0));
    assertThat(entries).extracting(BackupSegmentEntry::index).containsExactly(11L, 12L, 13L, 14L);
    assertThat(decoded)
        .extracting(LogRecord::position)
        .containsExactly(100L, 101L, 102L, 103L, 104L, 105L);
    assertLosslessRewriteAndRawTrailer(fixture, rewritten, entries);
  }

  @Test
  void shouldDecodeAndLosslesslyRewriteFrozenNoRecordsV1Segment() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "no-records-v1.seg.hex",
            () ->
                TestJournals.write(
                    TestJournals.journal(List.of(0, 0), 1, 1),
                    BackupSegmentLevel.BROKER,
                    1_000_000));

    // when
    final var segment =
        BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture));
    final var entries = segment.readAll(new ByteArrayInputStream(fixture));
    final var rewritten = TestJournals.write(entries, BackupSegmentLevel.BROKER, 1_000_000);

    // then
    assertThat(segment.footer().indices()).isEqualTo(new IndexRange(1, 2));
    assertThat(segment.footer().positions()).isEmpty();
    assertThat(segment.footer().latestRecordTimestamp()).isEmpty();
    assertThat(segment.metadata().frameIndex())
        .containsExactly(new FrameIndexEntry(OptionalLong.empty(), 0));
    assertThat(entries).extracting(BackupSegmentEntry::index).containsExactly(1L, 2L);
    assertLosslessRewriteAndRawTrailer(fixture, rewritten, entries);
  }

  @Test
  void shouldDecodeAndLosslesslyRewriteFrozenMultiFrameRollupV1Segment() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "rollup-v1.seg.hex",
            () ->
                TestJournals.write(
                    TestJournals.journal(Collections.nCopies(12, 2), 1, 1),
                    BackupSegmentLevel.ROLLUP,
                    600));

    // when
    final var segment =
        BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture));
    final var entries = segment.readAll(new ByteArrayInputStream(fixture));
    final var ranged = segment.openEntriesFrom(7).readAll();
    final var rewritten = TestJournals.write(entries, BackupSegmentLevel.ROLLUP, 600);

    // then
    assertThat(segment.footer().level()).isEqualTo(BackupSegmentLevel.ROLLUP);
    assertThat(segment.footer().indices()).isEqualTo(new IndexRange(1, 12));
    assertThat(segment.footer().positions()).isEqualTo(Optional.of(new PositionRange(1, 24)));
    assertThat(segment.metadata().frameIndex().size()).isGreaterThan(3);
    assertThat(ranged).isNotEmpty();
    assertThat(entries).endsWith(ranged.toArray(BackupSegmentEntry[]::new));
    assertLosslessRewriteAndRawTrailer(fixture, rewritten, entries);
  }

  @Test
  void shouldPreserveUnknownMetadataInFrozenV1Segment() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "unknown-metadata-v1.seg.hex",
            () ->
                TestJournals.write(
                    TestJournals.journal(List.of(1, 2), 1, 1),
                    BackupSegmentLevel.BROKER,
                    1_000_000,
                    Map.of(900, new byte[] {0x01, 0x02, 0x03}, 65535, new byte[0])));

    // when
    final var segment =
        BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture));
    final var entries = segment.readAll(new ByteArrayInputStream(fixture));
    final var rewritten =
        TestJournals.write(
            entries,
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES,
            segment.metadata().unknown());

    // then
    assertThat(segment.metadata().unknown()).containsOnlyKeys(900, 65535);
    assertThat(segment.metadata().unknown().get(900)).containsExactly(1, 2, 3);
    assertThat(segment.metadata().unknown().get(65535)).isEmpty();
    assertThat(entries).extracting(BackupSegmentEntry::index).containsExactly(1L, 2L);
    assertLosslessRewriteAndRawTrailer(fixture, rewritten, entries);
  }

  @Test
  void shouldRejectFrozenUnsupportedVersionV2Segment() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "unsupported-version-v2.seg.hex",
            () -> {
              final var longerFutureFooter = new byte[100];
              longerFutureFooter[95] = 'Z';
              longerFutureFooter[96] = 'S';
              longerFutureFooter[97] = 'E';
              longerFutureFooter[98] = 'G';
              longerFutureFooter[99] = 2;
              return longerFutureFooter;
            });

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(fixture))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(2);
            });
    assertThatThrownBy(
            () -> BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(2);
            });
  }

  @Test
  void shouldOpenFrozenUnsupportedBodyVersionV2TailAndRejectBodyRead() throws IOException {
    // given
    final var fixture =
        loadOrRegenerate(
            "unsupported-body-v2.seg.hex",
            () -> {
              final var body = new byte[] {(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF};
              final var metadata =
                  MetadataCodec.encode(
                      new BackupSegmentMetadata(
                          TestJournals.LOG_ID,
                          List.of(new FrameIndexEntry(OptionalLong.of(10), 0)),
                          Map.of()));
              final var footer =
                  FooterCodec.encode(
                      new BackupSegmentFooter(
                          TestJournals.HISTORY,
                          new IndexRange(1, 5),
                          Optional.of(new PositionRange(10, 50)),
                          OptionalLong.of(1_700_000_000_000L),
                          body.length,
                          (int) Crc32c.of(metadata),
                          BackupSegmentLevel.BROKER,
                          2,
                          BackupSegmentFooter.FORMAT_VERSION));
              final var object = new byte[body.length + metadata.length + footer.length];
              System.arraycopy(body, 0, object, 0, body.length);
              System.arraycopy(metadata, 0, object, body.length, metadata.length);
              System.arraycopy(footer, 0, object, body.length + metadata.length, footer.length);
              return object;
            });

    // when
    final var segment =
        BackupSegment.open(fixture.length, BackupSegmentPropertyTest.range(fixture));

    // then - tail-only readers succeed, while body readers fail with UnsupportedVersion(BODY)
    assertThat(segment.logId()).isEqualTo(TestJournals.LOG_ID);
    assertThat(segment.footer().formatVersion()).isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
    assertThat(segment.footer().bodyFormatVersion()).isEqualTo(2);
    assertThat(segment.bodyRangeFrom(0)).contains(new BackupSegment.ByteRange(0, 4));
    assertThatThrownBy(() -> segment.readAll(new ByteArrayInputStream(fixture)))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.BODY);
              assertThat(unsupported.foundVersion()).isEqualTo(2);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.BODY_FORMAT_VERSION);
            });
  }

  private static void assertLosslessRewriteAndRawTrailer(
      final byte[] frozen, final byte[] rewritten, final List<BackupSegmentEntry> frozenEntries)
      throws IOException {
    final var frozenSeg =
        BackupSegment.open(frozen.length, BackupSegmentPropertyTest.range(frozen));
    final var rewrittenSeg =
        BackupSegment.open(rewritten.length, BackupSegmentPropertyTest.range(rewritten));
    final var rewrittenEntries = rewrittenSeg.readAll(new ByteArrayInputStream(rewritten));

    assertThat(rewrittenEntries).isEqualTo(frozenEntries);
    assertThat(normalizeMetadataBytes(rewritten, rewrittenSeg))
        .isEqualTo(normalizeMetadataBytes(frozen, frozenSeg));
    assertThat(normalizeFooterBytes(rewritten)).isEqualTo(normalizeFooterBytes(frozen));
    final int frameCount = frozenSeg.metadata().frameIndex().size();
    assertThat(rewrittenSeg.metadata().frameIndex()).hasSize(frameCount);
    for (int i = 0; i < frameCount; i++) {
      assertThat(decompressFrame(rewritten, rewrittenSeg.frameRange(i)))
          .as("raw decompressed entry bytes of frame %d", i)
          .isEqualTo(decompressFrame(frozen, frozenSeg.frameRange(i)));
    }
  }

  private static byte[] decompressFrame(final byte[] object, final BackupSegment.ByteRange range)
      throws IOException {
    try (var zstd =
        new ZstdInputStreamNoFinalizer(
            new ByteArrayInputStream(object, (int) range.offset(), (int) range.length()))) {
      return zstd.readAllBytes();
    }
  }

  /**
   * Encodes the raw metadata block with every frame's compressed offset normalized to {@code 0} so
   * raw binary directory layout, key order, identity encoding, and frame {@code firstPosition}
   * bytes are verified directly independent of zstd compression ratio changes.
   */
  private static byte[] normalizeMetadataBytes(final byte[] object, final BackupSegment segment) {
    final int start = (int) segment.footer().bodyLength();
    final int end = object.length - BackupSegmentFooter.LENGTH;
    final var rawMeta = Arrays.copyOfRange(object, start, end);
    final var buf = ByteBuffer.wrap(rawMeta).order(ByteOrder.LITTLE_ENDIAN);
    final int count = buf.getInt();
    final int valuesStart = 4 + count * 10;
    for (int i = 0; i < count; i++) {
      final int key = buf.getShort() & 0xFFFF;
      final int offset = buf.getInt();
      final int length = buf.getInt();
      if (key == BackupSegmentMetadata.KEY_FRAME_INDEX) {
        final int frameBytesStart = valuesStart + offset;
        for (int pos = 0; pos < length; pos += 16) {
          buf.putLong(frameBytesStart + pos + 8, 0L);
        }
      }
    }
    return rawMeta;
  }

  /**
   * Copies the raw 79-byte footer and zeros only compression-dependent {@code bodyLength} (56..64),
   * {@code metadataCrc32c} (64..68), and {@code footerCrc32c} (70..74).
   */
  private static byte[] normalizeFooterBytes(final byte[] object) {
    final var footer =
        Arrays.copyOfRange(object, object.length - BackupSegmentFooter.LENGTH, object.length);
    Arrays.fill(footer, 56, 68, (byte) 0);
    Arrays.fill(footer, 70, 74, (byte) 0);
    return footer;
  }

  private static byte[] loadOrRegenerate(final String name, final Generator generator)
      throws IOException {
    if ("1".equals(System.getenv("GOLDEN_UPDATE"))) {
      final var generated = generator.generate();
      Files.createDirectories(GOLDEN_DIR);
      Files.writeString(
          GOLDEN_DIR.resolve(name), HEX.formatHex(generated) + "\n", StandardCharsets.UTF_8);
      return generated;
    }
    try (var in = GoldenSampleTest.class.getResourceAsStream("/golden/" + name)) {
      assertThat(in).as("Missing golden fixture /golden/%s", name).isNotNull();
      final var hex = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
      return HEX.parseHex(hex);
    }
  }

  @FunctionalInterface
  private interface Generator {
    byte[] generate() throws IOException;
  }
}

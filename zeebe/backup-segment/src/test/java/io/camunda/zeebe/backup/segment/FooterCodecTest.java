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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class FooterCodecTest {

  private static final UUID HISTORY_ID = UUID.fromString("01960000-0000-7000-8000-000000000001");

  @Test
  void shouldEncodeFooterWithRfc9562UuidLittleEndianFieldsAndTrailingMagic()
      throws BackupSegmentException {
    // given
    final var footer =
        new BackupSegmentFooter(
            HISTORY_ID,
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.ROLLUP,
            BackupSegmentFooter.BODY_FORMAT_VERSION,
            BackupSegmentFooter.FORMAT_VERSION);

    // when
    final var encoded = FooterCodec.encode(footer);

    // then
    assertThat(encoded).hasSize(BackupSegmentFooter.LENGTH);
    final var uuidBuf = ByteBuffer.wrap(encoded, 0, 16).order(ByteOrder.BIG_ENDIAN);
    assertThat(new UUID(uuidBuf.getLong(), uuidBuf.getLong())).isEqualTo(HISTORY_ID);
    final var fields = ByteBuffer.wrap(encoded, 16, 63).order(ByteOrder.LITTLE_ENDIAN);
    assertThat(fields.getLong()).isEqualTo(10L);
    assertThat(fields.getLong()).isEqualTo(20L);
    assertThat(fields.getLong()).isEqualTo(100L);
    assertThat(fields.getLong()).isEqualTo(200L);
    assertThat(fields.getLong()).isEqualTo(1_700_000_000_000L);
    assertThat(fields.getLong()).isEqualTo(4096L);
    assertThat(fields.getInt()).isEqualTo(0x12345678);
    assertThat(fields.get() & 0xFF).isEqualTo(BackupSegmentLevel.ROLLUP.code());
    assertThat(fields.get() & 0xFF).isEqualTo(BackupSegmentFooter.BODY_FORMAT_VERSION);
    assertThat(new String(encoded, 74, 4, StandardCharsets.US_ASCII)).isEqualTo("ZSEG");
    assertThat(encoded[78] & 0xFF).isEqualTo(1);
    assertThat(BackupSegmentFooter.decode(encoded)).isEqualTo(footer);
  }

  @Test
  void shouldEncodeV1FooterAsFrozenBytes() {
    // given
    final var footer =
        new BackupSegmentFooter(
            HISTORY_ID,
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.ROLLUP,
            1,
            1);

    // when
    final var encoded = FooterCodec.encode(footer);

    // then
    assertThat(encoded).isEqualTo(frozenV1FooterBytes());
  }

  @Test
  void shouldDecodeV1FooterFromFrozenBytes() throws BackupSegmentException {
    // given
    final var frozen = frozenV1FooterBytes();
    final var expected =
        new BackupSegmentFooter(
            HISTORY_ID,
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.ROLLUP,
            1,
            1);

    // when
    final var decoded = BackupSegmentFooter.decode(frozen);

    // then
    assertThat(decoded).isEqualTo(expected);
  }

  @Test
  void shouldDecodeFooterWithHigherBodyFormatVersion() throws BackupSegmentException {
    // given - tail formatVersion is still v1 while bodyFormatVersion moved to v2
    final var futureBody =
        new BackupSegmentFooter(
            HISTORY_ID,
            new IndexRange(10, 20),
            Optional.of(new PositionRange(100, 200)),
            OptionalLong.of(1_700_000_000_000L),
            4096,
            0x12345678,
            BackupSegmentLevel.BROKER,
            2,
            BackupSegmentFooter.FORMAT_VERSION);
    final var encoded = FooterCodec.encode(futureBody);

    // when
    final var decoded = BackupSegmentFooter.decode(encoded);

    // then
    assertThat(decoded).isEqualTo(futureBody);
    assertThat(decoded.bodyFormatVersion()).isEqualTo(2);
    assertThat(decoded.formatVersion()).isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
  }

  @Test
  void shouldRoundTripNegativeOneTimestampWhenRecordsExist() throws IOException {
    // given
    final var entry = TestJournals.entryWithTimestamp(1, 1, -1L);
    final var out = new ByteArrayOutputStream();

    // when
    final BackupSegmentFooter writtenFooter;
    try (var writer = BackupSegmentWriter.open(out, TestJournals.LOG_ID, TestJournals.HISTORY)) {
      writer.append(entry);
      writtenFooter = writer.finish();
    }
    final var decoded = BackupSegmentFooter.decode(out.toByteArray());

    // then
    assertThat(writtenFooter.positions()).isEqualTo(Optional.of(new PositionRange(1, 1)));
    assertThat(writtenFooter.latestRecordTimestamp()).isEqualTo(OptionalLong.of(-1L));
    assertThat(decoded).isEqualTo(writtenFooter);
  }

  @Test
  void shouldRejectNonSentinelTimestampWhenSegmentHasNoRecords() {
    // given
    final var encoded = FooterCodec.encode(noRecordFooter());
    ByteBuffer.wrap(encoded, 48, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(12345L);
    final int recomputedCrc = (int) Crc32c.of(encoded, 0, 70);
    ByteBuffer.wrap(encoded, 70, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(recomputedCrc);

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(encoded))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("latestRecordTimestamp");
  }

  @ParameterizedTest
  @CsvSource({"120, 2", "5, 3"})
  void shouldRejectHigherFormatVersionsEvenWhenFooterLengthChanges(
      final int totalLength, final int version) {
    // given
    final var footer = new byte[totalLength];
    footer[totalLength - 5] = 'Z';
    footer[totalLength - 4] = 'S';
    footer[totalLength - 3] = 'E';
    footer[totalLength - 2] = 'G';
    footer[totalLength - 1] = (byte) version;

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(footer))
        .isInstanceOf(BackupSegmentException.UnsupportedVersion.class)
        .satisfies(
            e -> {
              final var unsupported = (BackupSegmentException.UnsupportedVersion) e;
              assertThat(unsupported.scope())
                  .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
              assertThat(unsupported.foundVersion()).isEqualTo(version);
              assertThat(unsupported.supportedVersion())
                  .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
            });
  }

  @Test
  void shouldRejectFooterWithInvalidMagic() {
    // given
    final var badMagic = new byte[] {'B', 'A', 'D', '!', 2};

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(badMagic))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("magic");
  }

  @Test
  void shouldRejectFooterWithCorruptedChecksum() {
    // given
    final var flipped = FooterCodec.encode(noRecordFooter());
    flipped[20] ^= 0x01;

    // when / then
    assertThatThrownBy(() -> BackupSegmentFooter.decode(flipped))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("CRC32C");
  }

  private static BackupSegmentFooter noRecordFooter() {
    return new BackupSegmentFooter(
        TestJournals.HISTORY,
        new IndexRange(1, 2),
        Optional.empty(),
        OptionalLong.empty(),
        100,
        0,
        BackupSegmentLevel.BROKER,
        BackupSegmentFooter.BODY_FORMAT_VERSION,
        BackupSegmentFooter.FORMAT_VERSION);
  }

  private static byte[] frozenV1FooterBytes() {
    return hex(
        "01960000000070008000000000000001", // historyId (RFC 9562, big-endian)
        "0a00000000000000", // firstIndex = 10
        "1400000000000000", // lastIndex = 20
        "6400000000000000", // firstPosition = 100
        "c800000000000000", // lastPosition = 200
        "0068e5cf8b010000", // latestRecordTimestamp = 1_700_000_000_000
        "0010000000000000", // bodyLength = 4096
        "78563412", // metadataCrc32c = 0x12345678
        "01", // level = ROLLUP
        "01", // bodyFormatVersion = 1
        "f8088e0d", // footerCrc32c of bytes [0, 70)
        "5a534547", // magic "ZSEG"
        "01"); // formatVersion = 1
  }

  private static byte[] hex(final String... fields) {
    return HexFormat.of().parseHex(String.join("", fields).replace(" ", ""));
  }
}

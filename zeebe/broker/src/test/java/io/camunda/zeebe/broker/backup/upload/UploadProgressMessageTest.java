/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.upload.UploadedPosition;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class UploadProgressMessageTest {

  @Test
  void shouldRoundTripContiguousMessageWithPositionPreservingBufferPosition() {
    // given
    final var original =
        new UploadProgressMessage(7L, UploadedPosition.of("hist-abc-123", 42L, 9001L, true));
    final var encoded = original.encode();
    final int initialPos = encoded.position();

    // when
    final var decoded = UploadProgressMessage.decode(encoded);

    // then
    assertThat(decoded).contains(original);
    assertThat(encoded.position()).isEqualTo(initialPos);
  }

  @Test
  void shouldRoundTripNonContiguousMessageWithoutRecords() {
    // given
    final var original =
        new UploadProgressMessage(0L, UploadedPosition.withoutRecords("hist-utf8-λ", 1L, false));

    // when
    final var decoded = UploadProgressMessage.decode(original.encode());

    // then
    assertThat(decoded).contains(original);
  }

  @Test
  void shouldRejectTruncatedPayload() {
    // given
    final var valid =
        new UploadProgressMessage(3L, UploadedPosition.of("hist-1", 10L, 20L, true)).encode();
    final var truncated = ByteBuffer.allocate(valid.remaining() - 1);
    truncated.put(valid.array(), 0, valid.remaining() - 1).flip();

    // when / then
    assertThat(UploadProgressMessage.decode(truncated)).isEmpty();
    assertThat(UploadProgressMessage.decode(ByteBuffer.allocate(0))).isEmpty();
  }

  @Test
  void shouldRejectPayloadWithTrailingBytes() {
    // given
    final var valid =
        new UploadProgressMessage(3L, UploadedPosition.of("hist-1", 10L, 20L, true)).encode();
    final var withTrailing = ByteBuffer.allocate(valid.remaining() + 1);
    withTrailing.put(valid.array(), 0, valid.remaining()).put((byte) 0).flip();

    // when / then
    assertThat(UploadProgressMessage.decode(withTrailing)).isEmpty();
  }

  @Test
  void shouldRejectUnsupportedVersionAndInvalidFieldValues() {
    // given
    final var base =
        new UploadProgressMessage(3L, UploadedPosition.of("hist-1", 10L, 20L, true)).encode();

    final var badVersion = ByteBuffer.wrap(base.array().clone());
    badVersion.put(0, (byte) 2);

    final var badTerm = ByteBuffer.wrap(base.array().clone()).order(ByteOrder.LITTLE_ENDIAN);
    badTerm.putLong(1, -1L);

    final var badIndex = ByteBuffer.wrap(base.array().clone()).order(ByteOrder.LITTLE_ENDIAN);
    badIndex.putLong(9, 0L);

    final var badPos = ByteBuffer.wrap(base.array().clone()).order(ByteOrder.LITTLE_ENDIAN);
    badPos.putLong(17, 0L);

    final var badFlags = ByteBuffer.wrap(base.array().clone());
    badFlags.put(25, (byte) 0x02);

    final var badUtf8 = ByteBuffer.wrap(base.array().clone());
    badUtf8.put(30, (byte) 0xFF);

    // when / then
    assertThat(UploadProgressMessage.decode(badVersion)).isEmpty();
    assertThat(UploadProgressMessage.decode(badTerm)).isEmpty();
    assertThat(UploadProgressMessage.decode(badIndex)).isEmpty();
    assertThat(UploadProgressMessage.decode(badPos)).isEmpty();
    assertThat(UploadProgressMessage.decode(badFlags)).isEmpty();
    assertThat(UploadProgressMessage.decode(badUtf8)).isEmpty();
  }

  @Test
  void shouldRejectNegativeTermOnConstruction() {
    // when / then
    assertThatThrownBy(() -> new UploadProgressMessage(-1L, UploadedPosition.of("h", 1L, 1L, true)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRoundTripHistoryIdAtMaximumUtf8Length() {
    // given
    final var original =
        new UploadProgressMessage(1L, UploadedPosition.of("h".repeat(1024), 1L, 1L, true));

    // when
    final var decoded = UploadProgressMessage.decode(original.encode());

    // then
    assertThat(decoded).contains(original);
  }

  @Test
  void shouldRejectEncodingHistoryIdAboveMaximumUtf8Length() {
    // given
    final var message =
        new UploadProgressMessage(1L, UploadedPosition.of("h".repeat(1025), 1L, 1L, true));

    // when / then
    assertThatThrownBy(message::encode).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldMeasureHistoryIdLimitInUtf8BytesNotCharacters() {
    // given - 512 two-byte characters are exactly 1024 bytes, 513 are 1026 bytes
    final var atLimit =
        new UploadProgressMessage(1L, UploadedPosition.of("λ".repeat(512), 1L, 1L, true));
    final var aboveLimit =
        new UploadProgressMessage(1L, UploadedPosition.of("λ".repeat(513), 1L, 1L, true));

    // when / then
    assertThat(UploadProgressMessage.decode(atLimit.encode())).contains(atLimit);
    assertThatThrownBy(aboveLimit::encode).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectDecodingHistoryLengthAboveMaximum() {
    // given - declared and actual length 1025 agree, so only the maximum check can reject it
    final var payload = encodeWithHistoryBytes(new byte[1025]);

    // when / then
    assertThat(UploadProgressMessage.decode(payload)).isEmpty();
  }

  @Test
  void shouldDecodeHistoryLengthEqualToMaximum() {
    // given
    final var historyBytes = "h".repeat(1024).getBytes(StandardCharsets.UTF_8);

    // when
    final var decoded = UploadProgressMessage.decode(encodeWithHistoryBytes(historyBytes));

    // then
    assertThat(decoded).isPresent();
    assertThat(decoded.get().progress().historyId()).hasSize(1024);
  }

  @Test
  void shouldRejectDecodingZeroHistoryLength() {
    // when / then
    assertThat(UploadProgressMessage.decode(encodeWithHistoryBytes(new byte[0]))).isEmpty();
  }

  private static ByteBuffer encodeWithHistoryBytes(final byte[] historyBytes) {
    final var buffer = ByteBuffer.allocate(30 + historyBytes.length).order(ByteOrder.LITTLE_ENDIAN);
    buffer.put(UploadProgressMessage.VERSION);
    buffer.putLong(1L);
    buffer.putLong(1L);
    buffer.putLong(1L);
    buffer.put((byte) 1);
    buffer.putInt(historyBytes.length);
    buffer.put(historyBytes);
    buffer.flip();
    return buffer;
  }
}

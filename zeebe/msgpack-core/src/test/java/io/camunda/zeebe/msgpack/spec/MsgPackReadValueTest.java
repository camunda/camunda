/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class MsgPackReadValueTest {

  @Test
  void shouldReadAStringAsAViewOnTheBuffer() {
    // given
    final var reader = readerOf((byte) 0xa2, 'a', 'b');

    // when
    final var value = reader.readString();

    // then
    assertThat(value.capacity()).isEqualTo(2);
    assertThat(value.getStringWithoutLengthUtf8(0, 2)).isEqualTo("ab");
    assertThat(reader.getOffset()).isEqualTo(3);
  }

  @Test
  void shouldReadAStringIntoTheGivenTarget() {
    // given
    final var reader = readerOf((byte) 0xa2, 'a', 'b');
    final var target = new UnsafeBuffer(new byte[0]);

    // when
    final var value = reader.readString(target);

    // then
    assertThat(value).isSameAs(target);
    assertThat(value.getStringWithoutLengthUtf8(0, 2)).isEqualTo("ab");
  }

  @Test
  void shouldReadABinaryAsAViewOnTheBuffer() {
    // given
    final var reader = readerOf((byte) 0xc4, 0x01, (byte) 0xff);

    // when
    final var value = reader.readBinary();

    // then
    assertThat(value.capacity()).isEqualTo(1);
    assertThat(value.getByte(0)).isEqualTo((byte) 0xff);
    assertThat(reader.getOffset()).isEqualTo(3);
  }

  @Test
  void shouldReadACompleteValueAsAViewOnTheBuffer() {
    // given a map with one nil key and one nil value
    final var reader = readerOf((byte) 0x81, (byte) 0xc0, (byte) 0xc0);

    // when
    final var value = reader.readRaw();

    // then
    assertThat(value.capacity()).isEqualTo(3);
    assertThat(reader.getOffset()).isEqualTo(3);
  }

  @Test
  void shouldRejectATruncatedString() {
    // given
    final var reader = readerOf((byte) 0xa5, 'a');

    // when - then
    assertThatThrownBy(reader::readString)
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected a value that ends at offset 6, but the input has only 2 bytes");
  }

  @Test
  void shouldRejectATruncatedBinary() {
    // given
    final var reader = readerOf((byte) 0xc4, 0x05, (byte) 0xff);

    // when - then
    assertThatThrownBy(reader::readBinary)
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected a value that ends at offset 7, but the input has only 3 bytes");
  }

  @Test
  void shouldRejectATruncatedValue() {
    // given
    final var reader = readerOf((byte) 0xa5, 'a');

    // when - then
    assertThatThrownBy(reader::readRaw)
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected a value that ends at offset 6, but the input has only 2 bytes");
  }

  @Test
  void shouldDecodeAStringAsUtf8() {
    // given a two byte encoding of the euro sign
    final var reader = readerOf((byte) 0xa3, (byte) 0xe2, (byte) 0x82, (byte) 0xac);

    // when
    final var value = reader.readStringUtf8();

    // then
    assertThat(value).isEqualTo("\u20ac");
    assertThat(reader.getOffset()).isEqualTo(4);
  }

  @Test
  void shouldKeepAReplacementCharacterThatIsPartOfTheText() {
    // given the UTF-8 encoding of U+FFFD itself
    final var reader = readerOf((byte) 0xa3, (byte) 0xef, (byte) 0xbf, (byte) 0xbd);

    // when
    final var value = reader.readStringUtf8();

    // then
    assertThat(value).isEqualTo("\uFFFD");
  }

  @Test
  void shouldRejectAStringThatIsNotValidUtf8() {
    // given a two byte string that starts an invalid sequence
    final var reader = readerOf((byte) 0xa2, (byte) 0xc3, (byte) 0x28);

    // when - then
    assertThatThrownBy(reader::readStringUtf8)
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Invalid UTF-8 in string");
  }

  @Test
  void shouldReadAnIntThatFitsInTheRange() {
    // given
    final var reader = readerOf((byte) 0x7f);

    // when - then
    assertThat(reader.readInt()).isEqualTo(127);
  }

  @Test
  void shouldRejectAnIntThatIsOutOfRange() {
    // given the smallest unsigned 64 bit value above the int range
    final var reader = readerOf((byte) 0xcf, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00);

    // when - then
    assertThatThrownBy(reader::readInt)
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected an int value, but got 4294967296, which is out of range");
  }

  @Test
  void shouldEncodeAJavaStringLikeItsBytes() {
    // given
    final var text = "a\u20ac\ud83d\ude00";

    // when
    final var length = MsgPackWriter.getEncodedStringLength(text);
    final var buffer = new UnsafeBuffer(new byte[length]);
    final var written = new MsgPackWriter().wrap(buffer, 0).writeString(text);

    // then
    assertThat(written).isEqualTo(length);
    final var reader = new MsgPackReader().wrap(buffer, 0, length);
    assertThat(reader.readStringUtf8()).isEqualTo(text);
    assertThat(reader.getOffset()).isEqualTo(length);
    assertThat(length)
        .isEqualTo(
            MsgPackWriter.getEncodedStringLength(text.getBytes(StandardCharsets.UTF_8).length));
  }

  @Test
  void shouldEncodeAnUnpairedSurrogateLikeStringGetBytes() {
    // given a lone high surrogate, which String.getBytes(UTF_8) encodes as '?'
    final var text = "a\ud83d";

    // when
    final var length = MsgPackWriter.getEncodedStringLength(text);
    final var buffer = new UnsafeBuffer(new byte[length]);
    new MsgPackWriter().wrap(buffer, 0).writeString(text);

    // then
    assertThat(length)
        .isEqualTo(
            MsgPackWriter.getEncodedStringLength(text.getBytes(StandardCharsets.UTF_8).length));
  }

  /** Builds a reader over the given bytes, cast like {@link ByteArrayBuilder#add(int...)}. */
  private static MsgPackReader readerOf(final int... given) {
    final byte[] bytes = new byte[given.length];
    for (int i = 0; i < given.length; i++) {
      bytes[i] = (byte) given[i];
    }
    return new MsgPackReader().wrap(new UnsafeBuffer(bytes), 0, bytes.length);
  }
}

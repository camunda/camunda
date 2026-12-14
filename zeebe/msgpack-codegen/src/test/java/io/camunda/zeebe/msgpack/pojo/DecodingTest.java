/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.msgpack.MsgpackPropertyException;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.msgpack.spec.MsgpackReaderException;
import io.camunda.zeebe.msgpack.value.BaseValue;
import java.util.ArrayList;
import java.util.List;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class DecodingTest {

  @Test
  void shouldReturnTheValueWhenItIsSet() {
    // given
    final String value = "set";

    // when
    final String result = Decoding.required(value, "key");

    // then
    assertThat(result).isSameAs(value);
  }

  @Test
  void shouldFailLikeAnUnsetLegacyPropertyWhenTheValueIsNull() {
    // given
    final var legacy = new LongProperty("key");
    final Throwable legacyFailure =
        org.assertj.core.api.Assertions.catchThrowable(legacy::getValue);

    // when
    final Throwable failure =
        org.assertj.core.api.Assertions.catchThrowable(() -> Decoding.required(null, "key"));

    // then
    assertThat(failure)
        .isExactlyInstanceOf(MsgpackPropertyException.class)
        .isExactlyInstanceOf(legacyFailure.getClass())
        .hasMessage(legacyFailure.getMessage());
    assertThat(((MsgpackPropertyException) failure).getProperty()).isEqualTo("key");
    assertThatThrownBy(() -> Decoding.required(null, "key"))
        .hasMessage(
            "Property 'key' is invalid: Expected a value or default value to be specified, but has nothing");
  }

  @Test
  void shouldHashANullBufferAsZeroAndAnEmptyBufferAsOne() {
    // then
    assertThat(Decoding.contentHash(null)).isZero();
    assertThat(Decoding.contentHash(new UnsafeBuffer(new byte[0]))).isEqualTo(1);
  }

  @Test
  void shouldHashTheBytesOfABufferLikeArraysHashCode() {
    // given
    final byte[] bytes = {1, -2, 3, 127, -128};

    // when
    final int hash = Decoding.contentHash(new UnsafeBuffer(bytes));

    // then the sign of a byte counts and so does its position
    assertThat(hash).isEqualTo(java.util.Arrays.hashCode(bytes));
    assertThat(hash)
        .isNotEqualTo(Decoding.contentHash(new UnsafeBuffer(new byte[] {-2, 1, 3, 127, -128})));
  }

  @Test
  void shouldResetTheTargetOfACopyBeforeReadingIntoIt() {
    // given
    final var source = new RecordingValue();
    final var target = new RecordingValue();

    // when
    Decoding.copyValue(source, target);

    // then
    assertThat(target.events).containsExactly("reset", "read");
  }

  @Test
  void shouldRejectAValueThatEndsAfterTheBuffer() {
    // given a string header of 5 bytes, and only 1 byte of payload
    final var buffer = new UnsafeBuffer(new byte[] {(byte) 0xa5, 'a'});
    final var reader = new MsgPackReader();
    reader.wrap(buffer, 0, buffer.capacity());

    // then
    assertThatThrownBy(() -> Decoding.skipValue(reader))
        .hasMessage("Expected a value that ends at offset 6, but the input has only 2 bytes");
    reader.wrap(buffer, 0, buffer.capacity());
    assertThatThrownBy(() -> Decoding.readRaw(reader))
        .hasMessage("Expected a value that ends at offset 6, but the input has only 2 bytes");

    // and when a str32 length overflows the offset into a negative int
    final var overflow =
        new UnsafeBuffer(new byte[] {(byte) 0xdb, 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
    reader.wrap(overflow, 0, overflow.capacity());
    assertThatThrownBy(() -> Decoding.skipValue(reader))
        .hasMessageContaining("but the input has only 5 bytes");
  }

  @Test
  void shouldSkipAValueThatEndsAtTheEndOfTheBuffer() {
    // given
    final var buffer = new UnsafeBuffer(new byte[] {(byte) 0xa2, 'a', 'b'});
    final var reader = new MsgPackReader();
    reader.wrap(buffer, 0, buffer.capacity());

    // when
    Decoding.skipValue(reader);

    // then
    assertThat(reader.getOffset()).isEqualTo(3);
  }

  @Test
  void shouldRejectSkippedBytesThatExtendPastTheBuffer() {
    // given a buffer with 2 bytes
    final var buffer = new UnsafeBuffer(new byte[] {'a', 'b'});
    final var reader = new MsgPackReader();

    // when skipping up to the exact end, it succeeds
    reader.wrap(buffer, 0, buffer.capacity());
    Decoding.skipBytes(reader, 2);
    assertThat(reader.getOffset()).isEqualTo(2);

    // when skipping past the end, it fails with MsgpackReaderException
    reader.wrap(buffer, 0, buffer.capacity());
    assertThatThrownBy(() -> Decoding.skipBytes(reader, 3))
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected a value that ends at offset 3, but the input has only 2 bytes");

    // and when the length overflows the offset into a negative int
    reader.wrap(buffer, 0, buffer.capacity());
    reader.skipBytes(1);
    assertThatThrownBy(() -> Decoding.skipBytes(reader, Integer.MAX_VALUE))
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessageContaining("but the input has only 2 bytes");
  }

  @Test
  void shouldMatchTheFullEnumNameRatherThanItsPrefix() {
    // given a shorter name that is a prefix of the first declared constant
    final var names = new UnsafeBuffer[] {Decoding.encodedKey("ONES"), Decoding.encodedKey("ONE")};
    final var buffer = new UnsafeBuffer(new byte[] {(byte) 0xa3, 'O', 'N', 'E'});
    final var reader = new MsgPackReader().wrap(buffer, 0, buffer.capacity());

    // when
    final var value = Decoding.readEnum(reader, SampleEnum.class, names, SampleEnum.values());

    // then
    assertThat(value).isEqualTo(SampleEnum.ONE);
  }

  @Test
  void shouldRejectATruncatedOrOverflowingEnumName() {
    // given
    final var names = new UnsafeBuffer[] {Decoding.encodedKey("ONES"), Decoding.encodedKey("ONE")};
    final var values = SampleEnum.values();
    final var reader = new MsgPackReader();

    // when the enum string is truncated
    final var truncated = new UnsafeBuffer(new byte[] {(byte) 0xa5, 'O'});
    reader.wrap(truncated, 0, truncated.capacity());
    assertThatThrownBy(() -> Decoding.readEnum(reader, SampleEnum.class, names, values))
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessage("Expected a value that ends at offset 6, but the input has only 2 bytes");

    // and when a str32 enum length overflows the offset
    final var overflow =
        new UnsafeBuffer(new byte[] {(byte) 0xdb, 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
    reader.wrap(overflow, 0, overflow.capacity());
    assertThatThrownBy(() -> Decoding.readEnum(reader, SampleEnum.class, names, values))
        .isInstanceOf(MsgpackReaderException.class)
        .hasMessageContaining("but the input has only 5 bytes");
  }

  private enum SampleEnum {
    ONES,
    ONE
  }

  /** Writes and reads a nil, and records what is done to it. */
  private static final class RecordingValue extends BaseValue {
    private final List<String> events = new ArrayList<>();

    @Override
    public void writeJSON(final StringBuilder builder) {
      builder.append("null");
    }

    @Override
    public int write(final MsgPackWriter writer) {
      return writer.writeNil();
    }

    @Override
    public void read(final MsgPackReader reader) {
      events.add("read");
      reader.skipValue();
    }

    @Override
    public int getEncodedLength() {
      return 1;
    }

    @Override
    public void reset() {
      events.add("reset");
    }
  }
}

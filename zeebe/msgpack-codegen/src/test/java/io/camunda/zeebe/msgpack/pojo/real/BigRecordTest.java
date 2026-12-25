/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.real;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A big record with every supported field type (including both holder and boxed required longs and
 * ints), compiled by the build's annotation processor and compared with the {@link LegacyBigRecord}
 * it replaces: same bytes in both directions, same failures and the same string when a property
 * without a default is unset.
 */
final class BigRecordTest {

  @Test
  void shouldStoreTheSameBytesAsTheLegacyRecord() {
    // given
    final var legacy = legacyExcept("");
    final var generated = filledExcept("");

    // when
    final var bytes = write(generated);

    // then
    assertThat(bytes).isEqualTo(write(legacy));
    assertThat(generated.getLength()).isEqualTo(legacy.getLength()).isEqualTo(bytes.length);
    assertThat(generated).isEqualTo(filledExcept("")).hasSameHashCodeAs(filledExcept(""));
  }

  @Test
  void shouldReadWhatTheLegacyRecordWrote() {
    // given
    final var bytes = write(legacyExcept(""));
    final var generated = filledExcept("key");

    // when
    generated.wrap(new UnsafeBuffer(bytes), 0, bytes.length);

    // then
    assertThat(write(generated)).isEqualTo(bytes);
    assertThat(generated).isEqualTo(filledExcept("")).hasToString(legacyExcept("").toString());
  }

  @Test
  void shouldReadTheWholeBufferWithWrap() {
    // given
    final var bytes = write(legacyExcept(""));
    final var generated = filledExcept("key");

    // when
    generated.wrap(new UnsafeBuffer(bytes));

    // then
    assertThat(generated).isEqualTo(filledExcept(""));
  }

  @Test
  void shouldBeEqualToItselfEvenWhenAPropertyIsUnset() {
    // given a record with an unset property without a default
    final var unset = filledExcept("key");

    // when / then calling equals on the same instance succeeds and returns true
    assertThat(unset.equals(unset)).isTrue();
  }

  @Test
  void shouldBeReadByTheLegacyRecord() {
    // given
    final var bytes = write(filledExcept(""));
    final var legacy = legacyExcept("key");

    // when
    legacy.wrap(new UnsafeBuffer(bytes), 0, bytes.length);

    // then
    assertThat(write(legacy)).isEqualTo(bytes);
  }

  @Test
  void shouldReuseTheBinaryViewEvenWhenTheNextValueIsEmpty() {
    // given
    final var record = filledExcept("");
    final var view = record.data.get();
    final var empty = filledExcept("");
    empty.data.set(new UnsafeBuffer(new byte[0]));
    final var bytes = write(empty);
    final var legacy = new LegacyBigRecord();
    legacy.wrap(new UnsafeBuffer(bytes), 0, bytes.length);

    // when
    record.wrap(new UnsafeBuffer(bytes));

    // then
    assertThat(record.data.get()).isSameAs(view);
    assertThat(view.capacity()).isZero();
    assertThat(write(record)).isEqualTo(write(legacy));
    assertThat(record).hasToString(legacy.toString());

    // when
    record.reset();

    // then
    assertThat(record.data.isSet()).isFalse();
    assertThat(catchThrowable(record.data::get)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldCopyTheSelectedSliceIndependentlyOfItsSource() {
    // given
    final var source = filledExcept("data");
    final var bytes = new byte[] {0, 1, 2, 3};
    final var wrapper = new UnsafeBuffer(bytes);
    source.data.set(wrapper, 1, 2);
    wrapper.wrap(new byte[] {4});
    final var target = filledExcept("data");

    // when
    target.copyFrom(source);
    bytes[1] = 9;

    // then
    assertThat(source.data.get().getByte(0)).isEqualTo((byte) 9);
    assertThat(target).isEqualTo(filledExcept("")).isNotEqualTo(source);
  }

  @Test
  void shouldCopyDeeply() {
    // given
    final var source = filledExcept("");
    final var expected = write(source);
    final var target = filledExcept("key");

    // when
    target.copyFrom(source);
    source.reset();

    // then
    assertThat(write(target)).isEqualTo(expected);
  }

  @Test
  void shouldBeUnsetAfterAReset() {
    // given
    final var generated = filledExcept("");

    // when
    generated.reset();

    // then
    assertThat(catchThrowable(() -> write(generated))).hasMessageContaining("is invalid");
    assertThat(generated.toString()).doesNotContain("\"key\":", "\"active\":", "\"data\":");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "key",
        "parentKey",
        "partitionId",
        "index",
        "active",
        "kind",
        "name",
        "data",
        "payload",
        "raw"
      })
  void shouldFailToWriteLikeTheLegacyRecordWhenARequiredPropertyIsUnset(final String unset) {
    // given
    final var legacy = legacyExcept(unset);
    final var generated = filledExcept(unset);

    // when
    final var legacyFailure = catchThrowable(() -> write(legacy));
    final var failure = catchThrowable(() -> write(generated));
    final var legacyLengthFailure = catchThrowable(legacy::getLength);
    final var lengthFailure = catchThrowable(generated::getLength);

    // then
    assertThat(failure)
        .isExactlyInstanceOf(legacyFailure.getClass())
        .hasMessage(legacyFailure.getMessage())
        .hasMessageContaining("Property '%s' is invalid".formatted(unset));
    assertThat(lengthFailure)
        .isExactlyInstanceOf(legacyLengthFailure.getClass())
        .hasMessage(legacyLengthFailure.getMessage());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "key",
        "parentKey",
        "partitionId",
        "index",
        "active",
        "kind",
        "name",
        "data",
        "payload",
        "raw"
      })
  void shouldFailToReadLikeTheLegacyRecordWhenARequiredKeyIsMissing(final String missing) {
    // given a message of a fully set record, without one key
    final var message = withoutKey(write(legacyExcept("")), missing);

    // when
    final var legacyFailure =
        catchThrowable(
            () -> new LegacyBigRecord().wrap(new UnsafeBuffer(message), 0, message.length));
    final var failure =
        catchThrowable(() -> filledExcept("").wrap(new UnsafeBuffer(message), 0, message.length));

    // then
    assertThat(failure.getCause())
        .isExactlyInstanceOf(legacyFailure.getCause().getClass())
        .hasMessage(legacyFailure.getCause().getMessage())
        .hasMessage("Property '%s' has no valid value".formatted(missing));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "key",
        "parentKey",
        "partitionId",
        "index",
        "active",
        "kind",
        "name",
        "data",
        "payload",
        "raw"
      })
  void shouldPrintCopyAndCompareLikeTheLegacyRecordWhenARequiredPropertyIsUnset(
      final String unset) {
    // given
    final var legacy = legacyExcept(unset);
    final var generated = filledExcept(unset);
    final var target = filledExcept("");

    // when
    target.copyFrom(generated);
    final var legacyFailure = catchThrowable(() -> legacy.equals(legacyExcept(unset)));
    final var failure = catchThrowable(() -> generated.equals(filledExcept(unset)));

    // then like ObjectValue, the unset property is left out of the string
    assertThat(generated.toString())
        .isEqualTo(legacy.toString())
        .doesNotContain("\"%s\"".formatted(unset));
    assertThat(target).hasToString(generated.toString());
    assertThat(failure)
        .isExactlyInstanceOf(legacyFailure.getClass())
        .hasMessage(legacyFailure.getMessage());
    assertThat(catchThrowable(() -> filledExcept("").equals(generated)))
        .hasMessage(legacyFailure.getMessage());
    assertThat(generated.hashCode()).isNotEqualTo(filledExcept("").hashCode());
  }

  @Test
  void shouldFailToGetAnUnsetLongOrIntLikeTheLegacyRecord() {
    // given
    final var legacy = legacyExcept("parentKey");

    // then the holder throws an IllegalStateException, as it does not know the property key
    assertThat(catchThrowable(() -> filledExcept("key").getKey()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Expected a value or default value to be specified, but has nothing");
    assertThat(catchThrowable(() -> filledExcept("partitionId").getPartitionId()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Expected a value or default value to be specified, but has nothing");

    // and the boxed getters throw the exact MsgpackPropertyException of the legacy record
    assertThat(catchThrowable(() -> filledExcept("parentKey").getParentKey()))
        .isExactlyInstanceOf(catchThrowable(legacy::getParentKey).getClass())
        .hasMessage(catchThrowable(legacy::getParentKey).getMessage());
    assertThat(catchThrowable(() -> filledExcept("index").getIndex()))
        .isExactlyInstanceOf(catchThrowable(legacyExcept("index")::getIndex).getClass())
        .hasMessageContaining("'index'");
  }

  @Test
  void shouldKeepAnUnknownPropertyLikeTheLegacyRecord() {
    // given a message of a fully set record with one extra key that the record does not declare
    final var message = withExtraKey(write(legacyExcept("")), "futureField");

    // when both records read it
    final var legacy = new LegacyBigRecord();
    legacy.wrap(new UnsafeBuffer(message), 0, message.length);
    final var generated = filledExcept("");
    generated.wrap(new UnsafeBuffer(message), 0, message.length);

    // then both write it back after the declared properties, with the same bytes and string
    assertThat(write(generated)).isEqualTo(write(legacy));
    assertThat(generated.toString()).isEqualTo(legacy.toString());
  }

  /** A non-nullable enum has a default, but cannot be written once it is assigned null. */
  @Test
  void shouldFailToWriteANullEnumThatHasADefault() throws Exception {
    // given
    final var generated = filledExcept("");
    final var state = generated.getClass().getDeclaredField("state");
    state.setAccessible(true);
    state.set(generated, null);

    // when
    final var failure = catchThrowable(() -> write(generated));
    final var lengthFailure = catchThrowable(generated::getLength);

    // then
    assertThat(failure)
        .hasMessage(
            "Property 'state' is invalid: Expected a value or default value to be set before writing, but has nothing");
    assertThat(lengthFailure)
        .hasMessage(
            "Property 'state' is invalid: Expected a value or default value to be specified, but has nothing");
  }

  private static HolderBigRecord filledExcept(final String skipped) {
    final var record = new HolderBigRecord();
    record.fillExcept(skipped);
    return record;
  }

  private static LegacyBigRecord legacyExcept(final String skipped) {
    final var legacy = new LegacyBigRecord();
    legacy.fillExcept(skipped);
    return legacy;
  }

  private static byte[] write(final BufferWriter value) {
    final var buffer = new ExpandableArrayBuffer();
    final int length = value.write(buffer, 0);
    return Arrays.copyOf(buffer.byteArray(), length);
  }

  /** The same map with one extra entry that the record does not declare. */
  private static byte[] withExtraKey(final byte[] message, final String key) {
    final var reader = new MsgPackReader();
    reader.wrap(new UnsafeBuffer(message), 0, message.length);
    final int size = reader.readMapHeader();
    final var out = new ExpandableArrayBuffer();
    final var writer = new MsgPackWriter().wrap(out, 0);
    writer.writeMapHeader(size + 1);
    for (int i = 0; i < size; i++) {
      final int start = reader.getOffset();
      final int keyLength = reader.readStringLength();
      reader.skipBytes(keyLength);
      reader.skipValue();
      writer.writeRaw(reader.getBuffer(), start, reader.getOffset() - start);
    }
    writer.writeString(new UnsafeBuffer(key.getBytes(StandardCharsets.UTF_8)));
    writer.writeInteger(1234567L);
    return Arrays.copyOf(out.byteArray(), writer.getOffset());
  }

  /** The same map without the entry of one key. */
  private static byte[] withoutKey(final byte[] message, final String key) {
    final var reader = new MsgPackReader();
    reader.wrap(new UnsafeBuffer(message), 0, message.length);
    final int size = reader.readMapHeader();
    final var out = new ExpandableArrayBuffer();
    final var writer = new MsgPackWriter().wrap(out, 0);
    writer.writeMapHeader(size - 1);
    for (int i = 0; i < size; i++) {
      final int start = reader.getOffset();
      final int keyLength = reader.readStringLength();
      final var name = reader.getBuffer().getStringWithoutLengthUtf8(reader.getOffset(), keyLength);
      reader.skipBytes(keyLength);
      reader.skipValue();
      if (!name.equals(key)) {
        writer.writeRaw(reader.getBuffer(), start, reader.getOffset() - start);
      }
    }
    return Arrays.copyOf(out.byteArray(), writer.getOffset());
  }
}

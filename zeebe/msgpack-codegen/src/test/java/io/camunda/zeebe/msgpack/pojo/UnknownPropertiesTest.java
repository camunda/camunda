/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import java.util.Arrays;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class UnknownPropertiesTest {

  @Test
  void shouldReleaseBorrowedInputOnClear() {
    // given
    final var input = new UnsafeBuffer(new byte[] {(byte) 0xa1, 'k', 1});
    final var reader = new MsgPackReader().wrap(input, 0, input.capacity());
    reader.skipBytes(reader.readStringLength());
    final var unknown = new UnknownProperties();
    unknown.readEntry(reader, 0);
    final var output =
        new UnsafeBuffer(new byte[input.capacity()]) {
          private DirectBuffer entry;

          @Override
          public void putBytes(
              final int index, final DirectBuffer source, final int offset, final int length) {
            entry = source;
            super.putBytes(index, source, offset, length);
          }
        };
    unknown.write(new MsgPackWriter().wrap(output, 0));
    input.putByte(2, (byte) 2);
    assertThat(output.entry.getByte(2)).isEqualTo((byte) 2);

    // when
    unknown.clear();

    // then
    assertThat(output.entry.byteArray()).isNull();
  }

  @Test
  void shouldReplaceExistingEntriesOnCopy() {
    // given
    final var target = new UnknownProperties();
    target.append(new UnsafeBuffer(new byte[] {1, 2}), 0, 2);
    target.append(new UnsafeBuffer(new byte[] {3, 4}), 0, 2);
    final var source = new UnknownProperties();
    source.append(new UnsafeBuffer(new byte[] {5, 6, 7}), 0, 3);

    // when
    target.copyFrom(source);

    // then
    assertThat(target.count()).isEqualTo(1);
    assertThat(target.length()).isEqualTo(3);
    assertThat(target).isEqualTo(source);
  }

  @Test
  void shouldBeEqualToItself() {
    // given
    final var unknown = new UnknownProperties();
    unknown.append(new UnsafeBuffer(new byte[] {1, 2}), 0, 2);

    // when / then
    assertThat(unknown.equals(unknown)).isTrue();
  }

  @Test
  void shouldHashTheBytesAndCountOfEntries() {
    // given one entry whose bytes include positive and negative values
    final byte[] bytes = {1, -2, 3, 127, -128};
    final var single = new UnknownProperties();
    single.append(new UnsafeBuffer(bytes), 0, bytes.length);

    final var swapped = new UnknownProperties();
    swapped.append(new UnsafeBuffer(new byte[] {-2, 1, 3, 127, -128}), 0, bytes.length);

    final var split = new UnknownProperties();
    split.append(new UnsafeBuffer(bytes), 0, 2);
    split.append(new UnsafeBuffer(bytes), 2, bytes.length - 2);

    // then for one entry the hash matches Arrays.hashCode, and byte order and count both matter
    assertThat(single.hashCode())
        .isEqualTo(Arrays.hashCode(bytes))
        .isNotEqualTo(swapped.hashCode())
        .isNotEqualTo(split.hashCode());
  }
}

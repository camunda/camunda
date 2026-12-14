/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.msgpack.pojo.real.RawCommandHolder;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class MsgpackScratchTest {

  /**
   * After each call of a {@link MsgpackBufferValue} with a buffer of the caller, also one that
   * fails in the codec, the reader and writer of the thread no longer reference the buffer.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("codecCalls")
  void shouldNotReferenceTheCallerBufferAfterACodecCall(
      final String description, final boolean fails, final Consumer<MutableDirectBuffer> call) {
    // given the pooled reader and writer of this thread (released before the call so the codec
    // actually uses them), and a buffer of the caller
    final MsgPackWriter writer;
    final MsgPackReader reader;
    try (final var scratch = MsgpackScratch.acquire()) {
      writer = scratch.writer(new UnsafeBuffer(new byte[8]), 0);
      reader = scratch.reader(new UnsafeBuffer(new byte[8]), 0, 8);
    }
    final var bytes = new byte[64];

    // when
    final var failure = catchThrowable(() -> call.accept(new UnsafeBuffer(bytes)));

    // then
    assertThat(failure != null).as("%s fails", description).isEqualTo(fails);
    assertThat(reader.getBuffer().byteArray()).isNotSameAs(bytes);
    final var before = bytes.clone();
    catchThrowable(() -> writer.writeInteger(1));
    assertThat(bytes).as("bytes after a write through the scratch writer").isEqualTo(before);
  }

  @Test
  void shouldReturnAFreshScratchOnNestedAcquireWithoutRebindingTheOuterOne() {
    // given an outer scope holds the thread's scratch bound to its own buffer
    final var outerBuffer = new UnsafeBuffer(new byte[64]);
    final var innerBuffer = new UnsafeBuffer(new byte[64]);
    final MsgpackScratch pooled;
    try (final var outer = MsgpackScratch.acquire()) {
      pooled = outer;
      final var writer = outer.writer(outerBuffer, 0);

      // when a nested call acquires a scratch (directly and via MsgpackBufferValue)
      try (final var inner = MsgpackScratch.acquire()) {
        assertThat(inner).isNotSameAs(outer);
      }
      final int written = new RawCommandHolder().write(innerBuffer, 0);
      new RawCommandHolder().wrap(innerBuffer, 0, written);

      // then the outer writer still writes into its own buffer
      assertThat(writer.writeInteger(1)).isEqualTo(1);
      assertThat(outerBuffer.getByte(0)).isEqualTo((byte) 1);
    }

    // and after the outer scope closed, the pooled scratch is reused again
    try (final var next = MsgpackScratch.acquire()) {
      assertThat(next).isSameAs(pooled);
    }
  }

  static Stream<Arguments> codecCalls() {
    return Stream.of(
        call("write", false, buffer -> new RawCommandHolder().write(buffer, 0)),
        call(
            "write beyond the end of the buffer",
            true,
            buffer -> new RawCommandHolder().write(buffer, buffer.capacity() - 4)),
        call(
            "read",
            false,
            buffer -> {
              final int length = new RawCommandHolder().write(buffer, 0);
              new RawCommandHolder().wrap(buffer, 0, length);
            }),
        call(
            "read of a value that is not a map",
            true,
            buffer -> new RawCommandHolder().wrap(buffer, 0, buffer.capacity())));
  }

  private static Arguments call(
      final String description, final boolean fails, final Consumer<MutableDirectBuffer> call) {
    return Arguments.of(description, fails, call);
  }
}

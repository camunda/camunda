/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.value.BinaryValue;
import io.camunda.zeebe.msgpack.value.PackedValue;
import io.camunda.zeebe.msgpack.value.StringValue;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class ValueJsonTest {

  @Test
  void shouldQuoteTextAndUtf8BytesWithoutEscaping() {
    // given
    final var text = "café\"\\\n";
    final var builder = new StringBuilder();

    // when
    StringValue.writeJSON(builder, text);
    builder.append(',');
    StringValue.writeJSON(builder, wrapString(text));

    // then
    assertThat(builder).hasToString("\"" + text + "\",\"" + text + "\"");
  }

  @Test
  void shouldEncodeOnlyTheBinarySliceAsQuotedBase64() {
    // given
    final var buffer = new UnsafeBuffer(new byte[] {0, 1, 2, 3}, 1, 2);
    final var builder = new StringBuilder();

    // when
    BinaryValue.writeJSON(builder, buffer);

    // then
    assertThat(builder).hasToString("\"AQI=\"");
  }

  @Test
  void shouldPrintOnlyThePackedLengthWithOrWithoutABuffer() {
    // given
    final var buffer = new UnsafeBuffer(new byte[] {(byte) 0xa2, 'a', 'b'});
    final var builder = new StringBuilder();

    // when
    PackedValue.writeJSON(builder, buffer);
    builder.append(',');
    PackedValue.writeJSON(builder, 17);

    // then
    assertThat(builder).hasToString("\"[packed value (length=3)]\",\"[packed value (length=17)]\"");
  }

  @Test
  void shouldPrintNullForMissingStringsAndBinariesButZeroLengthForMissingPackedValues() {
    // given
    final var builder = new StringBuilder();

    // when
    StringValue.writeJSON(builder, (String) null);
    builder.append(',');
    StringValue.writeJSON(builder, (DirectBuffer) null);
    builder.append(',');
    BinaryValue.writeJSON(builder, null);
    builder.append(',');
    PackedValue.writeJSON(builder, null);

    // then
    assertThat(builder).hasToString("null,null,null,\"[packed value (length=0)]\"");
  }
}

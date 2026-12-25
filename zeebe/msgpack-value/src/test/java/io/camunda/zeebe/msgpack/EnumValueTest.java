/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack;

import static io.camunda.zeebe.msgpack.MsgPackUtil.encodeMsgPack;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.value.EnumValue;
import io.camunda.zeebe.msgpack.value.UnknownEnumValueException;
import org.junit.jupiter.api.Test;

final class EnumValueTest {

  @Test
  void shouldReadKnownEnumConstant() {
    final var buffer = encodeMsgPack(writer -> writer.writeString(wrapString("FIRST")));
    final var reader = new MsgPackReader();
    reader.wrap(buffer, 0, buffer.capacity());

    final var enumValue = new EnumValue<>(SampleEnum.class);
    enumValue.read(reader);

    assertThat(enumValue.getValue()).isEqualTo(SampleEnum.FIRST);
  }

  @Test
  void shouldThrowUnknownEnumValueExceptionForUnrecognizedConstant() {
    final var buffer = encodeMsgPack(writer -> writer.writeString(wrapString("FUTURE_CONSTANT")));
    final var reader = new MsgPackReader();
    reader.wrap(buffer, 0, buffer.capacity());

    final var enumValue = new EnumValue<>(SampleEnum.class);

    assertThatThrownBy(() -> enumValue.read(reader))
        .isInstanceOf(UnknownEnumValueException.class)
        .isInstanceOf(IllegalArgumentException.class)
        .satisfies(
            ex -> {
              final var unknown = (UnknownEnumValueException) ex;
              assertThat(unknown.enumType()).isEqualTo(SampleEnum.class);
              assertThat(unknown.rawValue()).isEqualTo("FUTURE_CONSTANT");
            })
        .hasMessageContaining("FUTURE_CONSTANT");
  }

  private enum SampleEnum {
    FIRST
  }
}

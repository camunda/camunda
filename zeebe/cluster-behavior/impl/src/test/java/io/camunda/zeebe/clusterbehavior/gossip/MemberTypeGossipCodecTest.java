/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.clusterbehavior.members.MemberType;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.ValueSource;

final class MemberTypeGossipCodecTest {

  private final MemberTypeGossipCodec codec = new MemberTypeGossipCodec();

  @ParameterizedTest
  @EnumSource(value = MemberType.class, mode = Mode.EXCLUDE, names = "UNKNOWN")
  void shouldRoundTrip(final MemberType type) {
    // when
    final var decoded = codec.decode(codec.encode(type));

    // then
    assertThat(decoded).isEqualTo(type);
  }

  @Test
  void shouldRejectTheUnknownTypeWhenEncoding() {
    // when then
    assertThatThrownBy(() -> codec.encode(MemberType.UNKNOWN))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "", // no bytes
        "0101", // a known code, followed by another byte
        "00", // zeroed bytes
        "03", // a code that a later version may add
        "ff", // a negative byte
        "80", // the lowest byte
      })
  void shouldRejectBytesThatAreNotOneKnownCode(final String hex) {
    // given
    final var bytes = HexFormat.of().parseHex(hex);

    // when then
    assertThatThrownBy(() -> codec.decode(bytes)).isInstanceOf(IllegalArgumentException.class);
  }
}

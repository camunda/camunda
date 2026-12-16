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

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Arrays;
import java.util.function.Consumer;
import org.agrona.ExpandableArrayBuffer;
import org.junit.jupiter.api.Test;

final class ClusterBehaviorGossipCodecTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);

  private final ClusterBehaviorGossipCodec codec = new ClusterBehaviorGossipCodec();

  @Test
  void shouldRoundTrip() {
    // given ordinals that the catalog of this binary does not list
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 63, 127, 1000);

    // when
    final var decoded = codec.decode(codec.encode(view));

    // then
    assertThat(decoded).isEqualTo(view);
  }

  @Test
  void shouldEncodeEqualViewsToTheSameBytes() {
    // given
    final var view = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 63, 127);
    final var sameView = ClusterBehavior.ofOrdinals(VERSION, 127, 63, 2, 2, 1, 0);

    // when
    final var bytes = codec.encode(view);
    final var sameBytes = codec.encode(sameView);

    // then
    assertThat(sameBytes).isEqualTo(bytes);
  }

  @Test
  void shouldDecodeBytesWithoutAProperty() {
    // given bytes without the behavior version, like those of a binary that does not know a
    // property that this binary declares
    final var bytes =
        msgPack(
            writer -> {
              writer.writeMapHeader(2);
              writer.writeString("firstUnsupportedCapability");
              writer.writeInteger(3);
              writer.writeString("capabilityBitmask");
              writer.writeArrayHeader(1);
              writer.writeInteger(0b111);
            });

    // when
    final var decoded = codec.decode(bytes);

    // then
    assertThat(decoded)
        .isEqualTo(ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 0, 1, 2));
  }

  @Test
  void shouldDecodeBytesWithAnUnknownProperty() {
    // given bytes with a property that a later binary adds
    final var bytes =
        msgPack(
            writer -> {
              writer.writeMapHeader(4);
              writer.writeString("firstUnsupportedCapability");
              writer.writeInteger(3);
              writer.writeString("capabilityBitmask");
              writer.writeArrayHeader(1);
              writer.writeInteger(0b111);
              writer.writeString("behaviorVersion");
              writer.writeString("8.12.3");
              writer.writeString("addedLater");
              writer.writeInteger(7);
            });

    // when
    final var decoded = codec.decode(bytes);

    // then
    assertThat(decoded).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
  }

  @Test
  void shouldRejectNoBytes() {
    // when then
    assertThatThrownBy(() -> codec.decode(new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectBytesAfterTheValue() {
    // given
    final var encoded = codec.encode(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    final var bytes = Arrays.copyOf(encoded, encoded.length + 1);

    // when then
    assertThatThrownBy(() -> codec.decode(bytes)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectTruncatedBytes() {
    // given
    final var encoded = codec.encode(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    final var bytes = Arrays.copyOf(encoded, encoded.length - 3);

    // when then
    assertThatThrownBy(() -> codec.decode(bytes)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldRejectBytesThatAreNotAView() {
    // given
    final var bytes = msgPack(writer -> writer.writeString("not a view"));

    // when then
    assertThatThrownBy(() -> codec.decode(bytes)).isInstanceOf(RuntimeException.class);
  }

  private static byte[] msgPack(final Consumer<MsgPackWriter> content) {
    final var buffer = new ExpandableArrayBuffer();
    final var writer = new MsgPackWriter().wrap(buffer, 0);
    content.accept(writer);
    return Arrays.copyOf(buffer.byteArray(), writer.getOffset());
  }
}

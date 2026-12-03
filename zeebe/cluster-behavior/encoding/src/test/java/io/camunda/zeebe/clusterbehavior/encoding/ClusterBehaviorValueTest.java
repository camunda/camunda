/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.encoding;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.LongValue;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.stream.IntStream;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ClusterBehaviorValueTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);

  @Test
  void shouldRoundTrip() {
    // given words that use the sign bit
    final var expected = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 63, 127);

    // when
    final var value = ClusterBehaviorValue.fromClusterBehavior(expected);
    final var decoded = wrap(write(value)).toClusterBehavior();

    // then
    assertThat(decoded).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 63, 127));
    assertThat(decoded.behaviorVersion()).isEqualTo(VERSION);
  }

  @ParameterizedTest
  @ValueSource(strings = {"not-a-version", "8.11.2147483648"})
  void shouldReadAnUnparsableBehaviorVersionAsUnknown(final String version) {
    // given
    final var bytes = write(new WireValue(version));

    // when
    final var decoded = wrap(bytes).toClusterBehavior();

    // then
    assertThat(decoded)
        .isEqualTo(ClusterBehavior.ofOrdinals(VERSION, IntStream.range(0, 64).toArray()));
    assertThat(decoded.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldReadMissingPropertiesAsTheEmptySet() {
    // given
    final var bytes = write(new UnpackedObject(0) {});

    // when
    final var decoded = wrap(bytes).toClusterBehavior();

    // then
    assertThat(decoded).isEqualTo(ClusterBehavior.empty());
    assertThat(decoded.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  private static byte[] write(final UnpackedObject value) {
    final byte[] bytes = new byte[value.getLength()];
    value.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  private static ClusterBehaviorValue wrap(final byte[] bytes) {
    final var value = new ClusterBehaviorValue();
    value.wrap(new UnsafeBuffer(bytes), 0, bytes.length);
    return value;
  }

  /** Capabilities 0 to 63 with the given version string. */
  private static final class WireValue extends UnpackedObject {
    WireValue(final String version) {
      super(3);
      final var first = new IntegerProperty("firstUnsupportedCapability", 0);
      final var words = new ArrayProperty<>("capabilityBitmask", LongValue::new);
      final var versionProperty = new StringProperty("behaviorVersion", "");
      declareProperty(first).declareProperty(words).declareProperty(versionProperty);
      first.setValue(64);
      versionProperty.setValue(version);
    }
  }
}

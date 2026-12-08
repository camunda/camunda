/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.encoding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.LongValue;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Arrays;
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

  @Test
  void shouldExposeTheStoredForm() {
    // given words that use the sign bit
    final var value =
        ClusterBehaviorValue.fromClusterBehavior(
            ClusterBehavior.ofOrdinals(
                new SemanticVersion(8, 12, 3, null, null), 0, 1, 2, 4, 63, 70));

    // when
    final var firstUnsupportedCapability = value.getFirstUnsupportedCapability();
    final var capabilityBitmask = value.getCapabilityBitmask();
    final var behaviorVersion = value.getBehaviorVersion();

    // then
    assertThat(firstUnsupportedCapability).isEqualTo(3);
    assertThat(capabilityBitmask).containsExactly(0b10111L | 1L << 63, 1L << 6);
    assertThat(behaviorVersion).isEqualTo("8.12.3");
  }

  @Test
  void shouldExposeTheBehaviorVersionAsStored() {
    // given a version that does not decode
    final var value = wrap(write(new WireValue("not-a-version")));

    // when
    final var behaviorVersion = value.getBehaviorVersion();

    // then
    assertThat(behaviorVersion).isEqualTo("not-a-version");
    assertThat(value.toClusterBehavior().behaviorVersion())
        .isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldReplaceTheWholeValueWhenSet() {
    // given a value with an unknown property
    final var value = wrap(write(new WireValue("8.12.3", true)));
    final var replacement =
        ClusterBehavior.ofOrdinals(new SemanticVersion(8, 13, 0, null, null), 0, 2);

    // when
    value.setClusterBehavior(replacement);

    // then
    assertThat(write(value))
        .isEqualTo(write(ClusterBehaviorValue.fromClusterBehavior(replacement)));
  }

  @Test
  void shouldDropTheWordsOfThePreviousValueWhenSet() {
    // given
    final var value =
        ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(VERSION, 0, 70, 200));
    final var replacement = ClusterBehavior.ofOrdinals(VERSION, 1);

    // when
    value.setClusterBehavior(replacement);

    // then
    assertThat(write(value))
        .isEqualTo(write(ClusterBehaviorValue.fromClusterBehavior(replacement)));
    assertThat(value.toClusterBehavior()).isEqualTo(replacement);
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
        .isEqualTo(
            ClusterBehavior.ofOrdinals(
                ClusterBehavior.UNKNOWN_VERSION, IntStream.range(0, 64).toArray()));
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

  @Test
  void shouldIgnoreUnknownProperties() {
    // given
    final var bytes = write(new WireValue("8.12.3", true));

    // when
    final var decoded = wrap(bytes).toClusterBehavior();

    // then
    assertThat(decoded)
        .isEqualTo(
            ClusterBehavior.ofOrdinals(
                new SemanticVersion(8, 12, 3, null, null), IntStream.range(0, 64).toArray()));
    assertThat(decoded.behaviorVersion()).isEqualTo(new SemanticVersion(8, 12, 3, null, null));
  }

  @Test
  void shouldFailToWrapAPropertyOfAnotherType() {
    // given
    final var bytes = write(new WrongTypeWireValue());

    // when then
    assertThatThrownBy(() -> wrap(bytes)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldFailToWrapTruncatedBytes() {
    // given
    final var bytes = write(new WireValue("8.12.3", false));
    final var truncated = Arrays.copyOf(bytes, bytes.length - 3);

    // when then
    assertThatThrownBy(() -> wrap(truncated)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void shouldFailToWrapAFirstUnsupportedCapabilityBeyondInt() {
    // given
    final var bytes = write(new TooLargeWireValue());

    // when then
    assertThatThrownBy(() -> wrap(bytes)).isInstanceOf(RuntimeException.class);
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
      this(version, false);
    }

    WireValue(final String version, final boolean withUnknownProperty) {
      super(withUnknownProperty ? 4 : 3);
      final var first = new IntegerProperty("firstUnsupportedCapability", 0);
      final var words = new ArrayProperty<>("capabilityBitmask", LongValue::new);
      final var versionProperty = new StringProperty("behaviorVersion", "");
      declareProperty(first).declareProperty(words).declareProperty(versionProperty);
      first.setValue(64);
      versionProperty.setValue(version);
      if (withUnknownProperty) {
        final var unknown = new IntegerProperty("addedLater", 0);
        declareProperty(unknown);
        unknown.setValue(7);
      }
    }
  }

  /** A string where {@code firstUnsupportedCapability} is an int. */
  private static final class WrongTypeWireValue extends UnpackedObject {
    WrongTypeWireValue() {
      super(1);
      final var first = new StringProperty("firstUnsupportedCapability", "");
      declareProperty(first);
      first.setValue("64");
    }
  }

  /** A {@code firstUnsupportedCapability} that does not fit an int. */
  private static final class TooLargeWireValue extends UnpackedObject {
    TooLargeWireValue() {
      super(1);
      final var first = new LongProperty("firstUnsupportedCapability", 0);
      declareProperty(first);
      first.setValue(Integer.MAX_VALUE + 1L);
    }
  }
}

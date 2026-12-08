/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.util.SemanticVersion;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ClusterBehaviorRecordTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 11, 0, null, null);

  @Test
  void shouldKeepCapabilitiesThatTheCatalogDoesNotList() {
    // given
    final var clusterBehavior = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 64, 1000);
    final var record = new ClusterBehaviorRecord().setClusterBehavior(clusterBehavior);

    // when
    final var copy = writeAndRead(record);

    // then
    final var decoded = copy.toClusterBehavior();
    assertThat(decoded).isEqualTo(clusterBehavior);
    assertThat(decoded.behaviorVersion()).isEqualTo(VERSION);
    assertThat(decoded.isCapabilityEnabled(1000)).isTrue();
    assertThat(decoded.isCapabilityEnabled(999)).isFalse();
  }

  @Test
  void shouldReplaceThePreviousClusterBehavior() {
    // given
    final var record =
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 64, 1000));
    final var replacementVersion = new SemanticVersion(8, 12, 0, null, null);
    final var replacement = ClusterBehavior.ofOrdinals(replacementVersion, 0, 3);

    // when
    record.setClusterBehavior(replacement);

    // then
    final var decoded = writeAndRead(record).toClusterBehavior();
    assertThat(decoded).isEqualTo(replacement);
    assertThat(decoded.behaviorVersion()).isEqualTo(replacementVersion);
  }

  @Test
  void shouldExposeTheStoredForm() {
    // given
    final var record =
        new ClusterBehaviorRecord()
            .setClusterBehavior(
                ClusterBehavior.ofOrdinals(
                    new SemanticVersion(8, 11, 0, null, null), 0, 1, 2, 4, 63, 70));

    // when
    final var clusterBehavior = record.getClusterBehavior();

    // then
    assertThat(clusterBehavior.getFirstUnsupportedCapability()).isEqualTo(3);
    assertThat(clusterBehavior.getCapabilityBitmask())
        .containsExactly(0b10111L | 1L << 63, 1L << 6);
    assertThat(clusterBehavior.getCapabilityBitmask().getFirst()).isNegative();
    assertThat(clusterBehavior.getBehaviorVersion()).isEqualTo("8.11.0");
  }

  @Test
  void shouldExposeAnUnknownBehaviorVersionAsEmpty() {
    // given
    final var record =
        new ClusterBehaviorRecord()
            .setClusterBehavior(ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 0));

    // when
    final var clusterBehavior = record.getClusterBehavior();

    // then
    assertThat(clusterBehavior.getBehaviorVersion()).isEmpty();
  }

  @Test
  void shouldExposeTheBehaviorVersionAsStored() {
    // given a version that the encoder does not write
    final var json =
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 3,
            "capabilityBitmask": [23],
            "behaviorVersion": "8.11.0-alpha1"
          }
        }""";
    final var record = new ClusterBehaviorRecord();
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(json)));

    // when
    final var clusterBehavior = record.getClusterBehavior();

    // then
    assertThat(clusterBehavior.getBehaviorVersion()).isEqualTo("8.11.0-alpha1");
    assertThat(record.toClusterBehavior().behaviorVersion())
        .isEqualTo(new SemanticVersion(8, 11, 0, null, null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"clusterBehavior\": {}}"})
  void shouldReadMissingPropertiesAsTheEmptyClusterBehavior(final String json) {
    // given
    final var record = new ClusterBehaviorRecord();

    // when
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(json)));

    // then
    assertThat(record.toClusterBehavior()).isEqualTo(ClusterBehavior.empty());
    assertThat(record.toClusterBehavior().behaviorVersion())
        .isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    final var clusterBehavior = record.getClusterBehavior();
    assertThat(clusterBehavior.getFirstUnsupportedCapability()).isZero();
    assertThat(clusterBehavior.getCapabilityBitmask()).isEmpty();
    assertThat(clusterBehavior.getBehaviorVersion()).isEmpty();
  }

  @Test
  void shouldIgnoreAnUnknownProperty() {
    // given
    final var json =
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 3,
            "capabilityBitmask": [23],
            "behaviorVersion": "8.11.0"
          },
          "addedByNewerVersion": "x"
        }""";
    final var record = new ClusterBehaviorRecord();

    // when
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(json)));

    // then
    final var decoded = record.toClusterBehavior();
    assertThat(decoded)
        .isEqualTo(
            ClusterBehavior.ofOrdinals(new SemanticVersion(8, 11, 0, null, null), 0, 1, 2, 4));
    assertThat(decoded.behaviorVersion()).isEqualTo(new SemanticVersion(8, 11, 0, null, null));
  }

  @Test
  void shouldKeepAnUnknownPropertyOfTheClusterBehaviorWhenCopied() {
    // given
    final var json =
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 3,
            "capabilityBitmask": [23],
            "behaviorVersion": "8.11.0",
            "addedByNewerVersion": "x"
          }
        }""";
    final var record = new ClusterBehaviorRecord();
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(json)));

    // when
    final var copy = writeAndRead(record);

    // then
    final var decoded = copy.toClusterBehavior();
    assertThat(decoded)
        .isEqualTo(
            ClusterBehavior.ofOrdinals(new SemanticVersion(8, 11, 0, null, null), 0, 1, 2, 4));
    assertThat(decoded.behaviorVersion()).isEqualTo(new SemanticVersion(8, 11, 0, null, null));
    assertThat(toJson(copy)).contains("\"addedByNewerVersion\":\"x\"");
  }

  @Test
  void shouldNotKeepTheClusterBehaviorOfAPreviousRecordWhenReused() {
    // given
    final var json =
        """
        {
          "clusterBehavior": {
            "firstUnsupportedCapability": 3,
            "capabilityBitmask": [23, 64],
            "behaviorVersion": "8.11.0",
            "addedByNewerVersion": "x"
          }
        }""";
    final var record = new ClusterBehaviorRecord();
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(json)));

    // when
    record.wrap(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("{}")));

    // then
    final var decoded = record.toClusterBehavior();
    assertThat(decoded).isEqualTo(ClusterBehavior.empty());
    assertThat(decoded.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    assertThat(toJson(record)).doesNotContain("addedByNewerVersion");
  }

  private static String toJson(final ClusterBehaviorRecord record) {
    final var buffer = new UnsafeBuffer(new byte[record.getLength()]);
    record.write(buffer, 0);
    return MsgPackConverter.convertToJson(buffer);
  }

  private static ClusterBehaviorRecord writeAndRead(final ClusterBehaviorRecord record) {
    final var buffer = new UnsafeBuffer(new byte[record.getLength()]);
    record.write(buffer, 0);
    final var copy = new ClusterBehaviorRecord();
    copy.wrap(buffer);
    return copy;
  }
}

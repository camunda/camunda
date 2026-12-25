/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/**
 * Guards that the view gossiped by older and newer binaries stays readable, for example during a
 * rolling update.
 *
 * <p>{@code golden/view-gossip-8.11.csv} holds the bytes that 8.11 gossips, as hex. The golden file
 * of the encoding module guards these bytes in more cases, so this one keeps a few rows to guard
 * that the key uses them as they are.
 *
 * <p>Once 8.11.0 is released, never edit the file: later binaries must read these bytes. When the
 * bytes that a binary gossips change, add a file with the bytes of the new binary, and check
 * writing against the newest file only. Until then, a change of the format changes the file.
 */
final class ClusterBehaviorGossipCompatibilityTest {

  private static final String GOLDEN_FILE = "/golden/view-gossip-8.11.csv";
  // the name is part of the format too: members only read the views of peers that use the same name
  private static final String KEY_NAME = "clusterBehavior.view";

  private final GossipCodec<ClusterBehavior> codec = ClusterBehaviorGossipKeys.VIEW.codec();

  @Test
  void shouldUseTheGoldenKeyName() {
    // when
    final var name = ClusterBehaviorGossipKeys.VIEW.name();

    // then
    assertThat(name).isEqualTo(KEY_NAME);
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldReadTheGoldenBytes(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var expected = expected(version, ordinals);

    // when
    final var decoded = codec.decode(HexFormat.of().parseHex(bytes));

    // then
    assertThat(decoded).isEqualTo(expected);
    assertThat(decoded.behaviorVersion()).isEqualTo(expected.behaviorVersion());
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldWriteTheGoldenBytes(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var view = expected(version, ordinals);

    // when
    final var encoded = codec.encode(view);

    // then
    assertThat(HexFormat.of().formatHex(encoded)).isEqualTo(bytes);
  }

  private static ClusterBehavior expected(final String version, final String ordinals) {
    final var parsed = Arrays.stream(ordinals.split(" ")).mapToInt(Integer::parseInt).toArray();
    return ClusterBehavior.ofOrdinals(SemanticVersion.parse(version).orElseThrow(), parsed);
  }
}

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
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Arrays;
import java.util.HexFormat;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/**
 * Guards that a {@link ClusterBehaviorValue} written by older and newer binaries stays readable.
 *
 * <p>{@code golden/8.11.csv} holds the bytes that 8.11 writes. Once 8.11.0 is released, never edit
 * it: later binaries must decode these bytes. When a property is added, add a file with the bytes
 * of the new binary, and check writing against the newest file only. Until then, a change of the
 * layout changes the file.
 */
final class ClusterBehaviorValueCompatibilityTest {

  private static final String GOLDEN_FILE = "/golden/8.11.csv";

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldReadTheGoldenBytes(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var expected = expected(version, ordinals);

    // when
    final var value = new ClusterBehaviorValue();
    final var buffer = new UnsafeBuffer(HexFormat.of().parseHex(bytes));
    value.wrap(buffer, 0, buffer.capacity());
    final var decoded = value.toClusterBehavior();

    // then
    assertThat(decoded).isEqualTo(expected);
    assertThat(decoded.behaviorVersion()).isEqualTo(expected.behaviorVersion());
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = GOLDEN_FILE, numLinesToSkip = 1)
  void shouldWriteTheGoldenBytes(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var behavior = expected(version, ordinals);

    // when
    final var value = ClusterBehaviorValue.fromClusterBehavior(behavior);
    final var written = new byte[value.getLength()];
    value.write(new UnsafeBuffer(written), 0);

    // then
    assertThat(HexFormat.of().formatHex(written)).isEqualTo(bytes);
  }

  /** An empty version is the unknown version, empty ordinals are the empty set. */
  private static ClusterBehavior expected(final String version, final String ordinals) {
    final var behaviorVersion =
        version == null
            ? ClusterBehavior.UNKNOWN_VERSION
            : SemanticVersion.parse(version).orElseThrow();
    final var parsed =
        ordinals == null
            ? new int[0]
            : Arrays.stream(ordinals.split(" ")).mapToInt(Integer::parseInt).toArray();
    return ClusterBehavior.ofOrdinals(behaviorVersion, parsed);
  }
}

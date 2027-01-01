/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.cluster.gossip.MemberKey;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/**
 * Guards that the values gossiped by older and newer binaries stay readable, for example during a
 * rolling update.
 *
 * <p>{@code golden/view-gossip-8.11.csv} holds the bytes of a set as 8.11 gossips it, as hex, under
 * both {@link ClusterBehaviorGossipKeys#VIEW} and {@link ClusterBehaviorGossipKeys#SUPPORTED}. The
 * golden file of the encoding module guards these bytes in more cases, so this one keeps a few rows
 * to guard that the keys use them as they are. {@code golden/member-type-gossip-8.11.csv} holds the
 * bytes of each {@link MemberType} under {@link ClusterBehaviorGossipKeys#MEMBER_TYPE}.
 *
 * <p>Once 8.11.0 is released, never edit the files: later binaries must read these bytes. When the
 * bytes that a binary gossips change, add a file with the bytes of the new binary, and check
 * writing against the newest file only. Until then, a change of the format changes the file.
 */
final class ClusterBehaviorGossipCompatibilityTest {

  private static final String SET_GOLDEN_FILE = "/golden/view-gossip-8.11.csv";
  private static final String MEMBER_TYPE_GOLDEN_FILE = "/golden/member-type-gossip-8.11.csv";

  private static final List<MemberKey<ClusterBehavior>> SET_KEYS =
      List.of(ClusterBehaviorGossipKeys.VIEW, ClusterBehaviorGossipKeys.SUPPORTED);

  @Test
  void shouldUseTheGoldenKeyNames() {
    // the names are part of the format too: members only read the values of peers that use the
    // same name
    assertThat(ClusterBehaviorGossipKeys.VIEW.name()).isEqualTo("clusterBehavior.view");
    assertThat(ClusterBehaviorGossipKeys.SUPPORTED.name()).isEqualTo("clusterBehavior.supported");
    assertThat(ClusterBehaviorGossipKeys.MEMBER_TYPE.name()).isEqualTo("memberType");
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = SET_GOLDEN_FILE, numLinesToSkip = 1)
  void shouldReadTheGoldenBytesOfASet(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var expected = expectedSet(version, ordinals);

    for (final var key : SET_KEYS) {
      // when
      final var decoded = key.codec().decode(HexFormat.of().parseHex(bytes));

      // then
      assertThat(decoded).as(key.name()).isEqualTo(expected);
      assertThat(decoded.behaviorVersion()).as(key.name()).isEqualTo(expected.behaviorVersion());
    }
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = SET_GOLDEN_FILE, numLinesToSkip = 1)
  void shouldWriteTheGoldenBytesOfASet(
      final String description, final String version, final String ordinals, final String bytes) {
    // given
    final var set = expectedSet(version, ordinals);

    for (final var key : SET_KEYS) {
      // when
      final var encoded = key.codec().encode(set);

      // then
      assertThat(HexFormat.of().formatHex(encoded)).as(key.name()).isEqualTo(bytes);
    }
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = MEMBER_TYPE_GOLDEN_FILE, numLinesToSkip = 1)
  void shouldReadTheGoldenBytesOfAMemberType(
      final String description, final MemberType type, final String bytes) {
    // when
    final var decoded =
        ClusterBehaviorGossipKeys.MEMBER_TYPE.codec().decode(HexFormat.of().parseHex(bytes));

    // then
    assertThat(decoded).isEqualTo(type);
  }

  @ParameterizedTest(name = "{0}")
  @CsvFileSource(resources = MEMBER_TYPE_GOLDEN_FILE, numLinesToSkip = 1)
  void shouldWriteTheGoldenBytesOfAMemberType(
      final String description, final MemberType type, final String bytes) {
    // when
    final var encoded = ClusterBehaviorGossipKeys.MEMBER_TYPE.codec().encode(type);

    // then
    assertThat(HexFormat.of().formatHex(encoded)).isEqualTo(bytes);
  }

  private static ClusterBehavior expectedSet(final String version, final String ordinals) {
    final var parsed = Arrays.stream(ordinals.split(" ")).mapToInt(Integer::parseInt).toArray();
    return ClusterBehavior.ofOrdinals(SemanticVersion.parse(version).orElseThrow(), parsed);
  }
}

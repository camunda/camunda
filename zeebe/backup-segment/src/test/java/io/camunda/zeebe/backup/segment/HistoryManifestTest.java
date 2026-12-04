/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class HistoryManifestTest {

  private static final UUID H0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final UUID H1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID H2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
  private static final UUID H3 = UUID.fromString("01960000-0000-7000-8000-000000000003");
  private static final Instant TIMESTAMP = Instant.parse("2026-01-01T12:34:56.789Z");

  @Test
  void shouldRoundTripRootManifestJson() throws IOException {
    // given
    final var root = HistoryManifest.root(H0, 0).withCreatedAt(TIMESTAMP);

    // when
    final var parsed = HistoryManifest.fromJson(root.toJson());

    // then
    assertThat(parsed).isEqualTo(root);
  }

  @Test
  void shouldRoundTripForkManifestJson() throws IOException {
    // given
    final var fork = HistoryManifest.fork(H1, 3, H0, 0).withCreatedAt(TIMESTAMP);

    // when
    final var parsed = HistoryManifest.fromJson(fork.toJson());

    // then
    assertThat(parsed).isEqualTo(fork);
  }

  @Test
  void shouldIgnoreUnknownFieldsInJson() throws IOException {
    // given
    final var json =
        """
        {"historyId":"%s","partitionId":3,"parentHistoryId":"%s","forkIndex":100,"createdAt":"2026-01-01T12:34:56.789Z","futureField":true}
        """
            .formatted(H1, H0);

    // when
    final var parsed = HistoryManifest.fromJson(json.getBytes(StandardCharsets.UTF_8));

    // then
    assertThat(parsed).isEqualTo(HistoryManifest.fork(H1, 3, H0, 100).withCreatedAt(TIMESTAMP));
  }

  @Test
  void shouldReturnEmptyLatestWhenManifestListIsEmpty() {
    // given / when
    final var latest = HistoryManifest.latest(List.of());

    // then
    assertThat(latest).isEmpty();
  }

  @Test
  void shouldPreferManifestDatedInstantMinOverUndatedManifestWithLargerUuid() {
    // given
    final var datedMin = HistoryManifest.root(H1, 1).withCreatedAt(Instant.MIN);
    final var undatedLargerUuid = HistoryManifest.root(H3, 1);

    // when
    final var latest = HistoryManifest.latest(List.of(undatedLargerUuid, datedMin));

    // then
    assertThat(latest).contains(datedMin);
  }

  @Test
  void shouldSelectLatestManifestByCreatedAt() {
    // given
    final var earlier =
        HistoryManifest.root(H1, 1).withCreatedAt(Instant.parse("2026-01-01T00:00:00Z"));
    final var later =
        HistoryManifest.fork(H2, 1, H1, 10).withCreatedAt(Instant.parse("2026-01-02T00:00:00Z"));

    // when
    final var latest = HistoryManifest.latest(List.of(earlier, later));

    // then
    assertThat(latest).contains(later);
  }

  @Test
  void shouldBreakLatestManifestTiesByUuid() {
    // given
    final var timestamp = Instant.parse("2026-01-02T00:00:00Z");
    final var smallerUuid = HistoryManifest.fork(H2, 1, H1, 10).withCreatedAt(timestamp);
    final var largerUuid = HistoryManifest.fork(H3, 1, H1, 10).withCreatedAt(timestamp);

    // when
    final var latest = HistoryManifest.latest(List.of(smallerUuid, largerUuid));

    // then
    assertThat(latest).contains(largerUuid);
  }

  @Test
  void shouldExcludeSupersededAncestorsEvenWithLargerUuidOrLaterTimestamp() {
    // given - root H3 has both a larger UUID and a later (clock-skewed) timestamp than its fork H1
    final var supersededRoot =
        HistoryManifest.root(H3, 1).withCreatedAt(Instant.parse("2026-01-05T00:00:00Z"));
    final var activeFork =
        HistoryManifest.fork(H1, 1, H3, 42).withCreatedAt(Instant.parse("2026-01-01T00:00:00Z"));

    // when / then
    assertThat(HistoryManifest.latest(List.of(supersededRoot, activeFork))).contains(activeFork);
    assertThat(
            HistoryManifest.latest(
                List.of(HistoryManifest.root(H3, 1), HistoryManifest.fork(H1, 1, H3, 42))))
        .contains(HistoryManifest.fork(H1, 1, H3, 42));
  }

  @Test
  void shouldRejectMissingPartitionIdInJson() {
    // given
    final var json =
        """
        {"historyId":"%s"}
        """
            .formatted(H0);

    // when / then
    assertThatThrownBy(() -> HistoryManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("partitionId");
  }

  @Test
  void shouldRejectTopLevelJsonNull() {
    // given
    final var json = "null".getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> HistoryManifest.fromJson(json))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("not null");
  }

  @Test
  void shouldRejectTrailingJsonTokens() throws IOException {
    // given
    final var validJson = new String(HistoryManifest.root(H0, 1).toJson(), StandardCharsets.UTF_8);
    final var withTrailingTokens = (validJson + " {}").getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> HistoryManifest.fromJson(withTrailingTokens))
        .isInstanceOf(IOException.class);
  }

  @ParameterizedTest
  @MethodSource("invalidManifestJson")
  void shouldRejectInvalidManifestJson(final String json) {
    // given
    final var bytes = json.getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> HistoryManifest.fromJson(bytes)).isInstanceOf(IOException.class);
  }

  private static Stream<String> invalidManifestJson() {
    return Stream.of(
        // half-populated fork fields (missing forkIndex)
        """
        {"historyId":"%s","partitionId":1,"parentHistoryId":"%s"}
        """
            .formatted(H0, H1),
        // empty parentHistoryId string
        """
        {"historyId":"%s","partitionId":1,"parentHistoryId":""}
        """
            .formatted(H0),
        // fractional forkIndex
        """
        {"historyId":"%s","partitionId":1,"parentHistoryId":"%s","forkIndex":10.5}
        """
            .formatted(H0, H1),
        // quoted numeric partitionId
        """
        {"historyId":"%s","partitionId":"1"}
        """
            .formatted(H0),
        // numeric and quoted epoch timestamps for createdAt
        """
        {"historyId":"%s","partitionId":1,"createdAt":1700000000}
        """
            .formatted(H0),
        """
        {"historyId":"%s","partitionId":1,"createdAt":"1700000000"}
        """
            .formatted(H0),
        """
        {"historyId":"%s","partitionId":1,"createdAt":"1700000000.123"}
        """
            .formatted(H0));
  }
}

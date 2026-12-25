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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

final class SnapshotManifestTest {

  private static final UUID HISTORY_ID = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final Instant TIMESTAMP = Instant.parse("2026-01-01T12:34:56.789Z");
  private static final String VALID_SNAPSHOT_JSON =
      """
      {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,\
      "maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z",\
      "files":[{"name":"a.sst","size":1}]}""";

  @Test
  void shouldAcceptManifestAtSizeLimitButRejectOneExtraByte() throws IOException {
    // given - trailing JSON whitespace counts towards the byte limit
    final var bytes = VALID_SNAPSHOT_JSON.getBytes(StandardCharsets.UTF_8);
    final var padded = Arrays.copyOf(bytes, 16 * 1024 * 1024 + 1);
    Arrays.fill(padded, bytes.length, padded.length, (byte) ' ');

    // when / then
    assertThat(SnapshotManifest.fromJson(Arrays.copyOf(padded, padded.length - 1)))
        .isEqualTo(SnapshotManifest.fromJson(bytes));
    assertThatThrownBy(() -> SnapshotManifest.fromJson(padded))
        .isInstanceOf(IOException.class)
        .hasMessageContaining(Integer.toString(padded.length));
  }

  @Test
  void shouldReportInvalidFileSizeLocationWithoutQuotingItsValue() {
    // given
    final var json =
        """
        {"files":[{"size":"private-value"}]}""";

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("files[0].size")
        .hasMessageContaining("line: 1, column:")
        .hasMessageNotContaining("private-value")
        .hasNoCause();
  }

  @Test
  void shouldApplyWriteLimitToEscapedJsonBytes() {
    // given - each quote takes two bytes in JSON
    final int limit = 16 * 1024 * 1024;
    final int available = limit - snapshotWithId("x").toJson().length + 1;
    final var id = "\"".repeat(available / 2) + "x".repeat(available % 2);

    // when / then
    assertThat(snapshotWithId(id).toJson()).hasSize(limit);
    assertThatThrownBy(() -> snapshotWithId(id + "x").toJson())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("maximum size");
  }

  private static SnapshotManifest snapshotWithId(final String id) {
    return new SnapshotManifest(id, 0, 0, 0, 0, 0, 0, Optional.empty(), TIMESTAMP, List.of());
  }

  @Test
  void shouldRoundTripSnapshotManifestJson() throws IOException {
    // given
    final var snapshot =
        new SnapshotManifest(
            "100-1-50-40-60",
            0,
            0,
            0,
            0,
            0,
            0,
            Optional.of(HISTORY_ID),
            TIMESTAMP,
            List.of(new SnapshotManifest.FileEntry("000001.sst", 0)));

    // when
    final var parsed = SnapshotManifest.fromJson(snapshot.toJson());

    // then
    assertThat(parsed).isEqualTo(snapshot);
  }

  @Test
  void shouldIgnoreUnknownFieldsInJson() throws IOException {
    // given
    final var json =
        """
        {"snapshotId":"100-1-50-40-60","index":100,"term":1,"processedPosition":50,\
        "minExportedPosition":40,"maxExportedPosition":55,"lastFollowupEventPosition":60,\
        "uploadedAt":"2026-01-01T12:34:56.789Z",\
        "files":[{"name":"000001.sst","size":1024,"sha256":"abc"}],"futureField":"ignored"}""";

    // when
    final var parsed = SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8));

    // then
    assertThat(parsed.snapshotId()).isEqualTo("100-1-50-40-60");
    assertThat(parsed.historyId()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"61, true", "60, false", "55, false", "50, false"})
  void shouldCheckWhetherSnapshotIsBeforeTargetPosition(
      final long targetPosition, final boolean expectedBefore) {
    // given
    final var snapshot =
        new SnapshotManifest(
            "100-1-50-40-60",
            100,
            1,
            50,
            40,
            55,
            60,
            Optional.empty(),
            TIMESTAMP,
            List.of(new SnapshotManifest.FileEntry("000001.sst", 1024)));

    // when
    final var isBefore = snapshot.isBefore(targetPosition);

    // then
    assertThat(isBefore).isEqualTo(expectedBefore);
  }

  @Test
  void shouldCheckEachSnapshotPositionBoundIndependently() {
    // given - processedPosition is the highest bound
    final var processedHighest =
        new SnapshotManifest("s1", 100, 1, 60, 40, 50, 50, Optional.empty(), TIMESTAMP, List.of());
    // and - maxExportedPosition is the highest bound
    final var exportedHighest =
        new SnapshotManifest("s2", 100, 1, 50, 40, 60, 50, Optional.empty(), TIMESTAMP, List.of());

    // then
    assertThat(processedHighest.isBefore(61)).isTrue();
    assertThat(processedHighest.isBefore(60)).isFalse();
    assertThat(processedHighest.isBefore(59)).isFalse();

    assertThat(exportedHighest.isBefore(61)).isTrue();
    assertThat(exportedHighest.isBefore(60)).isFalse();
    assertThat(exportedHighest.isBefore(59)).isFalse();
  }

  @Test
  void shouldRejectMissingProcessedPositionInJson() {
    // given
    final var json =
        """
        {"snapshotId":"s1","index":10,"term":1,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}""";

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("processedPosition");
  }

  @Test
  void shouldRejectNullMaxExportedPositionInJson() {
    // given
    final var json =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,\
        "maxExportedPosition":null,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}""";

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("maxExportedPosition");
  }

  @Test
  void shouldRejectMissingFileSizeInJson() {
    // given
    final var json =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,\
        "maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z",\
        "files":[{"name":"a.sst"}]}""";

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("size");
  }

  @Test
  void shouldRejectTopLevelJsonNull() {
    // given
    final var json = "null".getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(json))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("not null");
  }

  @Test
  void shouldRejectTrailingJsonTokens() throws IOException {
    // given
    final var validJson =
        new String(
            new SnapshotManifest("s1", 1, 1, 1, 1, 1, 1, Optional.empty(), Instant.EPOCH, List.of())
                .toJson(),
            StandardCharsets.UTF_8);
    final var withTrailingTokens = (validJson + " 123").getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(withTrailingTokens))
        .isInstanceOf(IOException.class);
  }

  @Test
  void shouldParseValidBaselineSnapshotJson() throws IOException {
    // given
    final var bytes = VALID_SNAPSHOT_JSON.getBytes(StandardCharsets.UTF_8);

    // when
    final var parsed = SnapshotManifest.fromJson(bytes);

    // then
    assertThat(parsed.snapshotId()).isEqualTo("s1");
  }

  @ParameterizedTest
  @MethodSource("invalidSnapshotJson")
  void shouldRejectCoercedOrEmptyFieldValuesInJson(final String json) {
    // given
    final var bytes = json.getBytes(StandardCharsets.UTF_8);

    // when / then
    assertThatThrownBy(() -> SnapshotManifest.fromJson(bytes)).isInstanceOf(IOException.class);
  }

  private static Stream<String> invalidSnapshotJson() {
    return Stream.of(
        VALID_SNAPSHOT_JSON.replace("\"processedPosition\":5", "\"processedPosition\":5.9"),
        VALID_SNAPSHOT_JSON.replace("\"processedPosition\":5", "\"processedPosition\":\"5\""),
        VALID_SNAPSHOT_JSON.replace(
            "\"uploadedAt\":\"2026-01-01T00:00:00Z\"", "\"uploadedAt\":1700000000"),
        VALID_SNAPSHOT_JSON.replace(
            "\"uploadedAt\":\"2026-01-01T00:00:00Z\"", "\"uploadedAt\":1700000000.123"),
        VALID_SNAPSHOT_JSON.replace(
            "\"uploadedAt\":\"2026-01-01T00:00:00Z\"", "\"uploadedAt\":\"1700000000\""),
        VALID_SNAPSHOT_JSON.replace(
            "\"uploadedAt\":\"2026-01-01T00:00:00Z\"", "\"uploadedAt\":\"1700000000.123\""),
        VALID_SNAPSHOT_JSON.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":123"),
        VALID_SNAPSHOT_JSON.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":1.5"),
        VALID_SNAPSHOT_JSON.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":false"),
        VALID_SNAPSHOT_JSON.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":\"\""),
        VALID_SNAPSHOT_JSON.replace("\"name\":\"a.sst\"", "\"name\":true"),
        VALID_SNAPSHOT_JSON.replace("\"name\":\"a.sst\"", "\"name\":7"),
        VALID_SNAPSHOT_JSON.replace("\"name\":\"a.sst\"", "\"name\":\"\""),
        VALID_SNAPSHOT_JSON.replace(
            "\"snapshotId\":\"s1\"", "\"snapshotId\":\"s1\",\"historyId\":\"\""));
  }
}

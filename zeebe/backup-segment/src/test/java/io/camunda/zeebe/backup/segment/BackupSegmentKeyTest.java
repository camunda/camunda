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

import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupSegmentKeyTest {

  private static final UUID HISTORY_ID = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final String VALID_HISTORY = HISTORY_ID.toString();
  private static final String VALID_NAME = "00000000000000000001-0123456789ab.seg";

  @ParameterizedTest
  @MethodSource("specialClusterAndTenantIds")
  void shouldRoundTripSegmentKeyWithEncodedIdentifiers(final String cluster, final String tenant) {
    // given
    final var logId = new LogId(cluster, tenant, 7);
    final var key = BackupSegmentKey.random(logId, HISTORY_ID, 42);

    // when
    final var rendered = key.key();
    final var parsed = BackupSegmentKey.parse(rendered);

    // then
    assertThat(parsed).isEqualTo(key);
    assertThat(parsed.key()).isEqualTo(rendered);
    assertThat(rendered)
        .startsWith(logId.segmentsPrefix(HISTORY_ID))
        .endsWith("/00000000000000000042-" + key.rand() + ".seg");
  }

  @ParameterizedTest
  @MethodSource("specialClusterAndTenantIds")
  void shouldFormatHistoryManifestKeyUnderHistoriesPrefix(
      final String cluster, final String tenant) {
    // given
    final var logId = new LogId(cluster, tenant, 7);

    // when
    final var key = logId.historyManifestKey(HISTORY_ID);

    // then
    assertThat(key)
        .startsWith(LogId.historiesPrefix(cluster, tenant))
        .endsWith("/" + HISTORY_ID + "/7.json");
  }

  @Test
  void shouldEncodeSnapshotIdUnderSeparateManifestAndDataPrefixes() {
    // given
    final var logId = new LogId("cluster-1", "<default>", 7);

    // when
    final var key = logId.snapshotManifestKey("snap/1");

    // then
    assertThat(key).isEqualTo(logId.snapshotsPrefix() + "manifests/snap%2F1.json");
    assertThat(logId.tryParseSnapshotManifestKey(key)).contains("snap/1");
    assertThat(new LogId("cluster-1", "<default>", 8).tryParseSnapshotManifestKey(key)).isEmpty();
    assertThat(logId.snapshotPrefix("snap/1"))
        .isEqualTo(logId.snapshotsPrefix() + "data/snap%2F1/");
  }

  @ParameterizedTest
  @ValueSource(strings = {"a/b", "a b", "a%2fb", "%61", "a/b%20c", "a%20b/c"})
  void shouldRejectNonCanonicalSnapshotManifestKeys(final String rawId) {
    final var logId = new LogId("cluster", "tenant", 1);
    final var key = logId.snapshotManifestsPrefix() + rawId + ".json";

    assertThat(logId.tryParseSnapshotManifestKey(key)).isEmpty();
  }

  @Test
  void shouldDecodeOnlyDirectSnapshotDataKeysOfThisPartition() {
    // given
    final var logId = new LogId("cluster", "tenant", 1);
    final var id = "٤-١-٨-٨-٠";
    final var prefix = logId.snapshotPrefix(id);
    final var key = prefix + "CURRENT";

    // when / then
    assertThat(logId.tryParseSnapshotDataKey(key)).contains(id);
    assertThat(new LogId("cluster", "tenant", 2).tryParseSnapshotDataKey(key)).isEmpty();
    assertThat(logId.tryParseSnapshotDataKey(logId.snapshotDataPrefix() + "file")).isEmpty();
    assertThat(logId.tryParseSnapshotDataKey(prefix)).isEmpty();
    assertThat(logId.tryParseSnapshotDataKey(prefix + "nested/file")).isEmpty();
    assertThat(logId.tryParseSnapshotDataKey(logId.snapshotDataPrefix() + id + "/file")).isEmpty();
    assertThat(logId.tryParseSnapshotDataKey(logId.snapshotDataPrefix() + "%34/file")).isEmpty();
  }

  @Test
  void shouldRejectUnpairedSurrogateInSnapshotId() {
    // given
    final var logId = new LogId("cluster", "tenant", 1);
    final var unpairedSurrogate = "bad-\uD800-id";

    // when / then
    assertThatThrownBy(() -> logId.snapshotManifestKey(unpairedSurrogate))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldSortSegmentKeysLexicographicallyByLastIndex() {
    // given
    final var logId = new LogId("c", "t", 1);

    // when
    final var index9 = BackupSegmentKey.random(logId, HISTORY_ID, 9);
    final var index10 = BackupSegmentKey.random(logId, HISTORY_ID, 10);

    // then
    assertThat(index9.key()).isLessThan(index10.key());
  }

  @Test
  void shouldGenerateDistinctRandomSuffixesForSameLastIndex() {
    // given
    final var logId = new LogId("c", "t", 1);

    // when
    final var first = BackupSegmentKey.random(logId, HISTORY_ID, 10);
    final var second = BackupSegmentKey.random(logId, HISTORY_ID, 10);

    // then
    assertThat(first.key()).isNotEqualTo(second.key());
  }

  @ParameterizedTest
  @MethodSource("invalidSegmentKeys")
  void shouldReturnEmptyFromTryParseForInvalidKey(final String invalidKey) {
    // given / when
    final var parsed = BackupSegmentKey.tryParse(invalidKey);

    // then
    assertThat(parsed).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("invalidSegmentKeys")
  void shouldThrowFromParseForInvalidKey(final String invalidKey) {
    // given / when / then
    assertThatThrownBy(() -> BackupSegmentKey.parse(invalidKey))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @ResourceLock(Resources.LOCALE)
  void shouldFormatKeysIndependentlyOfJvmFormatLocale() {
    // given
    final var previous = Locale.getDefault(Locale.Category.FORMAT);
    final var logId = new LogId("cluster-1", "tenant-1", 12);

    try {
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));

      // when
      final var key = BackupSegmentKey.random(logId, HISTORY_ID, 987654321L);
      final var rendered = key.key();
      final var parsed = BackupSegmentKey.parse(rendered);

      // then
      assertThat(logId.segmentsPrefix(HISTORY_ID))
          .isEqualTo("cluster-1/tenant-1/12/" + HISTORY_ID + "/");
      assertThat(logId.historyManifestKey(HISTORY_ID))
          .isEqualTo("cluster-1/tenant-1/histories/" + HISTORY_ID + "/12.json");
      assertThat(logId.snapshotsPrefix()).isEqualTo("cluster-1/tenant-1/12/snapshots/");
      assertThat(rendered)
          .isEqualTo(
              "cluster-1/tenant-1/12/"
                  + HISTORY_ID
                  + "/00000000000987654321-"
                  + key.rand()
                  + ".seg");
      assertThat(parsed).isEqualTo(key);
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, previous);
    }
  }

  private static Stream<Arguments> specialClusterAndTenantIds() {
    return Stream.of(
        Arguments.of("cluster-1", "<default>"),
        Arguments.of("a/b", "t/1"),
        Arguments.of("with space", "t%20x"),
        Arguments.of("..", ".."),
        Arguments.of(".", "t/1"),
        Arguments.of("100%ok", "<default>"),
        Arguments.of("ü", "日本語"));
  }

  private static Stream<String> invalidSegmentKeys() {
    return Stream.of(
        "c/t/1/" + VALID_HISTORY + "/readme.txt",
        "c/t/1/" + VALID_HISTORY + "/not-a-segment.seg",
        "c/t/1/" + VALID_HISTORY + "/1-0123456789ab.seg",
        "c/t/1/" + VALID_HISTORY + "/00000000000000000001-0123456789AB.seg",
        "c/t/1/not-a-uuid/" + VALID_NAME,
        "c/t/1/1-2-3-4-5/" + VALID_NAME, // shortened non-canonical UUID
        "c/t/1/01960000-0000-7000-8000-00000000000A/" + VALID_NAME, // uppercase UUID
        "c/t/-1/" + VALID_HISTORY + "/" + VALID_NAME,
        "c/t/01/" + VALID_HISTORY + "/" + VALID_NAME, // leading zero partition
        "c/t/1/" + VALID_HISTORY + "/" + VALID_NAME + "/extra",
        "c/t/1/" + VALID_HISTORY + "/99999999999999999999-0123456789ab.seg", // Long overflow
        "c%2/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // truncated escape
        "c%ZZ/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // invalid hex
        "c%FF/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // malformed UTF-8
        "Ł/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // raw non-ASCII char
        "../t/1/" + VALID_HISTORY + "/" + VALID_NAME, // traversal segment
        "./t/1/" + VALID_HISTORY + "/" + VALID_NAME,
        "%41/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // unnecessary escape of 'A'
        "a%2Eb/t/1/" + VALID_HISTORY + "/" + VALID_NAME, // unnecessary escape of '.'
        "a%2fb/t/1/" + VALID_HISTORY + "/" + VALID_NAME); // lowercase %2f
  }
}

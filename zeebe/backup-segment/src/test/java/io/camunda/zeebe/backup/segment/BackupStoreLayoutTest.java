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

import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

final class BackupStoreLayoutTest {

  @Test
  void shouldRoundTripSegmentKeysWithSpecialCharactersAndPercentEncoding() {
    final var history = UUID.fromString("01960000-0000-7000-8000-000000000001");
    for (final var cluster : List.of("cluster-1", "a/b", "with space", "..", ".", "100%ok", "ü")) {
      for (final var tenant : List.of("<default>", "t/1", "t%20x", "..", "日本語")) {
        final var logId = new LogId(cluster, tenant, 7);
        final var key = BackupSegmentKey.random(logId, history, 42);
        final var rendered = key.key();
        final var parsed = BackupSegmentKey.parse(rendered);

        assertThat(parsed).isEqualTo(key);
        assertThat(parsed.key()).isEqualTo(rendered);
        assertThat(rendered).startsWith(logId.segmentsPrefix(history));
        assertThat(rendered).endsWith("/00000000000000000042-" + key.rand() + ".seg");
        assertThat(logId.historyManifestKey(history))
            .startsWith(LogId.historiesPrefix(cluster, tenant))
            .endsWith("/" + history + "/7.json");
        assertThat(logId.snapshotManifestKey("snap/1"))
            .isEqualTo(logId.snapshotsPrefix() + "snap%2F1/manifest.json");
      }
    }
  }

  @Test
  void shouldSortSegmentKeysByLastIndexAndAvoidCollisions() {
    final var logId = new LogId("c", "t", 1);
    final var history = UUID.fromString("01960000-0000-7000-8000-000000000001");
    final var k1 = BackupSegmentKey.random(logId, history, 9);
    final var k2 = BackupSegmentKey.random(logId, history, 10);
    final var k3 = BackupSegmentKey.random(logId, history, 10);

    assertThat(k1.key()).isLessThan(k2.key());
    assertThat(k2.key()).isNotEqualTo(k3.key());
  }

  @Test
  void shouldReturnEmptyFromTryParseForUnrecognizedOrNonCanonicalKeys() {
    final var validHistory = "01960000-0000-7000-8000-000000000001";
    final var validName = "00000000000000000001-0123456789ab.seg";

    final var rejected =
        List.of(
            "c/t/1/" + validHistory + "/readme.txt",
            "c/t/1/" + validHistory + "/not-a-segment.seg",
            "c/t/1/" + validHistory + "/1-0123456789ab.seg",
            "c/t/1/" + validHistory + "/00000000000000000001-0123456789AB.seg",
            "c/t/1/not-a-uuid/" + validName,
            "c/t/1/1-2-3-4-5/" + validName, // shortened non-canonical UUID
            "c/t/1/01960000-0000-7000-8000-00000000000A/" + validName, // uppercase UUID
            "c/t/-1/" + validHistory + "/" + validName,
            "c/t/01/" + validHistory + "/" + validName, // leading zero partition
            "c/t/1/" + validHistory + "/" + validName + "/extra",
            "c/t/1/" + validHistory + "/99999999999999999999-0123456789ab.seg", // Long overflow
            "c%2/t/1/" + validHistory + "/" + validName, // truncated escape
            "c%ZZ/t/1/" + validHistory + "/" + validName, // invalid hex
            "c%FF/t/1/" + validHistory + "/" + validName, // malformed UTF-8
            "Ł/t/1/" + validHistory + "/" + validName, // raw non-ASCII char (U+0141)
            "../t/1/" + validHistory + "/" + validName, // literal traversal segment
            "./t/1/" + validHistory + "/" + validName,
            "%41/t/1/" + validHistory + "/" + validName, // non-canonical escape of unreserved 'A'
            "a%2Eb/t/1/"
                + validHistory
                + "/"
                + validName, // unnecessary escape of '.' inside segment
            "a%2fb/t/1/" + validHistory + "/" + validName); // non-canonical lowercase %2f

    for (final var key : rejected) {
      assertThat(BackupSegmentKey.tryParse(key)).as("key: %s", key).isEmpty();
      assertThatThrownBy(() -> BackupSegmentKey.parse(key))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void shouldRejectInvalidEncodingAndDecodingInputsIncludingUnpairedSurrogates() {
    final var unpairedSurrogate = "bad-\uD800-id";
    final var validLog = new LogId("cluster", "tenant", 1);

    assertThatThrownBy(() -> KeyEncoding.encode("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.encode(unpairedSurrogate))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> validLog.snapshotManifestKey(unpairedSurrogate))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical(""))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("."))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical(".."))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("abc%2"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("abc%GG"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("abc%FF"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("a%2fb"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("a%41b"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("a%2Eb"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("Ł"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical("a/b"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldResolveHistoryLineageAcrossMultipleAndEmptyForks() throws IOException {
    final var h0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
    final var h1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
    final var h2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
    final var h3 = UUID.fromString("01960000-0000-7000-8000-000000000003");
    final var manifests =
        Map.<UUID, HistoryManifest>of(
            h0, HistoryManifest.root(h0, 1),
            h1, HistoryManifest.fork(h1, 1, h0, 100),
            h2, HistoryManifest.fork(h2, 1, h1, 100),
            h3, HistoryManifest.fork(h3, 1, h2, 250));

    final HistoryLineage.ManifestLoader loader = (id, p) -> manifests.get(id);

    assertThat(HistoryLineage.resolve(h3, 1, 400, loader).stretches())
        .containsExactly(
            new Stretch(h0, 0, 100),
            new Stretch(h1, 100, 100),
            new Stretch(h2, 100, 250),
            new Stretch(h3, 250, 400));

    // Target strictly before h3's fork omits h3
    assertThat(HistoryLineage.resolve(h3, 1, 200, loader).stretches())
        .containsExactly(
            new Stretch(h0, 0, 100), new Stretch(h1, 100, 100), new Stretch(h2, 100, 200));

    // Target exactly at h2's fork index retains both empty forks (h1 and h2)
    assertThat(HistoryLineage.resolve(h2, 1, 100, loader).stretches())
        .containsExactly(
            new Stretch(h0, 0, 100), new Stretch(h1, 100, 100), new Stretch(h2, 100, 100));
  }

  @Test
  void shouldRejectCyclesMissingAndMismatchedManifestsInHistoryLineage() {
    final var a = UUID.fromString("01960000-0000-7000-8000-00000000000a");
    final var b = UUID.fromString("01960000-0000-7000-8000-00000000000b");
    final var cycle =
        Map.<UUID, HistoryManifest>of(
            a, HistoryManifest.fork(a, 1, b, 10),
            b, HistoryManifest.fork(b, 1, a, 5));

    assertThatThrownBy(() -> HistoryLineage.resolve(a, 1, 20, (id, p) -> cycle.get(id)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ancestor");

    assertThatThrownBy(() -> HistoryLineage.resolve(a, 1, 20, (id, p) -> null))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Missing");

    final var wrongPartition = HistoryManifest.root(a, 2);
    assertThatThrownBy(() -> HistoryLineage.resolve(a, 1, 20, (id, p) -> wrongPartition))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("partition");
  }

  @Test
  void shouldSelectLatestHistoryDeterministicallyIncludingInstantMin() {
    final var h1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
    final var h2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
    final var h3 = UUID.fromString("01960000-0000-7000-8000-000000000003");
    final var t1 = Instant.parse("2026-01-01T00:00:00Z");
    final var t2 = Instant.parse("2026-01-02T00:00:00Z");

    assertThat(HistoryManifest.latest(List.of())).isEmpty();

    // Undated manifest with larger UUID must still lose to a manifest explicitly dated Instant.MIN
    final var datedMin = HistoryManifest.root(h1, 1).withCreatedAt(Instant.MIN);
    final var undatedLargerUuid = HistoryManifest.root(h3, 1);
    assertThat(HistoryManifest.latest(List.of(undatedLargerUuid, datedMin))).contains(datedMin);

    // Later timestamp wins; ties break by larger UUID text
    final var m1 = HistoryManifest.root(h1, 1).withCreatedAt(t1);
    final var m2 = HistoryManifest.fork(h2, 1, h1, 10).withCreatedAt(t2);
    final var m3 = HistoryManifest.fork(h3, 1, h1, 10).withCreatedAt(t2);
    assertThat(HistoryManifest.latest(List.of(m1, m2, m3))).contains(m3);
  }

  @Test
  void shouldRoundTripManifestsAndIgnoreUnknownJsonFields() throws IOException {
    final var h0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
    final var h1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
    final var now = Instant.parse("2026-01-01T12:34:56.789Z");

    final var root = HistoryManifest.root(h0, 0).withCreatedAt(now);
    assertThat(HistoryManifest.fromJson(root.toJson())).isEqualTo(root);

    final var fork = HistoryManifest.fork(h1, 3, h0, 0).withCreatedAt(now);
    assertThat(HistoryManifest.fromJson(fork.toJson())).isEqualTo(fork);

    final var historyWithExtra =
        """
        {"historyId":"%s","partitionId":3,"parentHistoryId":"%s","forkIndex":100,"createdAt":"2026-01-01T12:34:56.789Z","futureField":true}
        """
            .formatted(h1, h0);
    assertThat(HistoryManifest.fromJson(historyWithExtra.getBytes(StandardCharsets.UTF_8)))
        .isEqualTo(HistoryManifest.fork(h1, 3, h0, 100).withCreatedAt(now));

    final var snapshot =
        new SnapshotManifest(
            "100-1-50-40-60",
            0,
            0,
            0,
            0,
            0,
            0,
            Optional.of(h1),
            now,
            List.of(new SnapshotManifest.FileEntry("000001.sst", 0)));
    assertThat(SnapshotManifest.fromJson(snapshot.toJson())).isEqualTo(snapshot);

    final var snapshotWithExtra =
        """
        {"snapshotId":"100-1-50-40-60","index":100,"term":1,"processedPosition":50,"minExportedPosition":40,"maxExportedPosition":55,"lastFollowupEventPosition":60,"uploadedAt":"2026-01-01T12:34:56.789Z","files":[{"name":"000001.sst","size":1024,"sha256":"abc"}],"futureField":"ignored"}
        """;
    final var parsedSnap =
        SnapshotManifest.fromJson(snapshotWithExtra.getBytes(StandardCharsets.UTF_8));
    assertThat(parsedSnap.historyId()).isEmpty();
    assertThat(parsedSnap.isBefore(61)).isTrue();
    assertThat(parsedSnap.isBefore(60)).isFalse();
    assertThat(parsedSnap.isBefore(55)).isFalse();
    assertThat(parsedSnap.isBefore(50)).isFalse();
  }

  @Test
  void shouldRejectMissingOrNullRequiredNumericFieldsInManifestJson() {
    final var h0 = UUID.fromString("01960000-0000-7000-8000-000000000000");

    // Missing partitionId in HistoryManifest must not default to 0
    final var missingPartition =
        """
        {"historyId":"%s"}
        """
            .formatted(h0);
    assertThatThrownBy(
            () -> HistoryManifest.fromJson(missingPartition.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("partitionId");

    // Half-populated fork fields must fail
    final var halfFork =
        """
        {"historyId":"%s","partitionId":1,"parentHistoryId":"%s"}
        """
            .formatted(h0, UUID.randomUUID());
    assertThatThrownBy(() -> HistoryManifest.fromJson(halfFork.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    // Missing positions or file size in SnapshotManifest must not default to 0
    final var missingPositions =
        """
        {"snapshotId":"s1","index":10,"term":1,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}
        """;
    assertThatThrownBy(
            () -> SnapshotManifest.fromJson(missingPositions.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("processedPosition");

    final var nullMaxExported =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,"maxExportedPosition":null,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}
        """;
    assertThatThrownBy(
            () -> SnapshotManifest.fromJson(nullMaxExported.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("maxExportedPosition");

    final var missingFileSize =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,"maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z","files":[{"name":"a.sst"}]}
        """;
    assertThatThrownBy(
            () -> SnapshotManifest.fromJson(missingFileSize.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("size");

    // Fractional numbers, quoted numbers, and top-level JSON null must be rejected
    final var fractionalForkIndex =
        """
        {"historyId":"%s","partitionId":1,"parentHistoryId":"%s","forkIndex":10.5}
        """
            .formatted(h0, UUID.randomUUID());
    assertThatThrownBy(
            () -> HistoryManifest.fromJson(fractionalForkIndex.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    final var quotedPartition =
        """
        {"historyId":"%s","partitionId":"1"}
        """
            .formatted(h0);
    assertThatThrownBy(
            () -> HistoryManifest.fromJson(quotedPartition.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    final var fractionalPosition =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5.9,"minExportedPosition":5,"maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}
        """;
    assertThatThrownBy(
            () -> SnapshotManifest.fromJson(fractionalPosition.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    final var quotedPosition =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":"5","minExportedPosition":5,"maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z","files":[]}
        """;
    assertThatThrownBy(
            () -> SnapshotManifest.fromJson(quotedPosition.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    assertThatThrownBy(() -> HistoryManifest.fromJson("null".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("not null");
    assertThatThrownBy(() -> SnapshotManifest.fromJson("null".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("not null");

    // Trailing JSON tokens after a valid manifest must be rejected
    final var validHistoryJson =
        new String(HistoryManifest.root(h0, 1).toJson(), StandardCharsets.UTF_8);
    assertThatThrownBy(
            () ->
                HistoryManifest.fromJson(
                    (validHistoryJson + " {}").getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);

    final var validSnapshotJson =
        new String(
            new SnapshotManifest("s1", 1, 1, 1, 1, 1, 1, Optional.empty(), Instant.EPOCH, List.of())
                .toJson(),
            StandardCharsets.UTF_8);
    assertThatThrownBy(
            () ->
                SnapshotManifest.fromJson(
                    (validSnapshotJson + " 123").getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);
  }

  @Test
  void shouldRejectNonStringScalarsInStringFieldsAndEmptyManifestValues() throws IOException {
    // given
    final var validSnapshot =
        """
        {"snapshotId":"s1","index":10,"term":1,"processedPosition":5,"minExportedPosition":5,\
        "maxExportedPosition":5,"lastFollowupEventPosition":6,"uploadedAt":"2026-01-01T00:00:00Z",\
        "files":[{"name":"a.sst","size":1}]}""";
    final var invalidSnapshots =
        List.of(
            validSnapshot.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":123"),
            validSnapshot.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":1.5"),
            validSnapshot.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":false"),
            validSnapshot.replace("\"snapshotId\":\"s1\"", "\"snapshotId\":\"\""),
            validSnapshot.replace("\"name\":\"a.sst\"", "\"name\":true"),
            validSnapshot.replace("\"name\":\"a.sst\"", "\"name\":7"),
            validSnapshot.replace("\"name\":\"a.sst\"", "\"name\":\"\""),
            validSnapshot.replace(
                "\"snapshotId\":\"s1\"", "\"snapshotId\":\"s1\",\"historyId\":\"\""));
    final var rootWithEmptyParent =
        """
        {"historyId":"01960000-0000-7000-8000-000000000000","partitionId":1,"parentHistoryId":""}""";

    // when, then
    assertThat(SnapshotManifest.fromJson(validSnapshot.getBytes(StandardCharsets.UTF_8)))
        .extracting(SnapshotManifest::snapshotId)
        .isEqualTo("s1");
    for (final var json : invalidSnapshots) {
      assertThatThrownBy(() -> SnapshotManifest.fromJson(json.getBytes(StandardCharsets.UTF_8)))
          .as(json)
          .isInstanceOf(IOException.class);
    }
    assertThatThrownBy(
            () -> HistoryManifest.fromJson(rootWithEmptyParent.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IOException.class);
  }

  @Test
  @ResourceLock(Resources.LOCALE)
  void shouldFormatAndParseKeysIndependentlyOfJvmFormatLocale() {
    final var previous = Locale.getDefault(Locale.Category.FORMAT);
    try {
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
      final var logId = new LogId("cluster-1", "tenant-1", 12);
      final var history = UUID.fromString("01960000-0000-7000-8000-000000000001");
      final var key = BackupSegmentKey.random(logId, history, 987654321L);

      assertThat(logId.segmentsPrefix(history)).isEqualTo("cluster-1/tenant-1/12/" + history + "/");
      assertThat(logId.historyManifestKey(history))
          .isEqualTo("cluster-1/tenant-1/histories/" + history + "/12.json");
      assertThat(logId.snapshotsPrefix()).isEqualTo("cluster-1/tenant-1/12/snapshots/");
      assertThat(key.key())
          .isEqualTo(
              "cluster-1/tenant-1/12/" + history + "/00000000000987654321-" + key.rand() + ".seg");
      assertThat(BackupSegmentKey.parse(key.key())).isEqualTo(key);
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, previous);
    }
  }
}

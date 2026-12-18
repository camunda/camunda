/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest.FileEntry;
import io.camunda.zeebe.backup.upload.SnapshotArchive.ArchivedSnapshot;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotArchiveTest {

  private static final LogId LOG_ID = new LogId("cluster", "tenant", 2);
  private static final String HINT = "cluster/tenant/2/snapshots.latest";
  private static final int MAX_HINT_BYTES = 256;
  private static final UUID HISTORY_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final Instant NOW = Instant.parse("2026-04-01T12:00:00Z");

  @TempDir Path tempDir;

  private final InMemoryObjectStore backing = new InMemoryObjectStore();
  private final RecordingStore store = new RecordingStore(backing);
  private final SnapshotArchive archive = new SnapshotArchive(store, InstantSource.fixed(NOW));

  @Test
  void shouldBoundOversizedSnapshotManifestReads() {
    // given
    final String id = "1-1-1-1";
    final String key = LOG_ID.snapshotManifestKey(id);
    backing.put(key, new byte[ManifestCodec.MAX_JSON_BYTES + 2]);
    final String error =
        "SnapshotManifest exceeds maximum size: " + (ManifestCodec.MAX_JSON_BYTES + 1);

    // when / then
    assertThatThrownBy(() -> archive.getManifest(LOG_ID, id))
        .isInstanceOf(UncheckedIOException.class)
        .hasRootCauseMessage(error);
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(store.operations)
        .containsExactly(
            "getRange " + key, "list " + LOG_ID.snapshotManifestsPrefix(), "getRange " + key);
  }

  @Test
  void shouldWriteManifestAfterFilesAndAwaitReplicationOfAllObjects() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir, 100);
    final String prefix = LOG_ID.snapshotPrefix(snapshot.getId());
    final String manifestKey = LOG_ID.snapshotManifestKey(snapshot.getId());
    final String checksumKey = prefix + snapshot.getId() + ".checksum";

    // when
    final var result = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // then
    assertThat(store.operations)
        .containsExactly(
            "getRange " + manifestKey,
            "putFile " + prefix + "000001.sst",
            "putFile " + checksumKey,
            "putFile " + prefix + "CURRENT",
            "put " + manifestKey,
            "awaitReplication "
                + List.of(prefix + "000001.sst", checksumKey, prefix + "CURRENT", manifestKey),
            "getRange " + HINT,
            "put " + HINT);
    assertThat(result.uploadedBytes()).isGreaterThan(backing.get(manifestKey).orElseThrow().length);

    final SnapshotManifest manifest = result.manifest();
    assertThat(manifest)
        .extracting(
            SnapshotManifest::snapshotId,
            SnapshotManifest::index,
            SnapshotManifest::term,
            SnapshotManifest::processedPosition,
            SnapshotManifest::minExportedPosition,
            SnapshotManifest::maxExportedPosition,
            SnapshotManifest::lastFollowupEventPosition,
            SnapshotManifest::historyId,
            SnapshotManifest::uploadedAt)
        .containsExactly(
            snapshot.getId(), 100L, 1L, 100L, 95L, 96L, 100L, Optional.of(HISTORY_ID), NOW);
    assertThat(manifest.files())
        .containsExactly(
            new FileEntry("000001.sst", 7),
            new FileEntry(snapshot.getId() + ".checksum", 12),
            new FileEntry("CURRENT", 8));
    assertThat(archive.getManifest(LOG_ID, snapshot.getId())).contains(manifest);
  }

  @Test
  void shouldReturnExistingManifestWithoutUploadingAgainButAwaitItsReplication() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir, 100);
    final var first = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    store.operations.clear();

    // when
    final var second =
        new SnapshotArchive(store, InstantSource.fixed(NOW.plusSeconds(60)))
            .uploadIfAbsent(LOG_ID, snapshot, Optional.empty());

    // then
    assertThat(second.uploadedBytes()).isZero();
    assertThat(second.manifest()).isEqualTo(first.manifest());
    assertThat(store.operations)
        .containsExactly(
            "getRange " + LOG_ID.snapshotManifestKey(snapshot.getId()),
            "awaitReplication " + SnapshotArchive.objectKeys(LOG_ID, first.manifest()));
  }

  @Test
  void shouldNotWriteManifestWhenAFileFailsToUpload() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir, 100);
    store.failPutFile = true;

    // when
    assertThatThrownBy(() -> archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)))
        .isInstanceOf(UncheckedIOException.class);

    // then
    assertThat(archive.getManifest(LOG_ID, snapshot.getId())).isEmpty();
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(store.operations).noneMatch(op -> op.startsWith("put ") || op.startsWith("await"));
  }

  @Test
  void shouldListOnlyCompleteSnapshotsNewestFirstByNumericProgress() {
    // given - index 1000 sorts before 999 as a string, and 1100's files lack a manifest
    final var older = TestPersistedSnapshot.create(tempDir, 999);
    final var newer = TestPersistedSnapshot.create(tempDir, 1000);
    final var incomplete = TestPersistedSnapshot.create(tempDir, 1100);
    archive.uploadIfAbsent(LOG_ID, newer, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, older, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, incomplete, Optional.of(HISTORY_ID));
    backing.delete(LOG_ID.snapshotManifestKey(incomplete.getId()));

    final var otherPartition = new LogId("cluster", "tenant", 3);
    archive.uploadIfAbsent(otherPartition, older, Optional.of(HISTORY_ID));

    // when
    final List<ArchivedSnapshot> listed = archive.listComplete(LOG_ID);

    // then
    assertThat(listed)
        .extracting(archived -> archived.manifest().snapshotId())
        .containsExactly(newer.getId(), older.getId());
    assertThat(listed).extracting(ArchivedSnapshot::lastModified).doesNotContainNull();
  }

  @Test
  void shouldDiscoverSnapshotsWithoutListingOrReadingDataFiles() {
    // given
    final var manifest =
        new SnapshotManifest(
            "snap/1", 1, 1, 1, 1, 1, 1, Optional.empty(), NOW, List.of(new FileEntry("0.sst", 1)));
    final String prefix = LOG_ID.snapshotManifestsPrefix();
    final String key = prefix + "snap%2F1.json";
    backing.put(key, manifest.toJson());
    for (final String invalid :
        List.of("snap/1.json", "id.json.tmp", ".json", "snap%2f1.json", "%73nap%2F1.json")) {
      backing.put(prefix + invalid, new byte[] {1});
    }
    final String data = LOG_ID.snapshotPrefix(manifest.snapshotId());
    for (int i = 0; i < 2_000; i++) {
      backing.put(data + i + ".sst", new byte[] {1});
    }

    // when
    final var listed = archive.listComplete(LOG_ID);
    final var newest = archive.newestComplete(LOG_ID, ignored -> true);

    // then
    assertThat(store.operations)
        .containsExactly("list " + prefix, "getRange " + key, "list " + prefix, "getRange " + key);
    assertThat(listed).extracting(ArchivedSnapshot::manifest).containsExactly(manifest);
    assertThat(newest).contains(manifest);
  }

  @Test
  void shouldDiscoverCompleteSnapshotsAcrossManifestPages() {
    // given - four-digit IDs put 2000 and 2001 on the second page
    for (int i = 1_000; i <= 2_001; i++) {
      final var manifest =
          new SnapshotManifest(
              Integer.toString(i),
              i,
              1,
              i,
              i,
              i,
              i,
              Optional.empty(),
              NOW,
              List.of(new FileEntry("0.sst", 1)));
      backing.put(LOG_ID.snapshotManifestKey(manifest.snapshotId()), manifest.toJson());
    }

    // when
    final var listed = archive.listComplete(LOG_ID);
    final var newest = archive.newestComplete(LOG_ID, manifest -> manifest.index() <= 2_000);

    // then
    assertThat(listed)
        .hasSize(1_002)
        .extracting(snapshot -> snapshot.manifest().index())
        .startsWith(2_001L, 2_000L);
    assertThat(newest).map(SnapshotManifest::index).hasValue(2_000L);
  }

  @Test
  void shouldWarnAndSkipInvalidManifestsOnlyDuringDiscovery() {
    // given - both invalid keys sort before the valid snapshots
    final var older =
        archive
            .uploadIfAbsent(LOG_ID, TestPersistedSnapshot.create(tempDir, 100), Optional.empty())
            .manifest();
    final var newer =
        archive
            .uploadIfAbsent(LOG_ID, TestPersistedSnapshot.create(tempDir, 200), Optional.empty())
            .manifest();
    final String corrupt = LOG_ID.snapshotManifestKey("0-corrupt");
    final String mismatched = LOG_ID.snapshotManifestKey("0-mismatched");
    backing.put(corrupt, "invalidPayload".getBytes(StandardCharsets.UTF_8));
    backing.put(mismatched, newer.toJson());

    try (final var logs = LogCapturer.capturing(SnapshotArchive.class, Level.WARN)) {
      // when - then
      assertThat(archive.listComplete(LOG_ID))
          .extracting(ArchivedSnapshot::manifest)
          .containsExactly(newer, older);
      assertThat(archive.newestComplete(LOG_ID, ignored -> true)).contains(newer);
      assertThat(logs.messagesAt(Level.WARN))
          .satisfiesExactly(
              message -> assertThat(message).contains(corrupt),
              message -> assertThat(message).contains(mismatched),
              message -> assertThat(message).contains(corrupt),
              message -> assertThat(message).contains(mismatched));
      assertThat(logs.containsInMessagesOrThrowables("invalidPayload")).isFalse();
    }

    for (final String id : List.of("0-corrupt", "0-mismatched")) {
      final String key = LOG_ID.snapshotManifestKey(id);
      assertThatThrownBy(() -> archive.getManifest(LOG_ID, id))
          .isInstanceOf(UncheckedIOException.class)
          .hasMessageContaining(key);
      assertThatThrownBy(() -> archive.download(LOG_ID, id, tempDir))
          .isInstanceOf(UncheckedIOException.class)
          .hasMessageContaining(key);
    }
  }

  @Test
  void shouldFindNewestEligibleCompleteSnapshot() {
    // given - index 1000 sorts before 999 and 1100 as a string
    final var older = TestPersistedSnapshot.create(tempDir, 999);
    final var newer = TestPersistedSnapshot.create(tempDir, 1000);
    final var newest = TestPersistedSnapshot.create(tempDir, 1100);
    archive.uploadIfAbsent(LOG_ID, newer, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, older, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, newest, Optional.of(HISTORY_ID));

    // when
    final var eligible = archive.newestComplete(LOG_ID, manifest -> manifest.index() < 1100);
    final var none = archive.newestComplete(LOG_ID, manifest -> false);

    // then
    assertThat(eligible).map(SnapshotManifest::snapshotId).hasValue(newer.getId());
    assertThat(none).isEmpty();
  }

  @Test
  void shouldOrderEqualProgressSnapshotsByTermIgnoringUploadTime() {
    // given - the newer term finishes uploading first
    final var newerTerm = TestPersistedSnapshot.create(tempDir, 50, 2, Map.of("a", "a"));
    final var olderTerm = TestPersistedSnapshot.create(tempDir, 50, 1, Map.of("a", "a"));
    archive.uploadIfAbsent(LOG_ID, newerTerm, Optional.of(HISTORY_ID));
    new SnapshotArchive(store, InstantSource.fixed(NOW.plusSeconds(60)))
        .uploadIfAbsent(LOG_ID, olderTerm, Optional.of(HISTORY_ID));

    // when
    final var listed = archive.listComplete(LOG_ID);

    // then
    assertThat(listed)
        .extracting(archived -> archived.manifest().snapshotId())
        .containsExactly(newerTerm.getId(), olderTerm.getId());
  }

  @Test
  void shouldReadOnlyTheHintAndItsManifestAfterOutOfOrderUploads() {
    // given
    final var newer = TestPersistedSnapshot.create(tempDir, 1000);
    final var older = TestPersistedSnapshot.create(tempDir, 999);
    final var result = archive.uploadIfAbsent(LOG_ID, newer, Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(LOG_ID, older, Optional.of(HISTORY_ID));
    store.operations.clear();

    // when
    final var hinted = new SnapshotArchive(store).hintedSnapshot(LOG_ID);

    // then
    assertThat(hinted).contains(result.manifest());
    assertThat(store.operations)
        .containsExactly(
            "getRange " + HINT, "getRange " + LOG_ID.snapshotManifestKey(newer.getId()));
    backing.put(HINT, older.getId().getBytes(StandardCharsets.UTF_8));
    assertThat(archive.newestComplete(LOG_ID, ignored -> true)).contains(result.manifest());
  }

  @Test
  void shouldIgnoreOversizedHintWithoutResolvingATruncatedId() {
    // given
    final String id = "a".repeat(MAX_HINT_BYTES);
    final var manifest =
        new SnapshotManifest(
            id, 1, 1, 1, 1, 1, 1, Optional.empty(), NOW, List.of(new FileEntry("0.sst", 1)));
    backing.put(LOG_ID.snapshotManifestKey(id), manifest.toJson());
    backing.put(HINT, id.getBytes(StandardCharsets.UTF_8));
    assertThat(archive.hintedSnapshot(LOG_ID)).contains(manifest);
    store.operations.clear();

    // when
    backing.put(HINT, (id + "xx").getBytes(StandardCharsets.UTF_8));

    // then
    assertThat(archive.hintedSnapshot(LOG_ID)).isEmpty();
    assertThat(store.operations).containsExactly("getRange " + HINT);
    assertThat(archive.newestComplete(LOG_ID, ignored -> true)).contains(manifest);
  }

  @Test
  void shouldPreserveANewerHintWhenReadingItFails() {
    // given
    final var newer = TestPersistedSnapshot.create(tempDir, 1000);
    final var older = TestPersistedSnapshot.create(tempDir, 999);
    final var result = archive.uploadIfAbsent(LOG_ID, newer, Optional.of(HISTORY_ID));
    final var broken =
        new SnapshotArchive(
            new ForwardingObjectStore(store) {
              @Override
              public Optional<byte[]> getRange(
                  final String key, final long offset, final int length) {
                if (HINT.equals(key)) {
                  throw new IllegalStateException("hint unavailable");
                }
                return super.getRange(key, offset, length);
              }
            });

    // when
    broken.uploadIfAbsent(LOG_ID, older, Optional.of(HISTORY_ID));

    // then
    assertThat(broken.hintedSnapshot(LOG_ID)).isEmpty();
    assertThat(archive.hintedSnapshot(LOG_ID)).contains(result.manifest());
  }

  @Test
  void shouldPreferTheNewHistoryAfterRestoringToALowerIndex() {
    // given
    final var abandoned = TestPersistedSnapshot.create(tempDir, 1000);
    final var restored = TestPersistedSnapshot.create(tempDir, 100);
    archive.uploadIfAbsent(LOG_ID, abandoned, Optional.of(UUID.randomUUID()));

    // when
    final var result = archive.uploadIfAbsent(LOG_ID, restored, Optional.of(HISTORY_ID));

    // then
    assertThat(archive.hintedSnapshot(LOG_ID)).contains(result.manifest());
  }

  @Test
  void shouldCompleteUploadEvenIfHintCannotBeWrittenAndRepairItOnRetry() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir, 100);
    final var broken =
        new SnapshotArchive(
            new ForwardingObjectStore(store) {
              @Override
              public void put(final String key, final byte[] content) {
                if (HINT.equals(key)) {
                  throw new IllegalStateException("hint unavailable");
                }
                super.put(key, content);
              }
            });

    // when
    final var result = broken.uploadIfAbsent(LOG_ID, snapshot, Optional.empty());

    // then
    assertThat(archive.newestComplete(LOG_ID, ignored -> true)).contains(result.manifest());
    assertThat(archive.hintedSnapshot(LOG_ID)).isEmpty();

    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.empty());
    assertThat(archive.hintedSnapshot(LOG_ID)).contains(result.manifest());
  }

  @Test
  void shouldDownloadAllFilesListedInManifest() throws Exception {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir.resolve("local"), 100);
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    final Path target = tempDir.resolve("restored");

    // when
    final var downloaded = archive.download(LOG_ID, snapshot.getId(), target);

    // then
    assertThat(downloaded.files()).containsOnlyKeys(snapshot.files().keySet());
    for (final var file : snapshot.files().entrySet()) {
      assertThat(target.resolve(file.getKey())).hasSameBinaryContentAs(file.getValue());
    }
    assertThat(downloaded.manifest())
        .isEqualTo(archive.getManifest(LOG_ID, snapshot.getId()).get());
  }

  @Test
  void shouldFailDownloadWithoutManifest() {
    assertThatThrownBy(() -> archive.download(LOG_ID, "1-1-1-1", tempDir))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(NoSuchFileException.class);
  }

  @Test
  void shouldFailDownloadWhenFileIsMissing() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir.resolve("local"), 100);
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    backing.delete(LOG_ID.snapshotPrefix(snapshot.getId()) + "CURRENT");

    // when - then
    assertThatThrownBy(() -> archive.download(LOG_ID, snapshot.getId(), tempDir.resolve("t")))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(NoSuchFileException.class)
        .hasMessageContaining("CURRENT");
  }

  @Test
  void shouldFailDownloadWhenFileSizeDiffersFromManifest() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir.resolve("local"), 100);
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    backing.put(
        LOG_ID.snapshotPrefix(snapshot.getId()) + "CURRENT",
        "truncated-or-grown".getBytes(StandardCharsets.UTF_8));

    // when - then
    assertThatThrownBy(() -> archive.download(LOG_ID, snapshot.getId(), tempDir.resolve("t")))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("size mismatch");
  }

  @Test
  void shouldRejectManifestFileNamesEscapingTheTargetDirectory() {
    // given
    final var manifest =
        new SnapshotManifest(
            "1-1-1-1", 1, 1, 1, 1, 1, 1, Optional.empty(), NOW, List.of(new FileEntry("..", 1)));
    backing.put(LOG_ID.snapshotManifestKey("1-1-1-1"), manifest.toJson());

    // when - then
    assertThatThrownBy(() -> archive.download(LOG_ID, "1-1-1-1", tempDir))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldDeleteManifestBeforeFiles() {
    // given
    final var snapshot = TestPersistedSnapshot.create(tempDir, 100);
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    store.operations.clear();

    // when
    archive.delete(LOG_ID, snapshot.getId());

    // then
    assertThat(store.operations)
        .containsExactly(
            "delete " + LOG_ID.snapshotManifestKey(snapshot.getId()),
            "deletePrefix " + LOG_ID.snapshotPrefix(snapshot.getId()));
    assertThat(backing.list(LOG_ID.snapshotsPrefix(), null, 10)).isEmpty();
    assertThat(archive.hintedSnapshot(LOG_ID)).isEmpty();
    archive.delete(LOG_ID, snapshot.getId());
  }

  /** Records the operations relevant to the archive's ordering guarantees. */
  private static final class RecordingStore extends ForwardingObjectStore {
    private final List<String> operations = new CopyOnWriteArrayList<>();
    private volatile boolean failPutFile;

    private RecordingStore(final InMemoryObjectStore delegate) {
      super(delegate);
    }

    @Override
    public List<StoredObject> list(
        final String prefix, final @Nullable String startAfter, final int limit) {
      operations.add("list " + prefix);
      return super.list(prefix, startAfter, limit);
    }

    @Override
    public Optional<byte[]> get(final String key) {
      operations.add("get " + key);
      return super.get(key);
    }

    @Override
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      assertThat(offset).isZero();
      final int maxBytes =
          key.endsWith("/snapshots.latest") ? MAX_HINT_BYTES : ManifestCodec.MAX_JSON_BYTES;
      assertThat(length).isEqualTo(maxBytes + 1);
      operations.add("getRange " + key);
      return super.getRange(key, offset, length);
    }

    @Override
    public void put(final String key, final byte[] content) {
      operations.add("put " + key);
      super.put(key, content);
    }

    @Override
    public void putFile(final String key, final Path file) {
      operations.add("putFile " + key);
      if (failPutFile) {
        throw new UncheckedIOException(new IOException("injected failure"));
      }
      super.putFile(key, file);
    }

    @Override
    public void delete(final String key) {
      operations.add("delete " + key);
      super.delete(key);
    }

    @Override
    public void deletePrefix(final String prefix) {
      operations.add("deletePrefix " + prefix);
      super.deletePrefix(prefix);
    }

    @Override
    public void awaitReplication(final Collection<String> keys) {
      operations.add("awaitReplication " + keys);
      super.awaitReplication(keys);
    }
  }
}

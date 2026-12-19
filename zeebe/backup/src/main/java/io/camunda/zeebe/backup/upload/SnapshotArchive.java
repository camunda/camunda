/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest.FileEntry;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Archives each snapshot under its ID. The manifest is the commit marker: write it last, delete it
 * first, and ignore files without it. {@link SnapshotUploader} coalesces concurrent uploads;
 * callers must not delete a snapshot that may still be uploading.
 */
public final class SnapshotArchive {

  private static final Logger LOG = LoggerFactory.getLogger(SnapshotArchive.class);
  private static final int LIST_PAGE_SIZE = 1_000;
  private static final int MAX_HINT_BYTES = 256;

  /**
   * Orders manifests like {@link io.camunda.zeebe.snapshots.SnapshotId#compareTo}: by index, then
   * numeric processed position, then numeric (minimum) exported position, then term. Snapshot IDs
   * do not sort numerically as strings ({@code 1000-1-500-99-0} is lexicographically greater than
   * {@code 1000-1-500-100-0}), so they only break the final tie.
   *
   * <p>Equal-progress snapshots, e.g. a forced snapshot that differs only in its checksum suffix,
   * are ordered by maximum exported position and last follow-up event position, which only grow as
   * a partition makes progress. The upload time is deliberately ignored: an older snapshot whose
   * upload finishes after a newer one must not overtake it.
   */
  private static final Comparator<SnapshotManifest> MANIFEST_ORDER =
      Comparator.comparingLong(SnapshotManifest::index)
          .thenComparingLong(SnapshotManifest::processedPosition)
          .thenComparingLong(SnapshotManifest::minExportedPosition)
          .thenComparingLong(SnapshotManifest::term)
          .thenComparingLong(SnapshotManifest::maxExportedPosition)
          .thenComparingLong(SnapshotManifest::lastFollowupEventPosition)
          .thenComparing(SnapshotManifest::snapshotId);

  private static final Comparator<ArchivedSnapshot> NEWEST_FIRST =
      Comparator.comparing(ArchivedSnapshot::manifest, MANIFEST_ORDER).reversed();

  private final ObjectStore objectStore;
  private final InstantSource clock;

  public SnapshotArchive(final ObjectStore objectStore) {
    this(objectStore, InstantSource.system());
  }

  public SnapshotArchive(final ObjectStore objectStore, final InstantSource clock) {
    this.objectStore = Objects.requireNonNull(objectStore, "objectStore");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Uploads {@code snapshot} to the archive if its manifest is not already present, and waits until
   * every object of the archived snapshot is replicated.
   *
   * <p>Callers must hold a reservation on {@code snapshot} for the duration of this call so local
   * compaction cannot delete files while they are being streamed to the object store.
   */
  public UploadResult uploadIfAbsent(
      final LogId logId, final PersistedSnapshot snapshot, final Optional<UUID> historyId) {
    final var result =
        getManifest(logId, snapshot.getId())
            .map(manifest -> new UploadResult(manifest, 0L))
            .orElseGet(() -> upload(logId, snapshot, historyId));
    // A previous uploader may have stopped after writing the manifest but before replication.
    objectStore.awaitReplication(objectKeys(logId, result.manifest()));
    // Repair a missed hint on retry, but never promote an existing snapshot from another history.
    if (result.manifest().historyId().equals(historyId)) {
      updateHint(logId, result.manifest());
    }
    return result;
  }

  // A sibling of snapshots/, never a snapshot directory or a replication dependency.
  private static String hintKey(final LogId logId) {
    final String prefix = logId.snapshotsPrefix();
    return prefix.substring(0, prefix.length() - 1) + ".latest";
  }

  private void updateHint(final LogId logId, final SnapshotManifest manifest) {
    try {
      if (readHint(logId)
          .filter(current -> current.historyId().equals(manifest.historyId()))
          .filter(current -> MANIFEST_ORDER.compare(current, manifest) >= 0)
          .isPresent()) {
        return;
      }
      objectStore.put(hintKey(logId), manifest.snapshotId().getBytes(StandardCharsets.UTF_8));
    } catch (final RuntimeException e) {
      LOG.debug("Cannot update snapshot hint for {}", logId, e);
    }
  }

  /**
   * Reads a recent snapshot's own commit marker in two GETs. Racing writers can leave an older ID
   * here; callers must check eligibility and coverage. Use {@link #newestComplete} when the exact
   * newest snapshot matters.
   */
  public Optional<SnapshotManifest> hintedSnapshot(final LogId logId) {
    try {
      return readHint(logId);
    } catch (final RuntimeException e) {
      LOG.debug("Cannot read snapshot hint for {}", logId, e);
      return Optional.empty();
    }
  }

  private Optional<SnapshotManifest> readHint(final LogId logId) {
    return objectStore
        .getRange(hintKey(logId), 0, MAX_HINT_BYTES + 1)
        .filter(bytes -> bytes.length <= MAX_HINT_BYTES)
        .map(bytes -> new String(bytes, StandardCharsets.UTF_8))
        .flatMap(id -> getManifest(logId, id).filter(manifest -> id.equals(manifest.snapshotId())));
  }

  private UploadResult upload(
      final LogId logId, final PersistedSnapshot snapshot, final Optional<UUID> historyId) {
    final String snapshotId = snapshot.getId();
    final String prefix = logId.snapshotPrefix(snapshotId);
    final List<Map.Entry<String, Path>> sortedFiles =
        snapshot.files().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
    final List<FileEntry> fileEntries = new ArrayList<>(sortedFiles.size());
    long uploadedBytes = 0L;
    for (final var entry : sortedFiles) {
      final String fileName = validateFileName(entry.getKey());
      final Path filePath = entry.getValue();
      final long size = fileSize(filePath);
      objectStore.putFile(prefix + fileName, filePath);
      fileEntries.add(new FileEntry(fileName, size));
      uploadedBytes += size;
    }

    final var metadata = snapshot.getMetadata();
    final SnapshotManifest manifest =
        new SnapshotManifest(
            snapshotId,
            snapshot.getIndex(),
            snapshot.getTerm(),
            metadata.processedPosition(),
            metadata.minExportedPosition(),
            metadata.maxExportedPosition(),
            metadata.lastFollowupEventPosition(),
            historyId,
            clock.instant(),
            fileEntries);
    final byte[] manifestBytes = manifest.toJson();
    objectStore.put(logId.snapshotManifestKey(snapshotId), manifestBytes);
    return new UploadResult(manifest, uploadedBytes + manifestBytes.length);
  }

  /** Reads the {@link SnapshotManifest} for {@code snapshotId}, if completely uploaded. */
  public Optional<SnapshotManifest> getManifest(final LogId logId, final String snapshotId) {
    final String manifestKey = logId.snapshotManifestKey(snapshotId);
    return readManifestBytes(manifestKey)
        .map(bytes -> parseManifest(manifestKey, snapshotId, bytes));
  }

  private Optional<byte[]> readManifestBytes(final String key) {
    return objectStore.getRange(key, 0, ManifestCodec.MAX_JSON_BYTES + 1);
  }

  /**
   * Lists complete archived snapshots for {@code logId} (those with a valid manifest), ordered
   * newest first by {@code (index, processedPosition, minExportedPosition, term,
   * maxExportedPosition, lastFollowupEventPosition, snapshotId)}.
   */
  public List<ArchivedSnapshot> listComplete(final LogId logId) {
    Objects.requireNonNull(logId, "logId");
    final List<ArchivedSnapshot> results = new ArrayList<>();
    forEachComplete(logId, results::add);
    results.sort(NEWEST_FIRST);
    return List.copyOf(results);
  }

  /**
   * Returns the newest complete archived snapshot for {@code logId} whose manifest is {@code
   * eligible}, in the order of {@link #listComplete}, holding only that one manifest in memory.
   */
  public Optional<SnapshotManifest> newestComplete(
      final LogId logId, final Predicate<SnapshotManifest> eligible) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(eligible, "eligible");
    final AtomicReference<@Nullable SnapshotManifest> newest = new AtomicReference<>();
    forEachComplete(
        logId,
        snapshot -> {
          final var manifest = snapshot.manifest();
          final var current = newest.get();
          if ((current == null || MANIFEST_ORDER.compare(manifest, current) > 0)
              && eligible.test(manifest)) {
            newest.set(manifest);
          }
        });
    return Optional.ofNullable(newest.get());
  }

  /** Passes every complete archived snapshot for {@code logId} to {@code action}, page by page. */
  private void forEachComplete(final LogId logId, final Consumer<ArchivedSnapshot> action) {
    final String prefix = logId.snapshotManifestsPrefix();
    String startAfter = null;
    while (true) {
      final List<StoredObject> page = objectStore.list(prefix, startAfter, LIST_PAGE_SIZE);
      for (final StoredObject object : page) {
        final String key = object.key();
        final var id = logId.tryParseSnapshotManifestKey(key);
        if (id.isEmpty()) {
          continue;
        }
        final var bytes = readManifestBytes(key);
        if (bytes.isEmpty()) {
          // Deleted between listing and reading.
          continue;
        }
        final SnapshotManifest manifest;
        try {
          manifest = parseManifest(key, id.get(), bytes.get());
        } catch (final UncheckedIOException e) {
          LOG.warn("Skipping invalid snapshot manifest at {}", key);
          continue;
        }
        action.accept(new ArchivedSnapshot(manifest, object.lastModified()));
      }
      if (page.size() < LIST_PAGE_SIZE) {
        break;
      }
      startAfter = page.getLast().key();
    }
  }

  /**
   * Downloads every file listed in {@code snapshotId}'s {@link SnapshotManifest} into {@code
   * targetDir}, verifying that each file exists and matches its recorded byte size.
   */
  public DownloadedSnapshot download(
      final LogId logId, final String snapshotId, final Path targetDir) {
    final SnapshotManifest manifest =
        getManifest(logId, snapshotId)
            .orElseThrow(
                () ->
                    new UncheckedIOException(
                        new NoSuchFileException(
                            "Snapshot manifest not found: "
                                + logId.snapshotManifestKey(snapshotId))));
    try {
      Files.createDirectories(targetDir);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to create snapshot target directory: " + targetDir, e);
    }

    final String prefix = logId.snapshotPrefix(snapshotId);
    final Map<String, Path> downloadedFiles = new LinkedHashMap<>();
    for (final FileEntry entry : manifest.files()) {
      final String fileName = validateFileName(entry.name());
      final String objectKey = prefix + fileName;
      final Path targetFile = targetDir.resolve(fileName);
      if (!objectStore.getToFile(objectKey, targetFile)) {
        throw new UncheckedIOException(
            new NoSuchFileException("Snapshot file missing in object store: " + objectKey));
      }
      final long actualSize = fileSize(targetFile);
      if (actualSize != entry.size()) {
        throw new UncheckedIOException(
            new IOException(
                "Snapshot file size mismatch for %s: expected %d bytes, got %d"
                    .formatted(objectKey, entry.size(), actualSize)));
      }
      downloadedFiles.put(fileName, targetFile);
    }
    return new DownloadedSnapshot(manifest, downloadedFiles);
  }

  /**
   * Deletes an archived snapshot, removing its manifest first so concurrent readers stop observing
   * the snapshot before its data files are removed.
   */
  public void delete(final LogId logId, final String snapshotId) {
    objectStore.delete(logId.snapshotManifestKey(snapshotId));
    objectStore.deletePrefix(logId.snapshotPrefix(snapshotId));
  }

  /**
   * Returns the keys of all data files and the manifest itself, suitable for {@link
   * ObjectStore#awaitReplication(java.util.Collection)}.
   */
  public static List<String> objectKeys(final LogId logId, final SnapshotManifest manifest) {
    final String prefix = logId.snapshotPrefix(manifest.snapshotId());
    final List<String> keys = new ArrayList<>(manifest.files().size() + 1);
    for (final FileEntry entry : manifest.files()) {
      keys.add(prefix + validateFileName(entry.name()));
    }
    keys.add(logId.snapshotManifestKey(manifest.snapshotId()));
    return List.copyOf(keys);
  }

  private static String validateFileName(final String name) {
    Objects.requireNonNull(name, "fileName");
    if (name.isEmpty()
        || ".".equals(name)
        || "..".equals(name)
        || name.indexOf('/') >= 0
        || name.indexOf('\\') >= 0) {
      throw new IllegalArgumentException("Invalid snapshot file name: '" + name + "'");
    }
    return name;
  }

  private static long fileSize(final Path path) {
    try {
      return Files.size(path);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to read file size for " + path, e);
    }
  }

  private static SnapshotManifest parseManifest(
      final String key, final String snapshotId, final byte[] bytes) {
    final SnapshotManifest manifest;
    try {
      manifest = SnapshotManifest.fromJson(bytes);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to parse snapshot manifest at " + key, e);
    }
    if (!snapshotId.equals(manifest.snapshotId())) {
      throw new UncheckedIOException(
          new IOException("Snapshot ID " + manifest.snapshotId() + " does not match key " + key));
    }
    return manifest;
  }

  /** Uploaded bytes include the manifest and are zero only for an existing snapshot. */
  public record UploadResult(SnapshotManifest manifest, long uploadedBytes) {}

  /** Complete snapshot discovered in the archive together with its manifest object's timestamp. */
  public record ArchivedSnapshot(SnapshotManifest manifest, Instant lastModified) {}

  /** Snapshot downloaded into a local directory, ready for snapshot store restoration. */
  public record DownloadedSnapshot(SnapshotManifest manifest, Map<String, Path> files) {

    public DownloadedSnapshot {
      files = Map.copyOf(files);
    }
  }
}

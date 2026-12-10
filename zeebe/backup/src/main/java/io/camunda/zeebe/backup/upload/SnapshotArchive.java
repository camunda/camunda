/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest.FileEntry;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Deduplicated archive of broker snapshots stored under {@code
 * {cluster}/{tenant}/logs/{partition}/snapshots/{snapshotId}/} in an {@link ObjectStore}.
 *
 * <p>Commit/delete ordering invariants:
 *
 * <ul>
 *   <li><strong>Write last:</strong> {@code manifest.json} is uploaded only after every snapshot
 *       file has been written via {@link ObjectStore#putFile(String, Path)}. Readers ignore
 *       directories without {@code manifest.json}.
 *   <li><strong>Delete first:</strong> {@code manifest.json} is deleted before the remaining
 *       snapshot files under the prefix, so partial deletions are immediately invisible to restore
 *       and listing.
 *   <li><strong>Idempotent deduplication:</strong> if {@code manifest.json} already exists for
 *       {@code snapshotId}, {@link #uploadIfAbsent} skips re-uploading files and returns the
 *       existing manifest.
 * </ul>
 */
public final class SnapshotArchive {

  private static final String MANIFEST_SUFFIX = "/manifest.json";
  private static final String MANIFEST_FILE_NAME = "manifest.json";
  private static final int LIST_PAGE_SIZE = 1_000;

  /**
   * Orders manifests like {@link io.camunda.zeebe.snapshots.SnapshotId#compareTo}: by index, then
   * numeric processed position, then numeric (minimum) exported position, then term. Snapshot IDs
   * do not sort numerically as strings ({@code 1000-1-500-99-0} is lexicographically greater than
   * {@code 1000-1-500-100-0}), so they only break the final tie.
   *
   * <p>Snapshots that tie on all of these are equal-progress snapshots, e.g. a forced snapshot that
   * differs only in its checksum suffix. The maximum exported position and the last follow-up event
   * position only grow as a partition makes progress, so they order such snapshots by creation
   * where they differ. Snapshots that also tie on those restore to the same log position, and the
   * snapshot ID decides between them. The upload time is deliberately ignored: an older snapshot
   * whose upload finishes after a newer one must not overtake it.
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

  /**
   * Registry of coordinators by coordination key. The map holds keys weakly, and a {@link
   * CoordinatorRegistration} only references its key weakly, so an entry is reclaimed once no
   * archive uses it. Every archive holds the registered key instance strongly, so an equal key can
   * never be collected and replaced by a second coordinator while an archive still uses the first.
   */
  private static final Map<Object, CoordinatorRegistration> COORDINATORS = new WeakHashMap<>();

  private final ObjectStore objectStore;
  private final InstantSource clock;
  private final SharedCoordinator coordination;

  public SnapshotArchive(final ObjectStore objectStore) {
    this(objectStore, InstantSource.system());
  }

  /**
   * Coordinates uploads and deletes with every other archive on the same underlying object store,
   * looking through {@link ForwardingObjectStore} decorators.
   */
  public SnapshotArchive(final ObjectStore objectStore, final InstantSource clock) {
    this(objectStore, clock, unwrap(objectStore));
  }

  /**
   * Coordinates uploads and deletes with every other archive created with the same {@code
   * coordinationKey}, e.g. the backup store behind several lazily opened {@link ObjectStore} views,
   * so archives can share coordination without opening their store.
   */
  public SnapshotArchive(
      final ObjectStore objectStore, final InstantSource clock, final Object coordinationKey) {
    this.objectStore = Objects.requireNonNull(objectStore, "objectStore");
    this.clock = Objects.requireNonNull(clock, "clock");
    coordination = coordinatorFor(Objects.requireNonNull(coordinationKey, "coordinationKey"));
  }

  static int compareManifests(final SnapshotManifest a, final SnapshotManifest b) {
    return MANIFEST_ORDER.compare(a, b);
  }

  private static ObjectStore unwrap(final ObjectStore store) {
    ObjectStore root = store;
    while (root instanceof final ForwardingObjectStore forwarding) {
      root = forwarding.delegate();
    }
    return root;
  }

  private static SharedCoordinator coordinatorFor(final Object coordinationKey) {
    synchronized (COORDINATORS) {
      final CoordinatorRegistration existing = COORDINATORS.get(coordinationKey);
      if (existing != null) {
        final Object registeredKey = existing.registeredKey().get();
        if (registeredKey != null) {
          return new SharedCoordinator(registeredKey, existing.coordinator());
        }
      }
      // Absent, or its key was collected after the lookup: register this key instance instead
      final var coordinator = new OperationCoordinator();
      COORDINATORS.put(
          coordinationKey,
          new CoordinatorRegistration(new WeakReference<>(coordinationKey), coordinator));
      return new SharedCoordinator(coordinationKey, coordinator);
    }
  }

  /**
   * Uploads {@code snapshot} to the archive if {@code manifest.json} is not already present.
   *
   * <p>Callers must hold a reservation on {@code snapshot} for the duration of this call so local
   * compaction cannot delete files while they are being streamed to the object store.
   */
  public UploadResult uploadIfAbsent(
      final LogId logId, final PersistedSnapshot snapshot, final Optional<UUID> historyId) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(historyId, "historyId");

    final String snapshotId = snapshot.getId();
    final String manifestKey = logId.snapshotManifestKey(snapshotId);
    return coordination
        .coordinator()
        .upload(
            manifestKey, () -> uploadIfAbsentCoordinated(logId, snapshot, historyId, manifestKey));
  }

  private UploadResult uploadIfAbsentCoordinated(
      final LogId logId,
      final PersistedSnapshot snapshot,
      final Optional<UUID> historyId,
      final String manifestKey) {
    final String snapshotId = snapshot.getId();
    final Optional<byte[]> existing = objectStore.get(manifestKey);
    if (existing.isPresent()) {
      final SnapshotManifest manifest = parseManifest(manifestKey, existing.get());
      return new UploadResult(manifest, objectKeys(logId, manifest), 0L, true);
    }

    final String prefix = logId.snapshotPrefix(snapshotId);
    final List<Map.Entry<String, Path>> sortedFiles =
        snapshot.files().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();

    final List<FileEntry> fileEntries = new ArrayList<>(sortedFiles.size());
    final List<String> uploadedKeys = new ArrayList<>(sortedFiles.size() + 1);
    long totalUploadedBytes = 0L;

    for (final var entry : sortedFiles) {
      final String fileName = validateFileName(entry.getKey());
      final Path filePath = entry.getValue();
      final long size = fileSize(filePath);
      final String objectKey = prefix + fileName;
      objectStore.putFile(objectKey, filePath);
      fileEntries.add(new FileEntry(fileName, size));
      uploadedKeys.add(objectKey);
      totalUploadedBytes += size;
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
            List.copyOf(fileEntries));

    final byte[] manifestBytes = manifest.toJson();
    objectStore.put(manifestKey, manifestBytes);
    uploadedKeys.add(manifestKey);
    totalUploadedBytes += manifestBytes.length;

    return new UploadResult(manifest, List.copyOf(uploadedKeys), totalUploadedBytes, false);
  }

  /** Reads the {@link SnapshotManifest} for {@code snapshotId}, if completely uploaded. */
  public Optional<SnapshotManifest> getManifest(final LogId logId, final String snapshotId) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(snapshotId, "snapshotId");
    final String manifestKey = logId.snapshotManifestKey(snapshotId);
    return objectStore.get(manifestKey).map(bytes -> parseManifest(manifestKey, bytes));
  }

  /**
   * Lists all complete archived snapshots for {@code logId} (those with a valid {@code
   * manifest.json}), ordered newest first by {@code (index, processedPosition, minExportedPosition,
   * term, maxExportedPosition, lastFollowupEventPosition, snapshotId)}.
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
          if (eligible.test(manifest)
              && (current == null || MANIFEST_ORDER.compare(manifest, current) > 0)) {
            newest.set(manifest);
          }
        });
    return Optional.ofNullable(newest.get());
  }

  /** Passes every complete archived snapshot for {@code logId} to {@code action}, page by page. */
  private void forEachComplete(final LogId logId, final Consumer<ArchivedSnapshot> action) {
    final String snapshotsPrefix = logId.snapshotsPrefix();
    String startAfter = null;

    while (true) {
      final List<StoredObject> page = objectStore.list(snapshotsPrefix, startAfter, LIST_PAGE_SIZE);
      if (page.isEmpty()) {
        break;
      }
      for (final StoredObject obj : page) {
        final String key = obj.key();
        if (isDirectSnapshotManifestKey(snapshotsPrefix, key)) {
          objectStore
              .get(key)
              .ifPresent(
                  bytes ->
                      action.accept(
                          new ArchivedSnapshot(parseManifest(key, bytes), obj.lastModified())));
        }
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
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(snapshotId, "snapshotId");
    Objects.requireNonNull(targetDir, "targetDir");

    final String manifestKey = logId.snapshotManifestKey(snapshotId);
    final SnapshotManifest manifest =
        getManifest(logId, snapshotId)
            .orElseThrow(
                () ->
                    new UncheckedIOException(
                        new NoSuchFileException("Snapshot manifest not found: " + manifestKey)));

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
      final boolean found = objectStore.getToFile(objectKey, targetFile);
      if (!found) {
        throw new UncheckedIOException(
            new NoSuchFileException("Snapshot file missing in object store: " + objectKey));
      }
      final long actualSize = fileSize(targetFile);
      if (actualSize != entry.size()) {
        throw new UncheckedIOException(
            new IOException(
                "Snapshot file size mismatch for "
                    + objectKey
                    + ": expected "
                    + entry.size()
                    + " bytes, got "
                    + actualSize));
      }
      downloadedFiles.put(fileName, targetFile);
    }

    return new DownloadedSnapshot(manifest, Map.copyOf(downloadedFiles));
  }

  /**
   * Deletes an archived snapshot, removing {@code manifest.json} first so concurrent readers stop
   * observing the snapshot before its data files are removed.
   */
  public void delete(final LogId logId, final String snapshotId) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(snapshotId, "snapshotId");
    final String manifestKey = logId.snapshotManifestKey(snapshotId);
    coordination
        .coordinator()
        .delete(
            manifestKey,
            () -> {
              objectStore.delete(manifestKey);
              objectStore.deletePrefix(logId.snapshotPrefix(snapshotId));
            });
  }

  /**
   * Returns all object keys belonging to {@code manifest} (every data file plus {@code
   * manifest.json}), suitable for {@link ObjectStore#awaitReplication(java.util.Collection)}.
   */
  public static List<String> objectKeys(final LogId logId, final SnapshotManifest manifest) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(manifest, "manifest");
    final String prefix = logId.snapshotPrefix(manifest.snapshotId());
    final List<String> keys = new ArrayList<>(manifest.files().size() + 1);
    for (final FileEntry entry : manifest.files()) {
      keys.add(prefix + validateFileName(entry.name()));
    }
    keys.add(logId.snapshotManifestKey(manifest.snapshotId()));
    return List.copyOf(keys);
  }

  private static boolean isDirectSnapshotManifestKey(
      final String snapshotsPrefix, final String key) {
    if (!key.startsWith(snapshotsPrefix) || !key.endsWith(MANIFEST_SUFFIX)) {
      return false;
    }
    final int idStart = snapshotsPrefix.length();
    final int idEnd = key.length() - MANIFEST_SUFFIX.length();
    if (idEnd <= idStart) {
      return false;
    }
    return key.indexOf('/', idStart) == idEnd;
  }

  private static String validateFileName(final String name) {
    Objects.requireNonNull(name, "fileName");
    if (name.isEmpty()
        || ".".equals(name)
        || "..".equals(name)
        || MANIFEST_FILE_NAME.equals(name)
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

  private static SnapshotManifest parseManifest(final String key, final byte[] bytes) {
    try {
      return SnapshotManifest.fromJson(bytes);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to parse snapshot manifest at " + key, e);
    }
  }

  /** Result of {@link #uploadIfAbsent(LogId, PersistedSnapshot, Optional)}. */
  public record UploadResult(
      SnapshotManifest manifest,
      List<String> objectKeys,
      long uploadedBytes,
      boolean alreadyPresent) {

    public UploadResult {
      Objects.requireNonNull(manifest, "manifest");
      objectKeys = List.copyOf(Objects.requireNonNull(objectKeys, "objectKeys"));
    }
  }

  /** Complete snapshot discovered in the archive together with its manifest object's timestamp. */
  public record ArchivedSnapshot(SnapshotManifest manifest, Instant lastModified) {

    public ArchivedSnapshot {
      Objects.requireNonNull(manifest, "manifest");
      Objects.requireNonNull(lastModified, "lastModified");
    }
  }

  /** Snapshot downloaded into a local directory, ready for snapshot store restoration. */
  public record DownloadedSnapshot(SnapshotManifest manifest, Map<String, Path> files) {

    public DownloadedSnapshot {
      Objects.requireNonNull(manifest, "manifest");
      files = Map.copyOf(Objects.requireNonNull(files, "files"));
    }
  }

  /** Registry value; must not reference its key strongly, or the weak registry never shrinks. */
  private record CoordinatorRegistration(
      WeakReference<Object> registeredKey, OperationCoordinator coordinator) {}

  /**
   * An archive's coordinator together with the registered key instance it was found under, which
   * keeps that registry entry alive for as long as the archive is reachable.
   */
  private record SharedCoordinator(Object registeredKey, OperationCoordinator coordinator) {}

  /**
   * Coordinates per-snapshot uploads and deletions across {@link SnapshotArchive} instances sharing
   * the same {@link ObjectStore}. Concurrent uploads of the same snapshot share one in-flight
   * transfer; overlapping uploads and deletions are strictly serialized so {@code deletePrefix()}
   * can never remove files belonging to a concurrent upload.
   */
  private static final class OperationCoordinator {

    private final Map<String, InFlightOp> inFlight = new HashMap<>();

    UploadResult upload(final String manifestKey, final Supplier<UploadResult> uploader) {
      while (true) {
        final InFlightOp existing;
        final InFlightOp.Upload own;
        synchronized (inFlight) {
          existing = inFlight.get(manifestKey);
          if (existing == null) {
            own = new InFlightOp.Upload(new CompletableFuture<>());
            inFlight.put(manifestKey, own);
          } else {
            own = null;
          }
        }

        if (own != null) {
          try {
            final UploadResult result = uploader.get();
            own.future().complete(result);
            return result;
          } catch (final Throwable t) {
            own.future().completeExceptionally(t);
            throw t;
          } finally {
            synchronized (inFlight) {
              inFlight.remove(manifestKey, own);
            }
          }
        }

        switch (Objects.requireNonNull(existing)) {
          case final InFlightOp.Upload activeUpload -> {
            try {
              final UploadResult shared = activeUpload.future().get();
              return new UploadResult(shared.manifest(), shared.objectKeys(), 0L, true);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new UncheckedIOException(
                  new InterruptedIOException(
                      "Interrupted while awaiting in-flight upload of " + manifestKey));
            } catch (final ExecutionException e) {
              final Throwable cause = e.getCause();
              // If the leader upload was aborted via interruption (e.g. background uploader
              // closing)
              // while this caller is still active, retry by running the upload ourselves.
              if (isInterruptedFailure(cause) && !Thread.currentThread().isInterrupted()) {
                continue;
              }
              rethrowUnchecked(cause);
            }
          }
          case final InFlightOp.Delete activeDelete ->
              awaitCompletion(activeDelete.future(), manifestKey);
        }
      }
    }

    void delete(final String manifestKey, final Runnable deleter) {
      while (true) {
        final InFlightOp existing;
        final InFlightOp.Delete own;
        synchronized (inFlight) {
          existing = inFlight.get(manifestKey);
          if (existing == null) {
            own = new InFlightOp.Delete(new CompletableFuture<>());
            inFlight.put(manifestKey, own);
          } else {
            own = null;
          }
        }

        if (own != null) {
          try {
            deleter.run();
            own.future().complete(null);
            return;
          } catch (final Throwable t) {
            own.future().completeExceptionally(t);
            throw t;
          } finally {
            synchronized (inFlight) {
              inFlight.remove(manifestKey, own);
            }
          }
        }

        final CompletableFuture<?> barrier =
            switch (Objects.requireNonNull(existing)) {
              case final InFlightOp.Upload u -> u.future();
              case final InFlightOp.Delete d -> d.future();
            };
        awaitCompletion(barrier, manifestKey);
      }
    }

    private static void awaitCompletion(
        final CompletableFuture<?> future, final String manifestKey) {
      try {
        future.get();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            new InterruptedIOException(
                "Interrupted while awaiting active snapshot operation for " + manifestKey));
      } catch (final ExecutionException ignored) {
        // The prior operation failed and removed itself; loop to acquire the slot cleanly.
      }
    }

    private static boolean isInterruptedFailure(final @Nullable Throwable t) {
      for (Throwable cur = t; cur != null; cur = cur.getCause()) {
        if (cur instanceof InterruptedException || cur instanceof InterruptedIOException) {
          return true;
        }
      }
      return false;
    }

    private static void rethrowUnchecked(final @Nullable Throwable cause) {
      if (cause instanceof final RuntimeException re) {
        throw re;
      }
      if (cause instanceof final Error err) {
        throw err;
      }
      if (cause instanceof final IOException ioe) {
        throw new UncheckedIOException(ioe);
      }
      throw new IllegalStateException("Snapshot upload failed", cause);
    }

    private sealed interface InFlightOp {
      record Upload(CompletableFuture<UploadResult> future) implements InFlightOp {}

      record Delete(CompletableFuture<Void> future) implements InFlightOp {}
    }
  }
}

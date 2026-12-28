/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotArchive.ArchivedSnapshot;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId.SnapshotParseResult.Parsed;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStoreImpl;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Inventory the commit markers first so their data can never be mistaken for abandoned uploads. */
final class SnapshotInventory {
  private final SnapshotArchive archive;
  private final LogId logId;
  private final Instant cutoff;
  private final String dataPrefix;
  private final Map<String, ArchivedSnapshot> complete = new HashMap<>();
  private final Map<String, List<String>> unlisted = new HashMap<>();
  // A snapshot's keys are contiguous, even when they span listing pages.
  private @Nullable String excludedId;

  SnapshotInventory(final ObjectStore store, final LogId logId, final Instant cutoff) {
    archive = new SnapshotArchive(store);
    this.logId = logId;
    this.cutoff = cutoff;
    dataPrefix = logId.snapshotDataPrefix();
  }

  boolean loadManifest(final StoredObject object) {
    final var key = object.key();
    final var id = logId.tryParseSnapshotManifestKey(key).orElse("");
    final var parsed = parseId(id);
    if (parsed == null) {
      return true;
    }
    // Unlike listComplete, retention must not skip a damaged or vanishing commit marker.
    final var manifest =
        archive
            .getManifest(logId, id)
            .orElseThrow(() -> new IllegalStateException("Snapshot manifest disappeared: " + key));
    if (manifest.index() != parsed.getIndex() || manifest.term() != parsed.getTerm()) {
      throw new IllegalStateException("Snapshot manifest does not match " + key);
    }
    ObjectStore.validateKeys(SnapshotArchive.objectKeys(logId, manifest));
    complete.put(id, new ArchivedSnapshot(manifest, object.lastModified()));
    return true;
  }

  Collection<ArchivedSnapshot> complete() {
    return complete.values();
  }

  List<ArchivedSnapshot> newestFirst() {
    return complete.values().stream().sorted(SnapshotArchive.NEWEST_FIRST).toList();
  }

  @Nullable ArchivedSnapshot get(final String id) {
    return complete.get(id);
  }

  // Keep even IDs with no deletable files: a publication invalidates the whole retention plan.
  Map<String, List<String>> unlisted() {
    return unlisted;
  }

  boolean collectData(final StoredObject object) {
    final String key = object.key();
    final int slash = key.indexOf('/', dataPrefix.length());
    if (slash < 0) {
      return true;
    }
    final var id = key.substring(dataPrefix.length(), slash);
    if (id.equals(excludedId) || complete.containsKey(id)) {
      return true;
    }
    if (!unlisted.containsKey(id) && parseId(id) == null) {
      excludedId = id;
      return true;
    }
    final var files = unlisted.computeIfAbsent(id, ignored -> new ArrayList<>());
    if (object.lastModified().isAfter(cutoff)) {
      excludedId = id;
      files.clear();
    } else if (snapshotFile(id, key.substring(slash + 1))) {
      files.add(key);
    }
    return true;
  }

  static @Nullable FileBasedSnapshotId parseId(final String id) {
    if (!(FileBasedSnapshotId.ofFileName(id) instanceof final Parsed parsed)
        || !parsed.snapshotId().getSnapshotIdAsString().equals(id)) {
      return null;
    }
    if (id.chars().filter(c -> c == '-').count() == 5
        && !validChecksum(id.substring(id.lastIndexOf('-') + 1))) {
      return null;
    }
    return parsed.snapshotId();
  }

  // FileBasedSnapshotId renders local filenames in the JVM locale. Replicas must agree on ASCII.
  static @Nullable FileBasedSnapshotId parseCatalogId(final String id) {
    if (!(FileBasedSnapshotId.ofFileName(id) instanceof final Parsed parsed)) {
      return null;
    }
    final var snapshot = parsed.snapshotId();
    final var base =
        snapshot.getIndex()
            + "-"
            + snapshot.getTerm()
            + "-"
            + snapshot.getProcessedPosition()
            + "-"
            + snapshot.getExportedPosition()
            + "-"
            + snapshot.getBrokerId();
    return id.equals(base)
            || (id.startsWith(base + "-") && validChecksum(id.substring(base.length() + 1)))
        ? snapshot
        : null;
  }

  // The optional checksum is an unpadded hexadecimal CRC32C; the parser accepts arbitrary text.
  private static boolean validChecksum(final String checksum) {
    return !checksum.isEmpty()
        && checksum.length() <= 8
        && (checksum.length() == 1 || !checksum.startsWith("0"))
        && checksum.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
  }

  // Without a manifest only known Zeebe and RocksDB checkpoint files belong to us.
  private static boolean snapshotFile(final String id, final String name) {
    if (name.equals(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME)
        || (id + FileBasedSnapshotStoreImpl.CHECKSUM_SUFFIX).equals(name)
        || "CURRENT".equals(name)
        || "IDENTITY".equals(name)) {
      return true;
    }
    if (name.startsWith("MANIFEST-") || name.startsWith("OPTIONS-")) {
      return digits(name.substring(name.indexOf('-') + 1));
    }
    return (name.endsWith(".sst") || name.endsWith(".log") || name.endsWith(".blob"))
        && digits(name.substring(0, name.lastIndexOf('.')));
  }

  private static boolean digits(final String text) {
    return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
  }
}

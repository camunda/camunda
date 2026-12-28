/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import static io.camunda.zeebe.backup.management.BackupMetadataSyncer.MAPPER;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.segment.LogId;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Test-only post-commit callbacks and cold readers. One small object per revision, not a format.
 */
public final class CatalogFixture {
  private static final int MAX_BYTES = 64 * 1024;
  private final ObjectStore store;
  private final LogId logId;
  private final UUID history;
  private final InMemoryCatalog partition;
  private final String prefix;

  public CatalogFixture(final ObjectStore store, final LogId logId, final UUID history) {
    this.store = store;
    this.logId = logId;
    this.history = history;
    partition = new InMemoryCatalog(logId, history);
    prefix = "test-catalog/" + logId.historyManifestKey(history) + "/";
  }

  public Runnable confirm(final long position, final PreparedBackup proposal) {
    partition.confirm(position, proposal);
    return publication(partition.projection());
  }

  public Runnable delete(final long position, final long id) {
    partition.delete(position, id);
    return publication(partition.projection());
  }

  private Runnable publication(final Projection captured) {
    return () -> {
      try {
        final var bytes = MAPPER.writeValueAsBytes(captured);
        if (bytes.length > MAX_BYTES) {
          throw new IllegalStateException("Oversized test catalog");
        }
        final var key = key(captured.revision());
        store.put(key, bytes);
        store.awaitReplication(List.of(key));
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    };
  }

  public RetentionSweep.Result sweep(final BackupStore backups) {
    return sweep(backups, () -> {});
  }

  public RetentionSweep.Result sweep(final BackupStore backups, final Runnable afterInventory) {
    final var sweep =
        new RetentionSweep(
            backups,
            Duration.ofDays(1),
            InstantSource.fixed(Instant.parse("2100-01-01T00:00:00Z")));
    final var plan = sweep.plan(latest());
    afterInventory.run();
    plan.batches().forEach(store::delete);
    return plan.result();
  }

  public List<Backup> backups() {
    final var files = new NamedFileSetImpl(Map.of());
    return latest().live().stream()
        .<Backup>map(e -> new BackupImpl(e.id(), e.descriptor(), files, files))
        .toList();
  }

  private String key(final long revision) {
    return prefix + String.format(Locale.ROOT, "%019d", Long.MAX_VALUE - revision);
  }

  private Projection latest() {
    final var roots = store.list(prefix, null, 1);
    if (roots.isEmpty()) {
      throw new IllegalStateException("No published catalog");
    }
    final var selected = roots.getFirst();
    final var key = selected.key();
    final var bytes =
        store
            .getRange(key, 0, MAX_BYTES + 1)
            .orElseThrow(() -> new IllegalStateException("Missing catalog"));
    if (bytes.length > MAX_BYTES || bytes.length != selected.size()) {
      throw new IllegalStateException("Invalid catalog length");
    }
    try {
      final var projection = MAPPER.readValue(bytes, Projection.class);
      if (projection == null
          || !logId.equals(projection.logId())
          || !history.equals(projection.history())
          || !key.equals(key(projection.revision()))) {
        throw new IllegalStateException("Invalid catalog identity");
      }
      // A root can be visible while its publisher is still waiting for replication.
      store.awaitReplication(List.of(key));
      return projection;
    } catch (final IOException e) {
      throw new IllegalStateException("Invalid catalog", e);
    }
  }
}

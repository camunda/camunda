/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.ImmutableChecksumsSFV;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link PersistedSnapshot} backed by real files, counting its reservations so tests can assert
 * that every reservation is released. Its ID is {@code index-term-processed-exported}.
 */
final class TestPersistedSnapshot implements PersistedSnapshot {

  private final SnapshotId snapshotId;
  private final Path path;
  private final Path checksumPath;
  private final SnapshotMetadata metadata;
  private final AtomicInteger reservations = new AtomicInteger();
  private volatile boolean deleted;

  private TestPersistedSnapshot(
      final SnapshotId snapshotId,
      final Path path,
      final Path checksumPath,
      final SnapshotMetadata metadata) {
    this.snapshotId = snapshotId;
    this.path = path;
    this.checksumPath = checksumPath;
    this.metadata = metadata;
  }

  /** Creates a snapshot at {@code index} with processed position {@code index}. */
  static TestPersistedSnapshot create(final Path root, final long index) {
    return create(root, index, 1L, Map.of("000001.sst", "sst-" + index, "CURRENT", "MANIFEST"));
  }

  static TestPersistedSnapshot create(
      final Path root, final long index, final long term, final Map<String, String> files) {
    final long exported = index - 5;
    final var id = new TestSnapshotId(index, term, index, exported);
    try {
      final Path dir = Files.createDirectories(root.resolve(id.getSnapshotIdAsString()));
      for (final var file : files.entrySet()) {
        Files.writeString(dir.resolve(file.getKey()), file.getValue());
      }
      final Path checksumPath = root.resolve(id.getSnapshotIdAsString() + ".checksum");
      Files.writeString(checksumPath, "checksum-" + index);
      return new TestPersistedSnapshot(
          id, dir, checksumPath, new TestMetadata(index, exported, exported + 1, index));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Makes later reservations fail as for a snapshot deleted after it was discovered. */
  void markDeleted() {
    deleted = true;
  }

  @Override
  public boolean isReserved() {
    return reservations.get() > 0;
  }

  @Override
  public ActorFuture<SnapshotReservation> reserve() {
    if (deleted) {
      return CompletableActorFuture.completedExceptionally(
          new SnapshotNotFoundException("Snapshot " + getId() + " is deleted"));
    }
    reservations.incrementAndGet();
    final var released = new AtomicInteger();
    return CompletableActorFuture.completed(
        () -> {
          if (released.getAndIncrement() == 0) {
            reservations.decrementAndGet();
          }
          return CompletableActorFuture.completed(null);
        });
  }

  @Override
  public int version() {
    return 1;
  }

  @Override
  public SnapshotId snapshotId() {
    return snapshotId;
  }

  @Override
  public long getIndex() {
    return snapshotId.getIndex();
  }

  @Override
  public long getTerm() {
    return snapshotId.getTerm();
  }

  @Override
  public SnapshotChunkReader newChunkReader() {
    throw new UnsupportedOperationException();
  }

  @Override
  public Path getPath() {
    return path;
  }

  @Override
  public Path getChecksumPath() {
    return checksumPath;
  }

  @Override
  public long getCompactionBound() {
    return getIndex();
  }

  @Override
  public String getId() {
    return snapshotId.getSnapshotIdAsString();
  }

  @Override
  public ImmutableChecksumsSFV getChecksums() {
    throw new UnsupportedOperationException();
  }

  @Override
  public SnapshotMetadata getMetadata() {
    return metadata;
  }

  @Override
  public long getTotalSizeInBytes() {
    return 0L;
  }

  @Override
  public String toString() {
    return "TestPersistedSnapshot{" + getId() + "}";
  }

  private record TestSnapshotId(long index, long term, long processed, long exported)
      implements SnapshotId {

    @Override
    public long getIndex() {
      return index;
    }

    @Override
    public long getTerm() {
      return term;
    }

    @Override
    public long getProcessedPosition() {
      return processed;
    }

    @Override
    public long getExportedPosition() {
      return exported;
    }

    @Override
    public String getSnapshotIdAsString() {
      return "%d-%d-%d-%d".formatted(index, term, processed, exported);
    }
  }

  private record TestMetadata(
      long processedPosition,
      long minExportedPosition,
      long maxExportedPosition,
      long lastFollowupEventPosition)
      implements SnapshotMetadata {

    @Override
    public int version() {
      return 1;
    }

    @Override
    public boolean isBootstrap() {
      return false;
    }

    @Override
    public long totalSizeBytes() {
      return 0L;
    }
  }
}

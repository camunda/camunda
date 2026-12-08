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
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Test {@link PersistedSnapshot} backed by real files in a temporary directory. Reservations are
 * counted so tests can assert that every reservation is released, and a caller-supplied reservation
 * future can delay or fail {@link #reserve()}.
 */
public final class TestPersistedSnapshot implements PersistedSnapshot {

  private final String id;
  private final long index;
  private final long term;
  private final Path path;
  private final Path checksumPath;
  private final SnapshotMetadata metadata;
  private final @Nullable CompletableActorFuture<SnapshotReservation> reservationFuture;
  private final AtomicInteger reserveCount = new AtomicInteger();
  private final AtomicInteger activeReservations = new AtomicInteger();

  private TestPersistedSnapshot(
      final String id,
      final long index,
      final long term,
      final Path path,
      final Path checksumPath,
      final SnapshotMetadata metadata,
      final @Nullable CompletableActorFuture<SnapshotReservation> reservationFuture) {
    this.id = id;
    this.index = index;
    this.term = term;
    this.path = path;
    this.checksumPath = checksumPath;
    this.metadata = metadata;
    this.reservationFuture = reservationFuture;
  }

  /**
   * Starts building a snapshot whose files are written below {@code root}. Defaults to a single
   * {@code 000001.sst} file, processed position {@code index}, and exported position {@code index -
   * 5}.
   */
  public static Builder builder(
      final Path root, final String id, final long index, final long term) {
    return new Builder(root, id, index, term);
  }

  /** Number of times {@link #reserve()} was called. */
  public int reserveCount() {
    return reserveCount.get();
  }

  /** Number of reservations handed out by {@link #reserve()} that were not released yet. */
  public int activeReservations() {
    return activeReservations.get();
  }

  @Override
  public int version() {
    return metadata.version();
  }

  @Override
  public SnapshotId snapshotId() {
    return new TestSnapshotId(
        id, index, term, metadata.processedPosition(), metadata.minExportedPosition());
  }

  @Override
  public long getIndex() {
    return index;
  }

  @Override
  public long getTerm() {
    return term;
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
    return index;
  }

  @Override
  public String getId() {
    return id;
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
  public ActorFuture<SnapshotReservation> reserve() {
    reserveCount.incrementAndGet();
    if (reservationFuture != null) {
      return reservationFuture;
    }
    activeReservations.incrementAndGet();
    return CompletableActorFuture.completed(
        () -> {
          activeReservations.decrementAndGet();
          return CompletableActorFuture.completed(null);
        });
  }

  @Override
  public boolean isReserved() {
    return activeReservations.get() > 0;
  }

  public static final class Builder {
    private final Path root;
    private final String id;
    private final long index;
    private final long term;
    private long processedPosition;
    private long minExportedPosition;
    private long maxExportedPosition;
    private Map<String, String> files;
    private String checksumContent;
    private @Nullable CompletableActorFuture<SnapshotReservation> reservationFuture;

    private Builder(final Path root, final String id, final long index, final long term) {
      this.root = root;
      this.id = id;
      this.index = index;
      this.term = term;
      processedPosition = index;
      minExportedPosition = index - 5;
      maxExportedPosition = index - 5;
      files = Map.of("000001.sst", "sst-" + id);
      checksumContent = "chk-" + id;
    }

    public Builder positions(
        final long processedPosition,
        final long minExportedPosition,
        final long maxExportedPosition) {
      this.processedPosition = processedPosition;
      this.minExportedPosition = minExportedPosition;
      this.maxExportedPosition = maxExportedPosition;
      return this;
    }

    /** Replaces the snapshot directory contents, keyed by file name. */
    public Builder files(final Map<String, String> files) {
      this.files = files;
      return this;
    }

    public Builder checksum(final String checksumContent) {
      this.checksumContent = checksumContent;
      return this;
    }

    /** Makes {@link #reserve()} return {@code future} instead of a counted, completed one. */
    public Builder reservationFuture(
        final @Nullable CompletableActorFuture<SnapshotReservation> future) {
      reservationFuture = future;
      return this;
    }

    public TestPersistedSnapshot build() throws IOException {
      final Path dir = Files.createDirectories(root.resolve("snap-" + id));
      for (final var file : files.entrySet()) {
        Files.writeString(dir.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8);
      }
      final Path checksumPath = root.resolve(id + ".checksum");
      Files.writeString(checksumPath, checksumContent, StandardCharsets.UTF_8);
      return new TestPersistedSnapshot(
          id,
          index,
          term,
          dir,
          checksumPath,
          new TestSnapshotMetadata(
              1, processedPosition, minExportedPosition, maxExportedPosition, processedPosition),
          reservationFuture);
    }
  }

  private record TestSnapshotId(
      String id, long index, long term, long processedPosition, long exportedPosition)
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
      return processedPosition;
    }

    @Override
    public long getExportedPosition() {
      return exportedPosition;
    }

    @Override
    public String getSnapshotIdAsString() {
      return id;
    }
  }

  private record TestSnapshotMetadata(
      int version,
      long processedPosition,
      long minExportedPosition,
      long maxExportedPosition,
      long lastFollowupEventPosition)
      implements SnapshotMetadata {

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

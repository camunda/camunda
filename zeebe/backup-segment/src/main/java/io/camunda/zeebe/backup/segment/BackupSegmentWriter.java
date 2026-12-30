/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import io.camunda.zeebe.log.format.RawLogRecord;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Streaming writer for one {@code .seg} v1 backup object: writes independent zstd frames of
 * consecutive journal entries cut strictly on entry boundaries, followed by the metadata block and
 * 79-byte footer.
 *
 * <p>Lifecycle transitions:
 *
 * <pre>
 *   Open ──(finish)──▶ Finished ──(close)──▶ Closed
 *     │                                        ▲
 *     ├──(I/O failure)──▶ Failed ───(close)────┤
 *     └──────────────(close)───────────────────┘
 * </pre>
 *
 * <p>Any I/O failure while writing or finalizing transitions the writer to {@code Failed} so a
 * subsequent {@link #finish()} can never emit a footer overstating coverage. {@link #close()}
 * releases native zstd resources without closing the caller's {@link OutputStream}.
 */
public final class BackupSegmentWriter implements AutoCloseable {

  public static final int DEFAULT_MAX_FRAME_BYTES = 4 * 1024 * 1024;

  /** Fixed 4-byte little-endian entry length prefix written before each {@code RecordData}. */
  public static final int ENTRY_HEADER_LENGTH = EntryCodec.ENTRY_HEADER_LENGTH;

  /**
   * Maximum configurable uncompressed target per zstd frame (512 MiB), guaranteeing that even with
   * a maximum-size 256 MiB entry and worst-case incompressible expansion, every frame fits inside a
   * single range-fetchable Java byte array.
   */
  public static final int MAX_FRAME_BYTES_LIMIT = 512 * 1024 * 1024;

  private final CountingOutputStream out;
  private final byte[] encodedIdentity;
  private final UUID historyId;
  private final Options options;
  private @Nullable RecordIndex recordIndex;
  private State state = new State.Open();

  private BackupSegmentWriter(
      final OutputStream out, final LogId logId, final UUID historyId, final Options options) {
    this.out = new CountingOutputStream(Objects.requireNonNull(out, "out"));
    encodedIdentity = MetadataCodec.encodeIdentity(Objects.requireNonNull(logId, "logId"));
    this.historyId = Objects.requireNonNull(historyId, "historyId");
    this.options = Objects.requireNonNull(options, "options");
  }

  public static BackupSegmentWriter open(
      final OutputStream out, final LogId logId, final UUID historyId) {
    return open(out, logId, historyId, Options.DEFAULT);
  }

  public static BackupSegmentWriter open(
      final OutputStream out, final LogId logId, final UUID historyId, final Options options) {
    return new BackupSegmentWriter(out, logId, historyId, options);
  }

  /**
   * Opens a writer with a fresh index built during the existing record validation pass. If an
   * append fails validation, the writer remains usable but omits the entire index.
   */
  public static BackupSegmentWriter open(
      final OutputStream out,
      final LogId logId,
      final UUID historyId,
      final Options options,
      final RecordIndex index) {
    final var writer = open(out, logId, historyId, options);
    writer.recordIndex = Objects.requireNonNull(index, "index");
    return writer;
  }

  /**
   * Appends the next consecutive journal entry, validating index contiguity and consecutive record
   * positions via {@code zeebe-log-format}, and cutting a new zstd frame once {@code maxFrameBytes}
   * uncompressed bytes have been written to the current frame.
   *
   * <p>The entry's bytes are written without copying them, so {@code entry} may be a view reused by
   * a cursor.
   *
   * @throws IllegalArgumentException if the entry breaks index contiguity or position ordering; the
   *     writer stays usable
   */
  public void append(final BackupSegmentEntryView entry) throws IOException {
    Objects.requireNonNull(entry, "entry");
    final var open = requireOpen();
    append(open, entry.index(), entry.data(), entry.serializedRecord());
  }

  /**
   * Appends the next consecutive journal entry given as its exact serialized SBE {@code RecordData}
   * message, such as a record read from a local journal, without copying it. Besides the checks of
   * {@link #append(BackupSegmentEntryView)}, verifies the record's v1 length bounds, {@code
   * RecordData} layout, and non-negative index.
   *
   * @throws IllegalArgumentException if the record or its ordering is invalid; the writer stays
   *     usable
   * @throws io.camunda.zeebe.log.format.MalformedLogEntryException if {@code serializedRecord} is
   *     not a valid {@code RecordData} message or Raft entry; the writer stays usable
   */
  public void append(final DirectBuffer serializedRecord) throws IOException {
    Objects.requireNonNull(serializedRecord, "serializedRecord");
    final var open = requireOpen();
    try {
      final var record = open.entryWriter.validate(serializedRecord);
      append(open, record.index(), record.data(), serializedRecord);
    } finally {
      open.entryWriter.reset();
    }
  }

  private void append(
      final State.Open open,
      final long index,
      final DirectBuffer data,
      final DirectBuffer serializedRecord)
      throws IOException {
    try {
      open.coverage.validate(index, data, recordIndex);
    } catch (final Throwable t) {
      // The index may already include a prefix of this rejected entry.
      recordIndex = null;
      throw t;
    } finally {
      open.coverage.reset();
    }

    try {
      if (open.activeFrame == null) {
        open.activeFrame = ActiveFrame.open(out, open.entryWriter);
      }
      open.activeFrame.write(serializedRecord, open.coverage.pendingFirstPosition());
      open.coverage.commit();
      if (open.activeFrame.hasReachedLimit(options.maxFrameBytes())) {
        final var frame = open.activeFrame;
        open.activeFrame = null;
        open.frames.add(frame.finish());
      }
    } catch (final Throwable t) {
      fail(open, t);
      throw t;
    }
  }

  /** Finishes the final frame, writes the metadata block and 79-byte footer, and flushes output. */
  public BackupSegmentFooter finish() throws IOException {
    final var open = requireOpen();
    if (open.coverage.isEmpty()) {
      throw new IllegalStateException("A segment requires at least one journal entry");
    }

    try {
      if (open.activeFrame != null) {
        final var frame = open.activeFrame;
        open.activeFrame = null;
        open.frames.add(frame.finish());
      }
      final long bodyLength = out.bytesWritten();
      final var indices = open.coverage.indices();
      final var metadataBytes =
          MetadataCodec.encode(encodedIdentity, open.frames, extraMetadata(indices));
      final var metadataCrc32c = (int) Crc32c.of(metadataBytes);
      final var footer =
          new BackupSegmentFooter(
              historyId,
              indices,
              open.coverage.positions(),
              open.coverage.latestRecordTimestamp(),
              bodyLength,
              metadataCrc32c,
              options.level(),
              BackupSegmentFooter.BODY_FORMAT_VERSION,
              BackupSegmentFooter.FORMAT_VERSION);
      out.write(metadataBytes);
      out.write(FooterCodec.encode(footer));
      out.flush();
      state = State.Finished.INSTANCE;
      return footer;
    } catch (final Throwable t) {
      fail(open, t);
      throw t;
    }
  }

  /**
   * Releases any active native zstd compressor without closing the caller's {@link OutputStream}.
   * Subsequent calls are no-ops.
   */
  @Override
  public void close() {
    switch (state) {
      case State.Open open -> {
        state = State.Closed.INSTANCE;
        if (open.activeFrame != null) {
          final var frame = open.activeFrame;
          open.activeFrame = null;
          frame.abort();
        }
      }
      case State.Finished ignored -> state = State.Closed.INSTANCE;
      case State.Failed ignored -> state = State.Closed.INSTANCE;
      case State.Closed ignored -> {}
    }
  }

  private Map<Integer, byte[]> extraMetadata(final IndexRange indices) {
    if (recordIndex == null) {
      return options.extraMetadata;
    }
    final var index = BackupSegmentMetadata.copyUnknownMetadata(recordIndex.finish(indices));
    if (options.extraMetadata.isEmpty()) {
      return index;
    }
    final var metadata = new TreeMap<>(options.extraMetadata);
    for (final var entry : index.entrySet()) {
      if (metadata.put(entry.getKey(), entry.getValue()) != null) {
        throw new IllegalArgumentException("Duplicate metadata key " + entry.getKey());
      }
    }
    return metadata;
  }

  private State.Open requireOpen() {
    return switch (state) {
      case State.Open open -> open;
      case State.Failed failed ->
          throw new IllegalStateException(
              "The segment writer failed previously and cannot be used", failed.cause());
      case State.Finished ignored ->
          throw new IllegalStateException("The segment writer is already finished");
      case State.Closed ignored ->
          throw new IllegalStateException("The segment writer is already closed");
    };
  }

  private void fail(final State.Open open, final Throwable cause) {
    state = new State.Failed(cause);
    if (open.activeFrame != null) {
      final var frame = open.activeFrame;
      open.activeFrame = null;
      frame.abort();
    }
  }

  /** Single-use collector of optional metadata for one segment. */
  public interface RecordIndex {
    /** The record and its buffers are borrowed only for this call. */
    void onRecord(long index, RawLogRecord record);

    /** Additional metadata, disjoint from the writer options, or empty if incomplete. */
    Map<Integer, byte[]> finish(IndexRange indices);
  }

  /** Immutable configuration for {@link BackupSegmentWriter}. */
  public static final class Options {

    public static final Options DEFAULT =
        new Options(BackupSegmentLevel.BROKER, DEFAULT_MAX_FRAME_BYTES, Map.of());

    private final BackupSegmentLevel level;
    private final int maxFrameBytes;
    private final Map<Integer, byte[]> extraMetadata;

    public Options(
        final BackupSegmentLevel level,
        final int maxFrameBytes,
        final Map<Integer, byte[]> extraMetadata) {
      this.level = Objects.requireNonNull(level, "level");
      if (maxFrameBytes <= 0 || maxFrameBytes > MAX_FRAME_BYTES_LIMIT) {
        throw new IllegalArgumentException(
            "maxFrameBytes must be in (0, %d], but got %d"
                .formatted(MAX_FRAME_BYTES_LIMIT, maxFrameBytes));
      }
      this.maxFrameBytes = maxFrameBytes;
      this.extraMetadata = BackupSegmentMetadata.copyUnknownMetadata(extraMetadata);
    }

    public BackupSegmentLevel level() {
      return level;
    }

    public int maxFrameBytes() {
      return maxFrameBytes;
    }

    /** Returns a defensive copy of extra metadata entries so internal arrays stay immutable. */
    public Map<Integer, byte[]> extraMetadata() {
      return BackupSegmentMetadata.deepCopyValidated(extraMetadata);
    }

    public Options withLevel(final BackupSegmentLevel level) {
      return new Options(level, maxFrameBytes, extraMetadata);
    }

    public Options withMaxFrameBytes(final int maxFrameBytes) {
      return new Options(level, maxFrameBytes, extraMetadata);
    }

    /**
     * Returns options writing {@code extraMetadata} into the metadata block next to the entries the
     * writer always writes. Keys {@value BackupSegmentMetadata#KEY_IDENTITY} ({@link LogId}) and
     * {@value BackupSegmentMetadata#KEY_FRAME_INDEX} (frame index) are reserved and rejected.
     */
    public Options withExtraMetadata(final Map<Integer, byte[]> extraMetadata) {
      return new Options(level, maxFrameBytes, extraMetadata);
    }
  }

  private sealed interface State {

    final class Open implements State {
      final SegmentCoverage coverage = new SegmentCoverage();
      final EntryCodec.Writer entryWriter = new EntryCodec.Writer();
      final List<FrameIndexEntry> frames = new ArrayList<>();
      @Nullable ActiveFrame activeFrame;
    }

    enum Finished implements State {
      INSTANCE
    }

    record Failed(Throwable cause) implements State {}

    enum Closed implements State {
      INSTANCE
    }
  }
}

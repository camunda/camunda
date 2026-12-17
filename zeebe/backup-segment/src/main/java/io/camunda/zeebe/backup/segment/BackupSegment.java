/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * An opened {@code .seg} v1 backup segment backed by a {@link RangeFetcher}, carrying its verified
 * {@link BackupSegmentFooter} and {@link BackupSegmentMetadata}.
 *
 * <p>Holds no native resources itself; cursors opened via {@link #openFrame(int)}, {@link
 * #openEntriesFrom(long)}, or {@link #openEntries(InputStream, long)} release native zstd resources
 * when closed.
 */
public final class BackupSegment {

  /**
   * Initial tail fetch size; metadata plus the 79-byte footer fit in one range request when their
   * combined length is at most {@value #TAIL_GUESS} bytes.
   */
  static final int TAIL_GUESS = 16 * 1024;

  private static final BackupSegmentEntryCursor EMPTY_ENTRIES =
      new BackupSegmentEntryCursor() {
        @Override
        public @Nullable BackupSegmentEntryView next() {
          return null;
        }

        @Override
        public void close() {}
      };

  private final BackupSegmentFooter footer;
  private final BackupSegmentMetadata metadata;
  private final RangeFetcher fetcher;

  private BackupSegment(
      final BackupSegmentFooter footer,
      final BackupSegmentMetadata metadata,
      final RangeFetcher fetcher) {
    this.footer = footer;
    this.metadata = metadata;
    this.fetcher = fetcher;
  }

  /**
   * Opens a {@code .seg} object by fetching and verifying its footer and metadata block (in one
   * range request when metadata plus the 79-byte footer fit within {@value #TAIL_GUESS} bytes, or
   * two otherwise).
   *
   * <p>Objects at least 5 bytes long have their trailing {@code "ZSEG" + formatVersion} signature
   * checked first so unsupported future tail versions raise {@link
   * BackupSegmentException.UnsupportedVersion} ({@link
   * BackupSegmentException.UnsupportedVersion.Scope#FORMAT}) consistently with {@link
   * BackupSegmentFooter#decode(byte[])}. Any {@link BackupSegmentFooter#bodyFormatVersion()} is
   * accepted here so tail-only readers remain compatible across body-only format changes; body
   * reading methods validate {@code bodyFormatVersion} before fetching or decompressing body bytes.
   */
  public static BackupSegment open(final long objectSize, final RangeFetcher fetcher)
      throws IOException {
    Objects.requireNonNull(fetcher, "fetcher");
    if (objectSize < FooterCodec.TRAILER_SIGNATURE_LENGTH) {
      throw new BackupSegmentException.Corrupt(
          "An object of %d bytes is too short for a .seg footer".formatted(objectSize));
    }
    final long guess = Math.min(objectSize, TAIL_GUESS);
    final var tail = fetchExact(fetcher, objectSize - guess, guess);
    final var footer = FooterCodec.decode(tail);
    final long metadataLength = objectSize - BackupSegmentFooter.LENGTH - footer.bodyLength();
    if (metadataLength < 0) {
      throw new BackupSegmentException.Corrupt("The footer's body length exceeds the object size");
    }
    if (metadataLength > MetadataCodec.MAX_BLOCK_LENGTH) {
      throw new BackupSegmentException.Corrupt(
          "Metadata block exceeds maximum size: " + metadataLength);
    }
    final int metaLen = (int) metadataLength;
    final byte[] metadataSource;
    final int metadataOffset;
    if (metadataLength + BackupSegmentFooter.LENGTH <= guess) {
      metadataSource = tail;
      metadataOffset = (int) (guess - BackupSegmentFooter.LENGTH - metadataLength);
    } else {
      metadataSource = fetchExact(fetcher, footer.bodyLength(), metadataLength);
      metadataOffset = 0;
    }
    final int actualMetadataCrc = (int) Crc32c.of(metadataSource, metadataOffset, metaLen);
    if (actualMetadataCrc != footer.metadataCrc32c()) {
      throw new BackupSegmentException.Corrupt(
          "Metadata CRC32C mismatch: expected %08x, but computed %08x"
              .formatted(footer.metadataCrc32c(), actualMetadataCrc));
    }
    final var metadata =
        MetadataCodec.decode(metadataSource, metadataOffset, metaLen, footer.bodyLength());
    return new BackupSegment(footer, metadata, fetcher);
  }

  /**
   * Opens a constant-memory pull cursor over all entries in a {@code .seg} body described by {@code
   * footer}, starting at the current position of {@code object}.
   *
   * <p>Validates {@link BackupSegmentFooter#bodyFormatVersion()} before reading from {@code
   * object}. Closing the returned cursor releases native zstd decompression resources without
   * closing {@code object}.
   */
  public static BackupSegmentEntryCursor openEntries(
      final InputStream object, final BackupSegmentFooter footer) throws IOException {
    Objects.requireNonNull(footer, "footer");
    return openEntries(object, footer.bodyLength(), footer.bodyFormatVersion());
  }

  /**
   * Opens a constant-memory pull cursor over {@code bodyLength} bytes of a {@code .seg} body
   * encoded with {@code bodyFormatVersion}, starting at the current position of {@code object}.
   *
   * <p>Validates {@code bodyFormatVersion} before reading from {@code object}. Closing the returned
   * cursor releases native zstd decompression resources without closing {@code object}.
   */
  public static BackupSegmentEntryCursor openEntries(
      final InputStream object, final long bodyLength, final int bodyFormatVersion)
      throws IOException {
    Objects.requireNonNull(object, "object");
    requireSupportedBodyVersion(bodyFormatVersion);
    if (bodyLength <= 0) {
      throw new BackupSegmentException.Corrupt(
          "Expected a positive .seg body length, but got " + bodyLength);
    }
    return new ZstdEntryCursor(object, bodyLength);
  }

  /**
   * Eagerly reads all entries from a {@code .seg} body described by {@code footer} into an
   * in-memory list. For constant-memory streaming, iterate {@link #openEntries(InputStream,
   * BackupSegmentFooter)} directly.
   */
  public static List<BackupSegmentEntry> readAll(
      final InputStream object, final BackupSegmentFooter footer) throws IOException {
    return openEntries(object, footer).readAll();
  }

  /**
   * Eagerly reads all entries from {@code bodyLength} bytes of a {@code .seg} body encoded with
   * {@code bodyFormatVersion} into an in-memory list.
   */
  public static List<BackupSegmentEntry> readAll(
      final InputStream object, final long bodyLength, final int bodyFormatVersion)
      throws IOException {
    return openEntries(object, bodyLength, bodyFormatVersion).readAll();
  }

  /**
   * Opens a constant-memory pull cursor over all entries in this segment's body starting at the
   * current position of {@code body}.
   */
  public BackupSegmentEntryCursor openEntries(final InputStream body) throws IOException {
    return openEntries(body, footer.bodyLength());
  }

  /**
   * Opens a constant-memory pull cursor over {@code length} compressed bytes of this segment's body
   * (such as a range returned by {@link #bodyRangeFrom(long)}), validating {@link
   * BackupSegmentFooter#bodyFormatVersion()} before reading from {@code body}.
   */
  public BackupSegmentEntryCursor openEntries(final InputStream body, final long length)
      throws IOException {
    return openEntries(body, length, footer.bodyFormatVersion());
  }

  /** Eagerly reads all entries from this segment's body into an in-memory list. */
  public List<BackupSegmentEntry> readAll(final InputStream body) throws IOException {
    return openEntries(body).readAll();
  }

  public BackupSegmentFooter footer() {
    return footer;
  }

  public BackupSegmentMetadata metadata() {
    return metadata;
  }

  public LogId logId() {
    return metadata.logId();
  }

  /**
   * Verifies that this segment is the object named by {@code expectedKey}: its footer must carry
   * the key's history and end at the key's last index, and its metadata must name {@code
   * expectedLogId}.
   *
   * @throws BackupSegmentException.Corrupt if the footer does not match the key or the metadata
   *     names another log
   */
  public void verifyIdentity(final BackupSegmentKey expectedKey, final LogId expectedLogId)
      throws BackupSegmentException {
    Objects.requireNonNull(expectedKey, "expectedKey");
    Objects.requireNonNull(expectedLogId, "expectedLogId");
    if (!footer.historyId().equals(expectedKey.historyId())
        || footer.indices().last() != expectedKey.lastIndex()) {
      throw new BackupSegmentException.Corrupt(
          "Footer is for history %s ending at index %d, which does not match key history %s ending at index %d"
              .formatted(
                  footer.historyId(),
                  footer.indices().last(),
                  expectedKey.historyId(),
                  expectedKey.lastIndex()));
    }
    if (!logId().equals(expectedLogId)) {
      throw new BackupSegmentException.Corrupt(
          "Metadata belongs to %s instead of %s".formatted(logId(), expectedLogId));
    }
  }

  /** Returns the compressed byte range of frame {@code frameIndex} inside the body. */
  public ByteRange frameRange(final int frameIndex) {
    final var frames = metadata.frameIndex();
    Objects.checkIndex(frameIndex, frames.size());
    final long start = frames.get(frameIndex).offset();
    final long end =
        frameIndex + 1 < frames.size() ? frames.get(frameIndex + 1).offset() : footer.bodyLength();
    return new ByteRange(start, end - start);
  }

  /**
   * Fetches one compressed zstd frame identified by {@code frameIndex} into memory, verifies that
   * it spans exactly one valid zstd frame, and streams its decompressed entries.
   *
   * <p>Validates {@link BackupSegmentFooter#bodyFormatVersion()} before issuing any range fetch.
   */
  public BackupSegmentEntryCursor openFrame(final int frameIndex) throws IOException {
    requireSupportedBodyVersion(footer.bodyFormatVersion());
    final var range = frameRange(frameIndex);
    final var bytes = fetchExact(fetcher, range.offset(), range.length());
    verifySingleZstdFrame(frameIndex, bytes);
    return openEntries(new ByteArrayInputStream(bytes), bytes.length);
  }

  /**
   * Opens a lazy cursor over entries in the frames that can contain records with position {@code >
   * afterPosition}: starts at the last frame whose {@code firstPosition <= afterPosition + 1} and
   * fetches subsequent frames one at a time on demand. A frame starting right after {@code
   * afterPosition} already holds the next record, so earlier frames are skipped.
   *
   * <p>Validates {@link BackupSegmentFooter#bodyFormatVersion()} before returning a cursor or
   * issuing any range fetch. Returns an empty cursor with zero body fetches when {@code
   * footer().positions()} is present and {@code last <= afterPosition}.
   */
  public BackupSegmentEntryCursor openEntriesFrom(final long afterPosition)
      throws BackupSegmentException.UnsupportedVersion {
    requireSupportedBodyVersion(footer.bodyFormatVersion());
    final int startFrame = startFrameFor(afterPosition);
    return startFrame < 0 ? EMPTY_ENTRIES : new RangedFrameCursor(this, startFrame);
  }

  /**
   * Returns the contiguous compressed byte range of the body holding every frame that {@link
   * #openEntriesFrom(long)} would read for {@code afterPosition}, or {@link Optional#empty()} when
   * {@code footer().positions()} is present and {@code last <= afterPosition}.
   *
   * <p>Streaming the range with {@link #openEntries(InputStream, long)} reads the same entries in
   * one request instead of one request per frame. This method inspects only tail metadata and works
   * regardless of {@link BackupSegmentFooter#bodyFormatVersion()}.
   */
  public Optional<ByteRange> bodyRangeFrom(final long afterPosition) {
    final int startFrame = startFrameFor(afterPosition);
    if (startFrame < 0) {
      return Optional.empty();
    }
    final long start = metadata.frameIndex().get(startFrame).offset();
    return Optional.of(new ByteRange(start, footer.bodyLength() - start));
  }

  private static void requireSupportedBodyVersion(final int bodyFormatVersion)
      throws BackupSegmentException.UnsupportedVersion {
    if (bodyFormatVersion != BackupSegmentFooter.BODY_FORMAT_VERSION) {
      throw new BackupSegmentException.UnsupportedVersion(
          BackupSegmentException.UnsupportedVersion.Scope.BODY,
          bodyFormatVersion,
          BackupSegmentFooter.BODY_FORMAT_VERSION);
    }
  }

  /**
   * Returns the last frame whose {@code firstPosition <= afterPosition + 1} (or the first frame if
   * there is none), or {@code -1} when {@code footer().positions()} is present and {@code last <=
   * afterPosition}. Segments without application records have no positions in the footer and
   * therefore start at frame {@code 0}.
   */
  private int startFrameFor(final long afterPosition) {
    if (footer.positions().isPresent() && footer.positions().get().last() <= afterPosition) {
      return -1;
    }
    final var frames = metadata.frameIndex();
    int startFrame = 0;
    for (int i = 0; i < frames.size(); i++) {
      final FrameIndexEntry frame = frames.get(i);
      // firstPosition is non-negative, so subtracting cannot overflow where adding could
      if (frame.firstPosition().isPresent()
          && frame.firstPosition().getAsLong() - 1 <= afterPosition) {
        startFrame = i;
      }
    }
    return startFrame;
  }

  private static void verifySingleZstdFrame(final int frameIndex, final byte[] bytes)
      throws BackupSegmentException.Corrupt {
    if (bytes.length == 0) {
      throw new BackupSegmentException.Corrupt("Frame " + frameIndex + " is empty");
    }
    final long firstFrameSize;
    try {
      firstFrameSize = Zstd.findFrameCompressedSize(bytes);
    } catch (final ZstdException e) {
      throw new BackupSegmentException.Corrupt(
          "Frame %d does not contain a valid zstd frame".formatted(frameIndex), e);
    }
    if (firstFrameSize != bytes.length) {
      throw new BackupSegmentException.Corrupt(
          "Frame %d spans %d bytes, but its first zstd frame is %d bytes"
              .formatted(frameIndex, bytes.length, firstFrameSize));
    }
  }

  private static byte[] fetchExact(final RangeFetcher fetcher, final long offset, final long length)
      throws IOException {
    if (length < 0 || length > Integer.MAX_VALUE) {
      throw new BackupSegmentException.Corrupt("Cannot fetch a range of " + length + " bytes");
    }
    final var bytes = fetcher.fetch(offset, length);
    if (bytes == null || bytes.length != length) {
      throw new BackupSegmentException.Corrupt(
          "Expected %d bytes at offset %d, but got %d"
              .formatted(length, offset, bytes == null ? -1 : bytes.length));
    }
    return bytes;
  }

  /** Byte range {@code [offset, offset + length)} within the {@code .seg} object. */
  public record ByteRange(long offset, long length) {}
}

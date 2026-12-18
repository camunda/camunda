/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import com.github.luben.zstd.ZstdDecompressCtx;
import com.github.luben.zstd.ZstdException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Constant-memory pull cursor over journal entries in one or more concatenated zstd frames bounded
 * to {@code bodyLength} bytes.
 *
 * <p>Decompresses frame-by-frame via {@link ZstdDecompressCtx} straight into the {@link
 * EntryCodec.Reader}'s arrays, where entries are decoded in place, enforcing the v1 zstd magic,
 * content-checksum flag, 8 MiB window limit, and strict entry-per-frame boundaries identically on
 * both full-body and single-frame paths. Any read or corruption error transitions this cursor to a
 * terminal failed state and releases native resources immediately.
 *
 * <p>The returned {@link BackupSegmentEntryView} is reused and stays valid until the next {@link
 * #next()} or {@link #close()}.
 */
final class ZstdEntryCursor extends CursorLifecycle<BackupSegmentEntryView>
    implements BackupSegmentEntryCursor {

  private static final int COMPRESSED_BUFFER_LENGTH = 64 * 1024;
  private static final int ZSTD_FRAME_HEADER_MIN_BYTES = 5;
  private static final byte ZSTD_MAGIC_0 = 0x28;
  private static final byte ZSTD_MAGIC_1 = (byte) 0xB5;
  private static final byte ZSTD_MAGIC_2 = 0x2F;
  private static final byte ZSTD_MAGIC_3 = (byte) 0xFD;
  private static final int ZSTD_CONTENT_CHECKSUM_FLAG = 0x04;

  private final BoundedInputStream bounded;
  private final long bodyLength;
  private final byte[] compressed = new byte[COMPRESSED_BUFFER_LENGTH];
  private final ByteBuffer src = ByteBuffer.wrap(compressed, 0, 0);
  private final ZstdDecompressCtx ctx;
  private final EntryCodec.Reader entryReader = new EntryCodec.Reader();
  private final EntryCodec.Source frameSource = this::decompressInto;
  private byte[] dstArray = new byte[0];
  private ByteBuffer dst = ByteBuffer.wrap(dstArray);
  private boolean inFrame;
  private boolean frameDecompressionDone;
  private int entriesInCurrentFrame;

  ZstdEntryCursor(final InputStream object, final long bodyLength) throws IOException {
    this.bodyLength = bodyLength;
    bounded = new BoundedInputStream(object, bodyLength);
    final ZstdDecompressCtx opened = new ZstdDecompressCtx();
    try {
      opened.setLongMax(ActiveFrame.WINDOW_LOG);
    } catch (final RuntimeException e) {
      opened.close();
      throw new BackupSegmentException.Corrupt("Cannot configure zstd decoder for .seg body", e);
    }
    ctx = opened;
  }

  @Override
  public @Nullable BackupSegmentEntryView next() throws IOException {
    return advance();
  }

  @Override
  public void close() throws IOException {
    closeOnce();
  }

  @Override
  @Nullable BackupSegmentEntryView readNext() throws IOException {
    try {
      while (true) {
        if (!inFrame && !openNextFrame()) {
          return null;
        }
        final var entry = entryReader.read(frameSource);
        if (entry != null) {
          entriesInCurrentFrame++;
          return entry;
        }
        if (entriesInCurrentFrame == 0) {
          throw new BackupSegmentException.Corrupt("Encountered an empty zstd frame in .seg body");
        }
        inFrame = false;
      }
    } catch (final ZstdException e) {
      throw new BackupSegmentException.Corrupt(
          "Cannot decompress the .seg body at compressed offset "
              + (bounded.consumed() - src.remaining()),
          e);
    }
  }

  @Override
  void release() {
    ctx.close();
  }

  private boolean openNextFrame() throws IOException {
    while (src.remaining() < ZSTD_FRAME_HEADER_MIN_BYTES) {
      if (!readMoreCompressed()) {
        break;
      }
    }
    if (!src.hasRemaining()) {
      if (bounded.consumed() != bodyLength) {
        throw new BackupSegmentException.Corrupt(
            "Expected a .seg body of %d bytes, but got %d"
                .formatted(bodyLength, bounded.consumed()));
      }
      return false;
    }
    if (src.remaining() < ZSTD_FRAME_HEADER_MIN_BYTES) {
      throw new BackupSegmentException.Corrupt("Truncated zstd frame header in .seg body");
    }
    final int pos = src.position();
    if (compressed[pos] != ZSTD_MAGIC_0
        || compressed[pos + 1] != ZSTD_MAGIC_1
        || compressed[pos + 2] != ZSTD_MAGIC_2
        || compressed[pos + 3] != ZSTD_MAGIC_3) {
      throw new BackupSegmentException.Corrupt("Missing zstd frame magic in .seg body");
    }
    final int frameHeaderDescriptor = compressed[pos + 4] & 0xFF;
    if ((frameHeaderDescriptor & ZSTD_CONTENT_CHECKSUM_FLAG) == 0) {
      throw new BackupSegmentException.Corrupt(
          "Zstd frame in .seg v1 body is missing required content checksum flag");
    }
    ctx.reset();
    ctx.setLongMax(ActiveFrame.WINDOW_LOG);
    inFrame = true;
    frameDecompressionDone = false;
    entriesInCurrentFrame = 0;
    return true;
  }

  /**
   * {@link EntryCodec.Source} of the active frame: decompresses directly into {@code buffer[offset,
   * offset + length)} and returns {@code -1} once the frame is complete.
   */
  private int decompressInto(final byte[] buffer, final int offset, final int length)
      throws IOException {
    if (buffer != dstArray) {
      dstArray = buffer;
      dst = ByteBuffer.wrap(buffer);
    }
    dst.limit(offset + length).position(offset);
    while (!frameDecompressionDone) {
      final int srcPosBefore = src.position();
      frameDecompressionDone = ctx.decompressByteBufferStream(dst, src);
      final int produced = dst.position() - offset;
      if (produced > 0) {
        return produced;
      }
      if (frameDecompressionDone) {
        break;
      }
      if (!src.hasRemaining() || src.position() == srcPosBefore) {
        if (!readMoreCompressed()) {
          throw new BackupSegmentException.Corrupt("Truncated zstd frame in .seg body");
        }
      }
    }
    return -1;
  }

  /**
   * Compacts remaining bytes in {@link #src} and reads more compressed input from {@link #bounded}.
   */
  private boolean readMoreCompressed() throws IOException {
    final int remaining = src.remaining();
    if (remaining > 0 && src.position() > 0) {
      System.arraycopy(compressed, src.position(), compressed, 0, remaining);
    }
    final int space = compressed.length - remaining;
    if (space == 0) {
      throw new BackupSegmentException.Corrupt(
          "Zstd decoder made no progress with a full input buffer");
    }
    final int read = bounded.read(compressed, remaining, space);
    src.position(0).limit(remaining + Math.max(0, read));
    return read > 0;
  }
}

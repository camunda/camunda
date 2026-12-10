/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * Lazy pull cursor fetching one compressed zstd frame at a time from a {@link BackupSegment}.
 *
 * <p>Frame indices advance only after a frame is successfully opened, and any fetch or decode
 * failure transitions this cursor to a terminal failed state so retries can never skip a frame.
 */
final class RangedFrameCursor extends CursorLifecycle<BackupSegmentEntryView>
    implements BackupSegmentEntryCursor {

  private final BackupSegment segment;
  private final int frameCount;
  private int nextFrame;
  private @Nullable BackupSegmentEntryCursor currentFrame;

  RangedFrameCursor(final BackupSegment segment, final int startFrame) {
    this.segment = segment;
    frameCount = segment.metadata().frameIndex().size();
    nextFrame = startFrame;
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
    while (true) {
      if (currentFrame != null) {
        final var entry = currentFrame.next();
        if (entry != null) {
          return entry;
        }
        currentFrame.close();
        currentFrame = null;
      }
      if (nextFrame >= frameCount) {
        return null;
      }
      final var opened = segment.openFrame(nextFrame);
      nextFrame++;
      currentFrame = opened;
    }
  }

  @Override
  void release() throws IOException {
    final var active = currentFrame;
    currentFrame = null;
    if (active != null) {
      active.close();
    }
  }
}

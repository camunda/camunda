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
 * Terminal lifecycle shared by the pull cursors over a segment's entries and records.
 *
 * <pre>
 *   OPEN ──(no more items)──▶ EXHAUSTED ──(close)──▶ CLOSED
 *     │                                               ▲
 *     ├──(read failure)──▶ FAILED ────────(close)──────┤
 *     └─────────────────────────(close)────────────────┘
 * </pre>
 *
 * <p>A read failure releases the cursor's resources immediately and makes every later {@link
 * #advance()} rethrow it, so retrying can never skip data or report a false end. Resources are
 * released exactly once.
 *
 * @param <T> the items the cursor returns
 */
abstract class CursorLifecycle<T> {

  private State state = State.OPEN;
  private @Nullable Throwable failure;

  /** Reads the next item, or returns {@code null} when no more remain; only called while open. */
  abstract @Nullable T readNext() throws IOException;

  /** Releases the resources held by the cursor; called at most once. */
  abstract void release() throws IOException;

  /** Returns the next item, or {@code null} once the cursor is exhausted or closed. */
  final @Nullable T advance() throws IOException {
    return switch (state) {
      case CLOSED, EXHAUSTED -> null;
      case FAILED ->
          throw new IllegalStateException(
              "The cursor failed previously and cannot continue", failure);
      case OPEN -> readNextOrFail();
    };
  }

  /** Releases the cursor's resources unless a failure or an earlier close already did. */
  final void closeOnce() throws IOException {
    if (state == State.CLOSED) {
      return;
    }
    final boolean released = state == State.FAILED;
    state = State.CLOSED;
    if (!released) {
      release();
    }
  }

  private @Nullable T readNextOrFail() throws IOException {
    try {
      final T next = readNext();
      if (next == null) {
        state = State.EXHAUSTED;
      }
      return next;
    } catch (final IOException | RuntimeException e) {
      state = State.FAILED;
      failure = e;
      try {
        release();
      } catch (final IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private enum State {
    OPEN,
    EXHAUSTED,
    FAILED,
    CLOSED
  }
}

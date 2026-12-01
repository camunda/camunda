/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread reader and writer for callers that cannot own them, e.g. classes that still have to
 * read and write themselves. Prefer passing an explicitly owned reader and writer to a {@link
 * MsgpackCodec}.
 *
 * <p>Use it in a try-with-resources block around one codec call:
 *
 * <pre>{@code
 * try (final var scratch = MsgpackScratch.acquire()) {
 *   return codec.write(scratch.writer(buffer, offset), value);
 * }
 * }</pre>
 *
 * <p>{@link #acquire()} returns the same instance on each call on a thread, so it does not
 * allocate. The reader and writer are reused by the next call: do not keep them. One scope at a
 * time holds the scratch: a call that needs its own reader and writer while an outer scope of the
 * same thread holds the instance uses {@link #tryAcquire()}, which reports the instance as held
 * instead of rebinding its reader and writer away from the outer scope.
 *
 * <p>{@link #close()} wraps the reader and writer around an empty buffer, so that the thread does
 * not keep the caller's buffer reachable until its next call. Values read before the close stay
 * valid: a decoded view wraps the source buffer, not the reader.
 */
public final class MsgpackScratch implements AutoCloseable {

  private static final UnsafeBuffer EMPTY = new UnsafeBuffer(new byte[0]);
  private static final ThreadLocal<MsgpackScratch> CURRENT =
      ThreadLocal.withInitial(MsgpackScratch::new);

  private final MsgPackWriter writer = new MsgPackWriter();
  private final MsgPackReader reader = new MsgPackReader();
  private boolean held;

  private MsgpackScratch() {}

  /** Returns the scratch instance of this thread, marking it as held until the close. */
  public static MsgpackScratch acquire() {
    final var scratch = CURRENT.get();
    scratch.held = true;
    return scratch;
  }

  /**
   * Returns the scratch instance of this thread, or null if an outer scope of this thread already
   * holds it: the caller needs its own reader and writer then, since acquiring would rebind them
   * away from the outer scope.
   */
  public static @Nullable MsgpackScratch tryAcquire() {
    final var scratch = CURRENT.get();
    if (scratch.held) {
      return null;
    }
    scratch.held = true;
    return scratch;
  }

  public MsgPackWriter writer(final MutableDirectBuffer buffer, final int offset) {
    return writer.wrap(buffer, offset);
  }

  public MsgPackReader reader(final DirectBuffer buffer, final int offset, final int length) {
    return reader.wrap(buffer, offset, length);
  }

  /** Wraps the reader and the writer around an empty buffer, and releases the hold. */
  @Override
  public void close() {
    held = false;
    writer.wrap(EMPTY, 0);
    reader.wrap(EMPTY, 0, 0);
  }
}

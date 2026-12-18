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

/**
 * Per-thread reader and writer for {@link MsgpackBufferValue}, which still has to read and write
 * itself. Prefer passing an explicitly owned reader and writer to a {@link MsgpackCodec}.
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
 * allocate. The reader and writer are reused by the next call: do not keep them. If an outer scope
 * of the same thread already holds the instance, {@link #acquire()} returns a fresh one so that the
 * outer scope's reader and writer are not rebound.
 *
 * <p>{@link #close()} wraps the reader and writer around an empty buffer, so that the thread does
 * not keep the caller's buffer reachable until its next call. Values read before the close stay
 * valid: a decoded view wraps the source buffer, not the reader.
 */
final class MsgpackScratch implements AutoCloseable {

  private static final UnsafeBuffer EMPTY = new UnsafeBuffer(new byte[0]);
  private static final ThreadLocal<MsgpackScratch> CURRENT =
      ThreadLocal.withInitial(MsgpackScratch::new);

  private final MsgPackWriter writer = new MsgPackWriter();
  private final MsgPackReader reader = new MsgPackReader();
  private boolean held;

  private MsgpackScratch() {}

  /**
   * Returns the scratch instance of this thread, marking it as held until the close, or a fresh
   * instance if an outer scope of this thread already holds it.
   */
  static MsgpackScratch acquire() {
    final var scratch = CURRENT.get();
    if (scratch.held) {
      return new MsgpackScratch();
    }
    scratch.held = true;
    return scratch;
  }

  MsgPackWriter writer(final MutableDirectBuffer buffer, final int offset) {
    return writer.wrap(buffer, offset);
  }

  MsgPackReader reader(final DirectBuffer buffer, final int offset, final int length) {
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

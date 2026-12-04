/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import org.jspecify.annotations.Nullable;

/**
 * A pull-based cursor over encoded log records ({@link RawLogRecord}), such as a {@link
 * RaftEntry#records() Raft entry}, a raw application-data buffer ({@link RawLogRecord#readFrom}), a
 * compressed backup segment ({@code .seg}), or a local journal segment file.
 *
 * <p>Callers drive pacing, batching, and early termination directly via {@link #next()}, while
 * implementations propagate their own checked exception type {@code E} natively (use {@link
 * RuntimeException} for in-memory cursors) and release any underlying I/O resources on {@link
 * #close()}.
 *
 * @param <E> checked exception thrown while reading or closing (e.g. {@link java.io.IOException}),
 *     or {@link RuntimeException} for unchecked cursors
 */
@FunctionalInterface
public interface RawLogRecordCursor<E extends Exception> extends AutoCloseable {

  /**
   * Advances to the next {@link RawLogRecord}, or returns {@code null} when no more records remain.
   *
   * <p>The returned {@link RawLogRecord} instance may be reused across calls; callers must copy any
   * fields or bytes they want to retain before calling {@code next()} again or closing this cursor.
   *
   * @throws MalformedLogEntryException if the next record is invalid or truncated
   * @throws E if reading from the underlying source fails
   */
  @Nullable RawLogRecord next() throws E;

  /** Releases any resources held by this cursor. Implementations should be idempotent. */
  @Override
  default void close() throws E {}
}

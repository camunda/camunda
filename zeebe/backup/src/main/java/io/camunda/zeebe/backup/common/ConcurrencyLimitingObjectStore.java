/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.api.StoredObject;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Bounds the number of concurrent requests to the wrapped {@link ObjectStore} with a {@link
 * Semaphore}, so virtual-thread fan-out cannot exhaust connections. The semaphore may be shared
 * with other components that talk to the same store.
 *
 * <p>Every operation holds one permit while it runs. {@link #openStream(String)} and {@link
 * #openRange(String, long, long)} hold their permit until the returned stream is closed, because
 * the stream keeps its connection open; callers must close streams promptly.
 *
 * <p><strong>Non-reentrant with open streams:</strong> callers must not invoke other operations on
 * the same store (or on any other component sharing the same semaphore) while holding an open
 * stream returned by {@code openStream} or {@code openRange}. Otherwise, when concurrent callers
 * fill all permits with open streams and then block waiting for a second permit (for example,
 * reading a stream while writing back to the store), every caller can deadlock waiting for a permit
 * held by another caller. Always close or buffer/stage the stream before making a follow-up store
 * call.
 *
 * <p>{@link #awaitReplication(java.util.Collection)} does not take a permit, since it may wait for
 * store-side replication for a long time without transferring data.
 *
 * <p>If the calling thread is interrupted while waiting for a permit, the interrupt flag is
 * restored and an {@link UncheckedIOException} wrapping an {@link InterruptedIOException} is
 * thrown, as specified by {@link ObjectStore}.
 */
public final class ConcurrencyLimitingObjectStore extends ForwardingObjectStore {

  private final Semaphore permits;

  public ConcurrencyLimitingObjectStore(final ObjectStore delegate, final Semaphore permits) {
    super(delegate);
    this.permits = Objects.requireNonNull(permits, "permits");
  }

  /** Returns a layer whose stores all share the given {@code permits}. */
  public static ObjectStoreLayer layer(final Semaphore permits) {
    Objects.requireNonNull(permits, "permits");
    return delegate -> new ConcurrencyLimitingObjectStore(delegate, permits);
  }

  /** Returns a layer whose stores all share one fair semaphore of {@code maxConcurrent} permits. */
  public static ObjectStoreLayer layer(final int maxConcurrent) {
    if (maxConcurrent <= 0) {
      throw new IllegalArgumentException("Expected maxConcurrent > 0, got " + maxConcurrent);
    }
    return layer(new Semaphore(maxConcurrent, true));
  }

  @Override
  public void put(final String key, final byte[] content) {
    withPermit(() -> super.put(key, content));
  }

  @Override
  public void putFile(final String key, final Path file) {
    withPermit(() -> super.putFile(key, file));
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    withPermit(() -> super.putStagedFile(key, file));
  }

  @Override
  public Optional<byte[]> get(final String key) {
    return withPermit(() -> super.get(key));
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    return withPermit(() -> super.getToFile(key, target));
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    return withPermitUntilClosed(() -> super.openStream(key));
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    return withPermit(() -> super.getRange(key, offset, length));
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    return withPermitUntilClosed(() -> super.openRange(key, offset, length));
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    return withPermit(() -> super.head(key));
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    return withPermit(() -> super.list(prefix, startAfter, limit));
  }

  @Override
  public void delete(final String key) {
    withPermit(() -> super.delete(key));
  }

  @Override
  public void delete(final Collection<String> keys) {
    withPermit(() -> super.delete(keys));
  }

  @Override
  public void deletePrefix(final String prefix) {
    withPermit(() -> super.deletePrefix(prefix));
  }

  private <T> T withPermit(final Supplier<T> call) {
    acquire();
    try {
      return call.get();
    } finally {
      permits.release();
    }
  }

  private void withPermit(final Runnable call) {
    acquire();
    try {
      call.run();
    } finally {
      permits.release();
    }
  }

  private Optional<InputStream> withPermitUntilClosed(final Supplier<Optional<InputStream>> open) {
    acquire();
    final Optional<InputStream> stream;
    try {
      stream = open.get();
    } catch (final RuntimeException | Error e) {
      permits.release();
      throw e;
    }
    if (stream.isEmpty()) {
      permits.release();
      return stream;
    }
    return Optional.of(new PermitReleasingInputStream(stream.get(), permits));
  }

  private void acquire() {
    try {
      permits.acquire();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var interrupted =
          new InterruptedIOException("Interrupted while waiting for an object store permit");
      interrupted.initCause(e);
      throw new UncheckedIOException(interrupted);
    }
  }

  /** Releases the held permit exactly once, on the first {@link #close()}. */
  private static final class PermitReleasingInputStream extends FilterInputStream {

    private final Semaphore permits;
    private final AtomicBoolean released = new AtomicBoolean();

    private PermitReleasingInputStream(final InputStream in, final Semaphore permits) {
      super(in);
      this.permits = permits;
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } finally {
        if (released.compareAndSet(false, true)) {
          permits.release();
        }
      }
    }
  }
}

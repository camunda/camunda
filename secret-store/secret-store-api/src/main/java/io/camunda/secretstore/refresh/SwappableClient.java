/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.refresh;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes new values by building a new client next to the current one:
 *
 * <ol>
 *   <li>build a new client from the new values, and check it against the service it connects to,
 *       within the build timeout;
 *   <li>send new work to the new client;
 *   <li>close the old client once its running work has finished, or after the drain timeout.
 * </ol>
 *
 * If the build or the check fails, the new client is closed and the current one stays in use.
 *
 * <p>Work is sent to a client by taking a {@link #lease()}, and the client isn't closed while a
 * lease on it is open, up to the drain timeout. Closing the {@code SwappableClient} closes the
 * current client, and old ones still finishing their work, straight away, even while leases on them
 * are open.
 */
public abstract class SwappableClient<C extends AutoCloseable>
    implements RefreshableClient, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(SwappableClient.class);
  private static final Object TAKEN = new Object();
  private static final Object ABANDONED = new Object();

  private final String name;
  private final Set<String> properties;
  private final Duration buildTimeout;
  private final Duration drainTimeout;
  private final ThreadFactory threads;
  private final Executor background;
  private final Object lock = new Object();
  private volatile Generation<C> current;
  private volatile boolean closed;
  private final Set<Candidate> candidates = ConcurrentHashMap.newKeySet();
  private final Set<Generation<C>> draining = ConcurrentHashMap.newKeySet();

  /**
   * @param threads makes the platform threads that build, check and close clients
   */
  protected SwappableClient(
      final String name,
      final Set<String> properties,
      final C client,
      final Duration buildTimeout,
      final Duration drainTimeout,
      final ThreadFactory threads) {
    this.name = name;
    this.properties = Set.copyOf(properties);
    this.buildTimeout = requirePositive(buildTimeout, "build timeout");
    this.drainTimeout = requirePositive(drainTimeout, "drain timeout");
    this.threads = Objects.requireNonNull(threads);
    background = task -> threads.newThread(task).start();
    current = new Generation<>(client);
  }

  /**
   * Builds a new client from the given values, and the rest of the configuration the current client
   * was built from. Like {@link #check}, it can throw a {@link ClientCheckException}.
   */
  protected abstract C build(Map<String, String> values) throws Exception;

  /**
   * Checks the client against the service it connects to, and throws if it can't be used: a {@link
   * ClientCheckException} where it can tell whether the service rejected the credentials or
   * couldn't be reached.
   */
  protected abstract void check(C client) throws Exception;

  @Override
  public String name() {
    return name;
  }

  @Override
  public Set<String> properties() {
    return properties;
  }

  /** Opens a lease on the current client, to send work to it. */
  public Lease<C> lease() {
    if (closed) {
      throw new IllegalStateException("The %s client is closed".formatted(name));
    }
    while (true) {
      final var generation = current;
      generation.acquire();
      if (generation == current) {
        return new Lease<>(generation);
      }
      generation.release();
    }
  }

  @Override
  public final void refresh(final Map<String, String> values) {
    final var next = new Generation<>(buildAndCheck(values));
    final boolean wasClosed;
    final Generation<C> previous;
    synchronized (lock) {
      wasClosed = closed;
      previous = current;
      if (!wasClosed) {
        current = next;
        draining.add(previous);
      }
    }
    if (wasClosed) {
      closeInBackground(next.client);
      throw closedException();
    }
    previous.retire(drainTimeout, () -> closeDrained(previous), background);
  }

  @Override
  public void close() {
    final Generation<C> last;
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
      last = current;
    }
    final var reason = closedException();
    candidates.forEach(candidate -> candidate.abandon(reason));
    draining.forEach(this::closeDrained);
    closeQuietly(name, last.client);
  }

  private void closeDrained(final Generation<C> generation) {
    if (draining.remove(generation)) {
      closeQuietly(name, generation.client);
    }
  }

  private C buildAndCheck(final Map<String, String> values) {
    final var candidate = new Candidate(values);
    candidates.add(candidate);
    try {
      if (closed) {
        throw closedException();
      }
      threads.newThread(candidate::buildAndCheck).start();
      try {
        return candidate.take(
            candidate.checked.get(buildTimeout.toMillis(), TimeUnit.MILLISECONDS));
      } catch (final TimeoutException e) {
        candidate.abandon(e);
        throw new ClientRefreshException(
            "Failed to build a new %s client within %s".formatted(name, buildTimeout), e);
      } catch (final ExecutionException e) {
        if (e.getCause() instanceof final Error error) {
          throw error;
        }
        if (closed) {
          throw closedException();
        }
        throw new ClientRefreshException(
            "Failed to build a new %s client".formatted(name), e.getCause());
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        candidate.abandon(e);
        throw new ClientRefreshException(
            "Interrupted while building a new %s client".formatted(name), e);
      }
    } finally {
      candidates.remove(candidate);
    }
  }

  private static Duration requirePositive(final Duration duration, final String description) {
    if (duration.isNegative() || duration.isZero()) {
      throw new IllegalArgumentException(
          "The %s must be positive, but was %s".formatted(description, duration));
    }
    return duration;
  }

  private ClientRefreshException closedException() {
    return new ClientRefreshException("The %s client is closed".formatted(name), null);
  }

  private static void closeQuietly(final String name, final AutoCloseable client) {
    try {
      client.close();
    } catch (final VirtualMachineError e) {
      throw e;
    } catch (final Throwable e) {
      LOG.warn("Failed to close a {} client", name, e);
    }
  }

  private void closeInBackground(final AutoCloseable client) {
    background.execute(() -> closeQuietly(name, client));
  }

  /** A new client while it's built and checked, until it's taken or abandoned. */
  private final class Candidate {

    private final Map<String, String> values;
    private final AtomicReference<@Nullable Object> state = new AtomicReference<>();
    private final CompletableFuture<C> checked = new CompletableFuture<>();
    private volatile @Nullable Thread builder;

    private Candidate(final Map<String, String> values) {
      this.values = values;
    }

    private void buildAndCheck() {
      builder = Thread.currentThread();
      if (state.get() == ABANDONED) {
        return;
      }
      try {
        final var client = build(values);
        if (!state.compareAndSet(null, client)) {
          closeInBackground(client);
          return;
        }
        check(client);
        checked.complete(client);
      } catch (final Throwable e) {
        abandon(e);
      }
    }

    private C take(final C client) {
      if (!state.compareAndSet(client, TAKEN)) {
        throw closedException();
      }
      return client;
    }

    private void abandon(final Throwable reason) {
      var previous = state.get();
      while (previous != TAKEN
          && previous != ABANDONED
          && !state.compareAndSet(previous, ABANDONED)) {
        previous = state.get();
      }
      if (previous == TAKEN || previous == ABANDONED) {
        return;
      }
      checked.completeExceptionally(reason);
      final var thread = builder;
      if (thread != null && thread != Thread.currentThread()) {
        thread.interrupt();
      }
      if (previous instanceof final AutoCloseable client) {
        closeInBackground(client);
      }
    }
  }

  /**
   * Keeps a client from being closed while work is sent to it, up to the drain timeout. Close it
   * once the work has finished.
   */
  public static final class Lease<C extends AutoCloseable> implements AutoCloseable {

    private final Generation<C> generation;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Lease(final Generation<C> generation) {
      this.generation = generation;
    }

    public C client() {
      return generation.client;
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        generation.release();
      }
    }
  }

  /**
   * A client, with its state in one atomic value: the lowest bit says whether it's been replaced,
   * and the rest count its open leases.
   */
  private static final class Generation<C extends AutoCloseable> {

    private static final int RETIRED = 1;
    private static final int LEASE = 2;

    private final C client;
    private final AtomicInteger state = new AtomicInteger();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();

    private Generation(final C client) {
      this.client = Objects.requireNonNull(client);
    }

    private void acquire() {
      state.addAndGet(LEASE);
    }

    private void release() {
      if (state.addAndGet(-LEASE) == RETIRED) {
        drained.complete(null);
      }
    }

    private void retire(
        final Duration drainTimeout, final Runnable close, final Executor background) {
      drained
          .completeOnTimeout(null, drainTimeout.toMillis(), TimeUnit.MILLISECONDS)
          .thenRunAsync(close, background);
      if (state.updateAndGet(value -> value | RETIRED) == RETIRED) {
        drained.complete(null);
      }
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.metrics;

import static io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.BYTES_TRANSFERRED;
import static io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.DELETE_BATCH_KEYS;
import static io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.INFLIGHT;
import static io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.REQUEST_DURATION;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Direction;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.MetricKeyName;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Operation;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Outcome;
import io.camunda.zeebe.util.micrometer.StatefulGauge;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Records the meters documented in {@link ObjectStoreMetricsDoc} for every request to the wrapped
 * {@link ObjectStore}. Missing objects are recorded with outcome {@link Outcome#NOT_FOUND}, thrown
 * exceptions with {@link Outcome#ERROR}. Streaming reads stay in flight until their stream is
 * closed, count the bytes actually read, and record {@link Outcome#ERROR} if a read failed.
 *
 * <p>Each instance owns its meters: the in-flight gauges are registered on construction, timers and
 * counters on first use, and {@link #close()} removes them all from the registry. Requests that
 * finish after {@link #close()} (such as streams closed later) register no new meters. Keep a
 * reference to this store to close it rather than creating it through an anonymous layer.
 *
 * <p>Stores sharing a registry must use distinct {@code tags}, because Micrometer keeps only the
 * first gauge registered for an ID and closing one store would remove the other's meters;
 * construction fails if this store's in-flight gauges are already registered.
 */
public final class MeteredObjectStore extends ForwardingObjectStore implements AutoCloseable {

  private static final int OUTCOME_COUNT = Outcome.values().length;

  // Tracks active registry-effective in-flight gauge IDs (including registry common tags and
  // filters) so duplicate or concurrent constructors cannot share meters or remove each other's.
  private static final Map<MeterRegistry, Set<Meter.Id>> CLAIMED_INFLIGHT_IDS = new WeakHashMap<>();

  private final MeterRegistry registry;
  private final Tags tags;
  private final Map<Operation, StatefulGauge> inflight = new EnumMap<>(Operation.class);

  // Read without locking on every request; meters are only added or removed while holding
  // meterRegistrationLock, so that no meter is registered after close().
  private final AtomicReferenceArray<Timer> durations =
      new AtomicReferenceArray<>(Operation.values().length * OUTCOME_COUNT);
  private final AtomicReferenceArray<Counter> counters =
      new AtomicReferenceArray<>(Operation.values().length);
  private final ReentrantLock meterRegistrationLock = new ReentrantLock();
  private volatile boolean closed;

  public MeteredObjectStore(final ObjectStore delegate, final MeterRegistry registry) {
    this(delegate, registry, Tags.empty());
  }

  /**
   * @param tags added to every meter; must distinguish this store from other {@code
   *     MeteredObjectStore}s using the same registry
   * @throws IllegalStateException if another store already reports to {@code registry} with the
   *     same {@code tags}
   */
  public MeteredObjectStore(
      final ObjectStore delegate, final MeterRegistry registry, final Tags tags) {
    super(delegate);
    this.registry = Objects.requireNonNull(registry, "registry");
    this.tags = Objects.requireNonNull(tags, "tags");
    synchronized (CLAIMED_INFLIGHT_IDS) {
      final var claimed =
          CLAIMED_INFLIGHT_IDS.computeIfAbsent(registry, ignored -> new HashSet<>());
      final var existingIds = new HashSet<Meter.Id>();
      registry.find(INFLIGHT.getName()).gauges().forEach(gauge -> existingIds.add(gauge.getId()));

      final var newlyRegistered = new ArrayList<StatefulGauge>(Operation.values().length);
      try {
        for (final var operation : Operation.values()) {
          final var gauge = registerInflight(operation);
          final var id = gauge.getId();
          if (existingIds.contains(id) || !claimed.add(id)) {
            throw new IllegalStateException(
                "Expected no other MeteredObjectStore to report to this registry with tags %s, but its in-flight gauge for '%s' is already registered"
                    .formatted(tags, operation.getValue()));
          }
          newlyRegistered.add(gauge);
          inflight.put(operation, gauge);
        }
      } catch (final RuntimeException | Error e) {
        for (final var gauge : newlyRegistered) {
          claimed.remove(gauge.getId());
          registry.remove(gauge);
        }
        inflight.clear();
        throw e;
      }
    }
  }

  @Override
  public void put(final String key, final byte[] content) {
    record(Operation.PUT, () -> super.put(key, content));
    countBytes(Operation.PUT, content.length);
  }

  @Override
  public void putFile(final String key, final Path file) {
    record(Operation.PUT_FILE, () -> super.putFile(key, file));
    countFileBytes(Operation.PUT_FILE, file);
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    record(Operation.PUT_STAGED_FILE, () -> super.putStagedFile(key, file));
    countFileBytes(Operation.PUT_STAGED_FILE, file);
  }

  @Override
  public Optional<byte[]> get(final String key) {
    final var result = record(Operation.GET, () -> super.get(key), Optional::isPresent);
    result.ifPresent(bytes -> countBytes(Operation.GET, bytes.length));
    return result;
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    final boolean found =
        record(Operation.GET_TO_FILE, () -> super.getToFile(key, target), Boolean::booleanValue);
    if (found) {
      countFileBytes(Operation.GET_TO_FILE, target);
    }
    return found;
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    return recordStream(Operation.OPEN_STREAM, () -> super.openStream(key));
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    final var result =
        record(Operation.GET_RANGE, () -> super.getRange(key, offset, length), Optional::isPresent);
    result.ifPresent(bytes -> countBytes(Operation.GET_RANGE, bytes.length));
    return result;
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    return recordStream(Operation.OPEN_RANGE, () -> super.openRange(key, offset, length));
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    return record(Operation.HEAD, () -> super.head(key), Optional::isPresent);
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    return record(Operation.LIST, () -> super.list(prefix, startAfter, limit), ignored -> true);
  }

  @Override
  public void delete(final String key) {
    record(Operation.DELETE, () -> super.delete(key));
  }

  @Override
  public void delete(final Collection<String> keys) {
    record(Operation.DELETE_BATCH, () -> super.delete(keys));
    final var counter = operationCounter(Operation.DELETE_BATCH);
    if (counter != null) {
      counter.increment(keys.stream().distinct().count());
    }
  }

  @Override
  public void deletePrefix(final String prefix) {
    record(Operation.DELETE_PREFIX, () -> super.deletePrefix(prefix));
  }

  @Override
  public void awaitReplication(final Collection<String> keys) {
    record(Operation.AWAIT_REPLICATION, () -> super.awaitReplication(keys));
  }

  @Override
  public void close() {
    meterRegistrationLock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      synchronized (CLAIMED_INFLIGHT_IDS) {
        final var claimed = CLAIMED_INFLIGHT_IDS.get(registry);
        for (final var gauge : inflight.values()) {
          if (claimed != null) {
            claimed.remove(gauge.getId());
          }
          registry.remove(gauge);
        }
        if (claimed != null && claimed.isEmpty()) {
          CLAIMED_INFLIGHT_IDS.remove(registry);
        }
      }
      removeAll(durations);
      removeAll(counters);
    } finally {
      meterRegistrationLock.unlock();
    }
  }

  private <T> T record(
      final Operation operation, final Supplier<T> call, final Predicate<T> isFound) {
    final var request = new Request(operation);
    final T result;
    try {
      result = call.get();
    } catch (final RuntimeException | Error e) {
      request.finish(Outcome.ERROR);
      throw e;
    }
    request.finish(isFound.test(result) ? Outcome.OK : Outcome.NOT_FOUND);
    return result;
  }

  private void record(final Operation operation, final Runnable call) {
    final var request = new Request(operation);
    try {
      call.run();
    } catch (final RuntimeException | Error e) {
      request.finish(Outcome.ERROR);
      throw e;
    }
    request.finish(Outcome.OK);
  }

  private Optional<InputStream> recordStream(
      final Operation operation, final Supplier<Optional<InputStream>> open) {
    final var request = new Request(operation);
    final Optional<InputStream> stream;
    try {
      stream = open.get();
    } catch (final RuntimeException | Error e) {
      request.finish(Outcome.ERROR);
      throw e;
    }
    if (stream.isEmpty()) {
      request.finish(Outcome.NOT_FOUND);
      return stream;
    }
    return Optional.of(new MeteredInputStream(stream.get(), request, operationCounter(operation)));
  }

  private void countBytes(final Operation operation, final long bytes) {
    final var counter = operationCounter(operation);
    if (counter != null) {
      counter.increment(bytes);
    }
  }

  /** Counts the size of a file that was just transferred, if it can still be determined. */
  private void countFileBytes(final Operation operation, final Path file) {
    final long size;
    try {
      size = Files.size(file);
    } catch (final IOException e) {
      return;
    }
    countBytes(operation, size);
  }

  /** Returns the operation's counter, or {@code null} once this store is closed. */
  private @Nullable Counter operationCounter(final Operation operation) {
    final int index = operation.ordinal();
    final var counter = counters.get(index);
    if (counter != null && !closed) {
      return counter;
    }
    return registerOnce(counters, index, () -> registerCounter(operation));
  }

  /** Returns the request duration timer, or {@code null} once this store is closed. */
  private @Nullable Timer durationTimer(final Operation operation, final Outcome outcome) {
    final int index = operation.ordinal() * OUTCOME_COUNT + outcome.ordinal();
    final var timer = durations.get(index);
    if (timer != null && !closed) {
      return timer;
    }
    return registerOnce(durations, index, () -> registerDuration(operation, outcome));
  }

  /**
   * Returns the meter at {@code index}, registering it if it is missing, or {@code null} once this
   * store is closed.
   */
  private <M extends Meter> @Nullable M registerOnce(
      final AtomicReferenceArray<M> meters, final int index, final Supplier<M> register) {
    meterRegistrationLock.lock();
    try {
      if (closed) {
        return null;
      }
      var meter = meters.get(index);
      if (meter == null) {
        meter = register.get();
        meters.set(index, meter);
      }
      return meter;
    } finally {
      meterRegistrationLock.unlock();
    }
  }

  private void removeAll(final AtomicReferenceArray<? extends Meter> meters) {
    for (int i = 0; i < meters.length(); i++) {
      final var meter = meters.getAndSet(i, null);
      if (meter != null) {
        registry.remove(meter);
      }
    }
  }

  private StatefulGauge registerInflight(final Operation operation) {
    return StatefulGauge.builder(INFLIGHT.getName())
        .description(INFLIGHT.getDescription())
        .tags(tags)
        .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
        .register(registry);
  }

  private Timer registerDuration(final Operation operation, final Outcome outcome) {
    return Timer.builder(REQUEST_DURATION.getName())
        .description(REQUEST_DURATION.getDescription())
        .tags(tags)
        .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
        .tag(MetricKeyName.OUTCOME.asString(), outcome.getValue())
        .serviceLevelObjectives(REQUEST_DURATION.getTimerSLOs())
        .register(registry);
  }

  private Counter registerCounter(final Operation operation) {
    if (operation == Operation.DELETE_BATCH) {
      return Counter.builder(DELETE_BATCH_KEYS.getName())
          .description(DELETE_BATCH_KEYS.getDescription())
          .tags(tags)
          .register(registry);
    }
    final var direction =
        switch (operation) {
          case PUT, PUT_FILE, PUT_STAGED_FILE -> Direction.UPLOAD;
          default -> Direction.DOWNLOAD;
        };
    return Counter.builder(BYTES_TRANSFERRED.getName())
        .description(BYTES_TRANSFERRED.getDescription())
        .baseUnit(BYTES_TRANSFERRED.getBaseUnit())
        .tags(tags)
        .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
        .tag(MetricKeyName.DIRECTION.asString(), direction.getValue())
        .register(registry);
  }

  /** One in-flight request; {@link #finish(Outcome)} records it exactly once. */
  private final class Request {

    private final Operation operation;
    private final StatefulGauge inflightGauge;
    private final Timer.Sample sample;
    private final AtomicBoolean finished = new AtomicBoolean();

    private Request(final Operation operation) {
      this.operation = operation;
      inflightGauge = Objects.requireNonNull(inflight.get(operation));
      inflightGauge.increment();
      sample = Timer.start(registry.config().clock());
    }

    private void finish(final Outcome outcome) {
      if (finished.compareAndSet(false, true)) {
        final var timer = durationTimer(operation, outcome);
        if (timer != null) {
          sample.stop(timer);
        }
        inflightGauge.decrement();
      }
    }
  }

  /** Counts bytes read and finishes its request once, on the first {@link #close()}. */
  private static final class MeteredInputStream extends FilterInputStream {

    private final Request request;
    private final @Nullable Counter bytesRead;
    private volatile boolean failed;

    private MeteredInputStream(
        final InputStream in, final Request request, final @Nullable Counter bytesRead) {
      super(in);
      this.request = request;
      this.bytesRead = bytesRead;
    }

    @Override
    public int read() throws IOException {
      try {
        final int value = super.read();
        if (value >= 0 && bytesRead != null) {
          bytesRead.increment();
        }
        return value;
      } catch (final IOException | RuntimeException e) {
        failed = true;
        throw e;
      }
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      try {
        final int count = super.read(b, off, len);
        if (count > 0 && bytesRead != null) {
          bytesRead.increment(count);
        }
        return count;
      } catch (final IOException | RuntimeException e) {
        failed = true;
        throw e;
      }
    }

    @Override
    public long skip(final long n) throws IOException {
      try {
        return super.skip(n);
      } catch (final IOException | RuntimeException e) {
        failed = true;
        throw e;
      }
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } catch (final IOException | RuntimeException e) {
        failed = true;
        throw e;
      } finally {
        request.finish(failed ? Outcome.ERROR : Outcome.OK);
      }
    }
  }
}

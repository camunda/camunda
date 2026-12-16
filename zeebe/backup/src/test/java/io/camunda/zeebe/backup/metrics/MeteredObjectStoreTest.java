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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Direction;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.MetricKeyName;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Operation;
import io.camunda.zeebe.backup.metrics.ObjectStoreMetricsDoc.Outcome;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MeteredObjectStoreTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final InMemoryObjectStore backing = new InMemoryObjectStore();
  private final MeteredObjectStore store = new MeteredObjectStore(backing, registry);
  private final String key = "objects/" + UUID.randomUUID();

  @AfterEach
  void tearDown() {
    store.close();
    registry.close();
  }

  @Test
  void shouldCountBatchDeleteAsOneRequest() {
    // when
    store.delete(List.of("a", "b", "a"));

    // then
    assertThat(registry.get(DELETE_BATCH_KEYS.getName()).counter().count()).isEqualTo(2);
    assertThat(requests(Operation.DELETE_BATCH, Outcome.OK)).isOne();
    assertThat(requests(Operation.DELETE, Outcome.OK)).isZero();
  }

  @Test
  void shouldCountOnlySuccessfulBatchDeletesAndRemoveCounterOnClose() {
    // given
    store.delete(List.of("a"));
    store.delete(List.of("b", "c"));

    // when
    assertThatThrownBy(() -> store.delete(List.of("d", "/invalid")))
        .isInstanceOf(IllegalArgumentException.class);

    // then
    assertThat(registry.get(DELETE_BATCH_KEYS.getName()).counter().count()).isEqualTo(3);
    store.close();
    assertThat(registry.find(DELETE_BATCH_KEYS.getName()).counter()).isNull();
  }

  @Test
  void shouldRecordOkOutcomeAndUploadedBytesForPut() {
    // when
    store.put(key, new byte[] {1, 2, 3});

    // then
    assertThat(requests(Operation.PUT, Outcome.OK)).isOne();
    assertThat(bytes(Operation.PUT, Direction.UPLOAD)).isEqualTo(3);
    assertThat(inflight(Operation.PUT)).isZero();
  }

  @Test
  void shouldRecordOkOutcomeAndDownloadedBytesForReads(@TempDir final Path tempDir) {
    // given
    backing.put(key, new byte[] {1, 2, 3, 4});

    // when
    store.get(key);
    store.getRange(key, 1, 2);
    store.getToFile(key, tempDir.resolve("target.bin"));
    store.head(key);
    store.list("objects/", null, 10);

    // then
    assertThat(requests(Operation.GET, Outcome.OK)).isOne();
    assertThat(bytes(Operation.GET, Direction.DOWNLOAD)).isEqualTo(4);
    assertThat(requests(Operation.GET_RANGE, Outcome.OK)).isOne();
    assertThat(bytes(Operation.GET_RANGE, Direction.DOWNLOAD)).isEqualTo(2);
    assertThat(requests(Operation.GET_TO_FILE, Outcome.OK)).isOne();
    assertThat(bytes(Operation.GET_TO_FILE, Direction.DOWNLOAD)).isEqualTo(4);
    assertThat(requests(Operation.HEAD, Outcome.OK)).isOne();
    assertThat(requests(Operation.LIST, Outcome.OK)).isOne();
  }

  @Test
  void shouldCountUploadedFileBytes(@TempDir final Path tempDir) throws IOException {
    // given
    final var source = tempDir.resolve("source.bin");
    Files.write(source, new byte[] {1, 2, 3, 4, 5});

    // when
    store.putFile(key, source);

    // then
    assertThat(requests(Operation.PUT_FILE, Outcome.OK)).isOne();
    assertThat(bytes(Operation.PUT_FILE, Direction.UPLOAD)).isEqualTo(5);
  }

  @Test
  void shouldRecordPutStagedFileDistinctlyFromPutFile(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var source = tempDir.resolve("staged.bin");
    Files.write(source, new byte[] {1, 2, 3, 4, 5, 6});

    // when
    store.putStagedFile(key, source);

    // then
    assertThat(requests(Operation.PUT_STAGED_FILE, Outcome.OK)).isOne();
    assertThat(bytes(Operation.PUT_STAGED_FILE, Direction.UPLOAD)).isEqualTo(6);
    assertThat(requests(Operation.PUT_FILE, Outcome.OK)).isZero();
  }

  @Test
  void shouldPreserveFailureAndNotCountBytesWhenPutFileSourceIsMissing(
      @TempDir final Path tempDir) {
    // when
    assertThatThrownBy(() -> store.putFile(key, tempDir.resolve("missing.bin")))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(NoSuchFileException.class);

    // then
    assertThat(requests(Operation.PUT_FILE, Outcome.ERROR)).isOne();
    assertThat(bytes(Operation.PUT_FILE, Direction.UPLOAD)).isZero();
    assertThat(inflight(Operation.PUT_FILE)).isZero();
  }

  @Test
  void shouldRecordNotFoundOutcomeForMissingObjects(@TempDir final Path tempDir) {
    // when
    store.get(key);
    store.getRange(key, 0, 1);
    store.getToFile(key, tempDir.resolve("target.bin"));
    store.openStream(key);
    store.openRange(key, 0, 1);
    store.head(key);

    // then
    for (final var operation :
        List.of(
            Operation.GET,
            Operation.GET_RANGE,
            Operation.GET_TO_FILE,
            Operation.OPEN_STREAM,
            Operation.OPEN_RANGE,
            Operation.HEAD)) {
      assertThat(requests(operation, Outcome.NOT_FOUND)).as(operation.getValue()).isOne();
      assertThat(inflight(operation)).as(operation.getValue()).isZero();
    }
  }

  @Test
  void shouldRecordErrorOutcomeAndRethrow() {
    // when
    assertThatThrownBy(() -> store.delete("/invalid")).isInstanceOf(IllegalArgumentException.class);

    // then
    assertThat(requests(Operation.DELETE, Outcome.ERROR)).isOne();
    assertThat(requests(Operation.DELETE, Outcome.OK)).isZero();
    assertThat(inflight(Operation.DELETE)).isZero();
  }

  @Test
  void shouldReportRequestInflightWhileItRuns() {
    // given
    store.close();
    final var observed = new AtomicReference<Double>();
    final var observing =
        new MeteredObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public void deletePrefix(final String prefix) {
                observed.set(inflight(Operation.DELETE_PREFIX));
                super.deletePrefix(prefix);
              }
            },
            registry);

    // when
    observing.deletePrefix("objects/");

    // then
    assertThat(observed).hasValue(1.0);
    assertThat(inflight(Operation.DELETE_PREFIX)).isZero();
  }

  @Test
  void shouldKeepStreamInflightUntilClosedAndCountBytesRead() throws IOException {
    // given
    backing.put(key, new byte[] {1, 2, 3, 4, 5});

    // when
    final var stream = store.openRange(key, 1, 3).orElseThrow();
    final double inflightWhileOpen = inflight(Operation.OPEN_RANGE);
    final long requestsWhileOpen = requests(Operation.OPEN_RANGE, Outcome.OK);
    final var content = stream.readAllBytes();
    stream.close();
    stream.close();

    // then
    assertThat(content).containsExactly(2, 3, 4);
    assertThat(inflightWhileOpen).isOne();
    assertThat(requestsWhileOpen).isZero();
    assertThat(inflight(Operation.OPEN_RANGE)).isZero();
    assertThat(requests(Operation.OPEN_RANGE, Outcome.OK)).isOne();
    assertThat(bytes(Operation.OPEN_RANGE, Direction.DOWNLOAD)).isEqualTo(3);
  }

  @Test
  void shouldRecordErrorOutcomeWhenStreamReadFails() throws IOException {
    // given
    store.close();
    final var failing =
        new MeteredObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<InputStream> openStream(final String key) {
                return Optional.of(
                    new InputStream() {
                      @Override
                      public int read() throws IOException {
                        throw new IOException("expected");
                      }
                    });
              }
            },
            registry);

    // when
    try (final var stream = failing.openStream(key).orElseThrow()) {
      assertThatThrownBy(() -> stream.read(new byte[4])).isInstanceOf(IOException.class);
    }

    // then
    assertThat(requests(Operation.OPEN_STREAM, Outcome.ERROR)).isOne();
    assertThat(requests(Operation.OPEN_STREAM, Outcome.OK)).isZero();
    assertThat(inflight(Operation.OPEN_STREAM)).isZero();
  }

  @Test
  void shouldRecordErrorOutcomeAndRethrowWhenStreamCloseFails() {
    // given
    store.close();
    final var failure = new IOException("expected");
    final var failing =
        new MeteredObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<InputStream> openStream(final String key) {
                return Optional.of(
                    new InputStream() {
                      @Override
                      public int read() {
                        return -1;
                      }

                      @Override
                      public void close() throws IOException {
                        throw failure;
                      }
                    });
              }
            },
            registry);
    final var stream = failing.openStream(key).orElseThrow();

    // when
    assertThatThrownBy(stream::close).isSameAs(failure);

    // then
    assertThat(requests(Operation.OPEN_STREAM, Outcome.ERROR)).isOne();
    assertThat(requests(Operation.OPEN_STREAM, Outcome.OK)).isZero();
    assertThat(inflight(Operation.OPEN_STREAM)).isZero();
  }

  @Test
  void shouldRecordErrorOutcomeWhenStreamSkipFails() throws IOException {
    // given
    store.close();
    final var failing =
        new MeteredObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<InputStream> openStream(final String key) {
                return Optional.of(
                    new InputStream() {
                      @Override
                      public int read() {
                        return -1;
                      }

                      @Override
                      public long skip(final long n) throws IOException {
                        throw new IOException("expected");
                      }
                    });
              }
            },
            registry);

    // when
    try (final var stream = failing.openStream(key).orElseThrow()) {
      assertThatThrownBy(() -> stream.skip(1)).isInstanceOf(IOException.class);
    }

    // then
    assertThat(requests(Operation.OPEN_STREAM, Outcome.ERROR)).isOne();
    assertThat(requests(Operation.OPEN_STREAM, Outcome.OK)).isZero();
  }

  @Test
  void shouldNotRegisterMetersWhenStreamClosesAfterStore() throws IOException {
    // given
    backing.put(key, new byte[] {1, 2, 3});
    final var stream = store.openStream(key).orElseThrow();
    store.close();

    // when
    stream.readAllBytes();
    stream.close();
    store.get(key);

    // then
    assertThat(registry.getMeters()).isEmpty();
  }

  @Test
  void shouldNotRegisterMetersWhenConcurrentRequestsFinishAfterClose() throws Exception {
    // given
    backing.put(key, new byte[] {1, 2, 3});
    final var started = new CountDownLatch(4);
    final var running = new AtomicBoolean(true);
    try (final var executor = Executors.newFixedThreadPool(4)) {
      final var requests = new ArrayList<Future<?>>();
      try {
        for (int i = 0; i < 4; i++) {
          requests.add(
              executor.submit(
                  () -> {
                    started.countDown();
                    while (running.get()) {
                      store.put(key, new byte[] {1});
                      store.get(key);
                      store.head(key + "-missing");
                    }
                    return null;
                  }));
        }
        started.await();

        // when
        store.close();
      } finally {
        running.set(false);
      }
      for (final var request : requests) {
        request.get();
      }
    }

    // then
    assertThat(registry.getMeters()).isEmpty();
  }

  @Test
  void shouldKeepCloseIdempotentWhenReplacementStoreReusesTags() {
    // given
    store.close();
    try (final var replacement = new MeteredObjectStore(backing, registry)) {
      // when
      store.close();

      // then
      assertThat(registry.find(INFLIGHT.getName()).gauges()).hasSize(Operation.values().length);
      replacement.put(key, new byte[] {1});
      assertThat(registry.find(BYTES_TRANSFERRED.getName()).counter()).isNotNull();
    }
  }

  @Test
  void shouldRejectSecondStoreWithSameTagsWhenRegistryHasCommonTags() {
    // given
    final var taggedRegistry = new SimpleMeterRegistry();
    taggedRegistry.config().commonTags("tenant", "t1");
    try (final var first = new MeteredObjectStore(backing, taggedRegistry, Tags.of("k", "v"))) {
      // when / then
      assertThatThrownBy(() -> new MeteredObjectStore(backing, taggedRegistry, Tags.of("k", "v")))
          .isInstanceOf(IllegalStateException.class);
      assertThat(taggedRegistry.find(INFLIGHT.getName()).gauges())
          .hasSize(Operation.values().length);
    }
  }

  @Test
  void shouldAllowOnlyOneConcurrentConstructorWithSameTags() throws Exception {
    // given
    store.close();
    final var ready = new CountDownLatch(4);
    final var start = new CountDownLatch(1);
    final var winners = new ArrayList<MeteredObjectStore>();
    final var failures = new ArrayList<Throwable>();

    try (final var executor = Executors.newFixedThreadPool(4)) {
      final var tasks = new ArrayList<Future<?>>();
      for (int i = 0; i < 4; i++) {
        tasks.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  try {
                    final var created = new MeteredObjectStore(backing, registry);
                    synchronized (winners) {
                      winners.add(created);
                    }
                  } catch (final IllegalStateException e) {
                    synchronized (failures) {
                      failures.add(e);
                    }
                  }
                  return null;
                }));
      }
      ready.await();
      start.countDown();
      for (final var task : tasks) {
        task.get();
      }
    }

    // then
    try {
      assertThat(winners).hasSize(1);
      assertThat(failures).hasSize(3);
      assertThat(registry.find(INFLIGHT.getName()).gauges()).hasSize(Operation.values().length);
    } finally {
      winners.forEach(MeteredObjectStore::close);
    }
  }

  @Test
  void shouldRejectSecondStoreWithSameTagsOnSameRegistry() {
    // when / then
    assertThatThrownBy(() -> new MeteredObjectStore(backing, registry))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldKeepMetersOfStoresWithDistinctTagsSeparate() {
    // given
    try (final var first = new MeteredObjectStore(backing, registry, Tags.of("store", "first"));
        final var second = new MeteredObjectStore(backing, registry, Tags.of("store", "second"))) {
      first.put(key, new byte[] {1});
      second.put(key, new byte[] {1, 2});

      // when
      first.close();

      // then
      assertThat(registry.find(REQUEST_DURATION.getName()).tag("store", "first").meters())
          .isEmpty();
      assertThat(
              registry.find(BYTES_TRANSFERRED.getName()).tag("store", "second").counter().count())
          .isEqualTo(2);
      assertThat(registry.find(INFLIGHT.getName()).tag("store", "second").gauges())
          .hasSize(Operation.values().length);
    }
  }

  @Test
  void shouldRemoveMetersOnClose() {
    // given
    store.put(key, new byte[] {1});
    store.get(key);
    assertThat(registry.getMeters()).isNotEmpty();

    // when
    store.close();

    // then
    assertThat(registry.getMeters()).isEmpty();
  }

  private long requests(final Operation operation, final Outcome outcome) {
    final var timer =
        registry
            .find(REQUEST_DURATION.getName())
            .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
            .tag(MetricKeyName.OUTCOME.asString(), outcome.getValue())
            .timer();
    return timer == null ? 0 : timer.count();
  }

  private double bytes(final Operation operation, final Direction direction) {
    final var counter =
        registry
            .find(BYTES_TRANSFERRED.getName())
            .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
            .tag(MetricKeyName.DIRECTION.asString(), direction.getValue())
            .counter();
    return counter == null ? 0 : counter.count();
  }

  private double inflight(final Operation operation) {
    final var gauge =
        registry
            .find(INFLIGHT.getName())
            .tag(MetricKeyName.OPERATION.asString(), operation.getValue())
            .gauge();
    return gauge == null ? 0 : gauge.value();
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static io.camunda.zeebe.backup.common.TracingObjectStore.BYTES;
import static io.camunda.zeebe.backup.common.TracingObjectStore.COUNT;
import static io.camunda.zeebe.backup.common.TracingObjectStore.FOUND;
import static io.camunda.zeebe.backup.common.TracingObjectStore.KEY;
import static io.camunda.zeebe.backup.common.TracingObjectStore.OPERATION;
import static io.camunda.zeebe.backup.common.TracingObjectStore.PREFIX;
import static io.camunda.zeebe.backup.common.TracingObjectStore.RANGE_LENGTH;
import static io.camunda.zeebe.backup.common.TracingObjectStore.RANGE_OFFSET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("GlobalOpenTelemetry")
final class TracingObjectStoreTest {

  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

  private final InMemoryObjectStore backing = new InMemoryObjectStore();
  private final String key = "objects/" + UUID.randomUUID();

  @Test
  void shouldTraceBatchDeleteWithCountInsteadOfKeys() {
    // when
    traced(backing).delete(List.of(key, "other"));

    // then
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.delete_batch");
    assertThat(span.getAttributes().get(COUNT)).isEqualTo(2L);
    assertThat(span.getAttributes().get(KEY)).isNull();
  }

  @Test
  void shouldPropagateBatchDeleteFailureWithoutTracingItsKeys() {
    // given
    final var failure = new IllegalStateException("Failed to delete " + key);
    final var store =
        traced(
            new ForwardingObjectStore(backing) {
              @Override
              public void delete(final Collection<String> keys) {
                throw failure;
              }
            });

    // when
    assertThatThrownBy(() -> store.delete(List.of(key, "other"))).isSameAs(failure);

    // then
    final var span = onlySpan();
    assertThat(span.getAttributes().get(COUNT)).isEqualTo(2L);
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(span.getStatus().getDescription()).isEmpty();
    assertThat(span.getEvents()).isEmpty();
  }

  @Test
  void shouldCreateClientSpanWithRequestAttributes() {
    // given
    final var store = traced(backing);
    backing.put(key, new byte[] {1, 2, 3});

    // when
    store.get(key);

    // then
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.get");
    assertThat(span.getKind()).isEqualTo(SpanKind.CLIENT);
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    assertThat(span.getAttributes().get(OPERATION)).isEqualTo("get");
    assertThat(span.getAttributes().get(KEY)).isEqualTo(key);
    assertThat(span.getAttributes().get(FOUND)).isTrue();
    assertThat(span.getAttributes().get(BYTES)).isEqualTo(3L);
  }

  @Test
  void shouldRecordRangeAttributesAndMissingObject() {
    // given
    final var store = traced(backing);

    // when
    store.getRange(key, 7, 11);

    // then
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.get_range");
    assertThat(span.getAttributes().get(RANGE_OFFSET)).isEqualTo(7L);
    assertThat(span.getAttributes().get(RANGE_LENGTH)).isEqualTo(11L);
    assertThat(span.getAttributes().get(FOUND)).isFalse();
    assertThat(span.getAttributes().get(BYTES)).isNull();
  }

  @Test
  void shouldRecordListedCount() {
    // given
    final var store = traced(backing);
    backing.put(key, new byte[0]);

    // when
    store.list("objects/", null, 10);

    // then
    final var span = onlySpan();
    assertThat(span.getAttributes().get(PREFIX)).isEqualTo("objects/");
    assertThat(span.getAttributes().get(COUNT)).isEqualTo(1L);
  }

  @Test
  void shouldMakeSpanCurrentAsChildOfCallerSpan() {
    // given
    final var current = new AtomicReference<SpanContext>();
    final var store =
        traced(
            new ForwardingObjectStore(backing) {
              @Override
              public void delete(final String key) {
                current.set(Span.current().getSpanContext());
                super.delete(key);
              }
            });
    final var parent = OTEL.getOpenTelemetry().getTracer("test").spanBuilder("parent").startSpan();

    // when
    try (final var ignored = parent.makeCurrent()) {
      store.delete(key);
    } finally {
      parent.end();
    }

    // then
    final var span =
        OTEL.getSpans().stream()
            .filter(s -> s.getName().equals("objectstore.delete"))
            .findFirst()
            .orElseThrow();
    assertThat(span.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
    assertThat(span.getTraceId()).isEqualTo(parent.getSpanContext().getTraceId());
    assertThat(current.get()).isEqualTo(span.getSpanContext());
  }

  @Test
  void shouldRecordExceptionAndErrorStatusOnFailure() {
    // given
    final var store = traced(backing);

    // when
    assertThatThrownBy(() -> store.put("/invalid", new byte[3]))
        .isInstanceOf(IllegalArgumentException.class);

    // then
    final var span = onlySpan();
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(span.getEvents()).anyMatch(event -> event.getName().equals("exception"));
    assertThat(span.getAttributes().get(BYTES)).isEqualTo(3L);
  }

  @Test
  void shouldKeepFileSizesOnFailedWrites(@TempDir final Path dir) throws IOException {
    // given
    final var store = traced(backing);
    final var source = Files.write(dir.resolve("segment"), new byte[42]);

    // when
    assertThatThrownBy(() -> store.putFile("/invalid", source))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.putStagedFile("/invalid", source))
        .isInstanceOf(IllegalArgumentException.class);

    // then
    assertThat(OTEL.getSpans())
        .hasSize(2)
        .allSatisfy(span -> assertThat(span.getAttributes().get(BYTES)).isEqualTo(42L));
  }

  @Test
  void shouldRecordReplicationSampleAndPartitionTags() {
    // given
    final var store =
        new TracingObjectStore(
            backing, OTEL.getOpenTelemetry(), new PartitionId("tenant", 3), "log-uploader");

    // when
    store.awaitReplication(List.of(key, "other"));

    // then
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.await_replication");
    assertThat(span.getAttributes().get(COUNT)).isEqualTo(2L);
    assertThat(span.getAttributes().get(KEY)).isEqualTo(key);
    assertThat(span.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
        .isEqualTo(3L);
    assertThat(span.getAttributes().get(AttributeKey.stringKey("camunda.physical_tenant.id")))
        .isEqualTo("tenant");
    assertThat(span.getAttributes().get(AttributeKey.stringKey("camunda.backup.component")))
        .isEqualTo("log-uploader");
  }

  @Test
  void shouldKeepStreamSpanOpenUntilClosedWithoutLeakingContext() throws IOException {
    // given
    final var store = traced(backing);
    backing.put(key, new byte[] {1, 2, 3, 4, 5});

    // when
    final var stream = store.openRange(key, 1, 3).orElseThrow();
    final boolean contextLeaked = Span.current().getSpanContext().isValid();
    final int spansWhileOpen = OTEL.getSpans().size();
    final var content = stream.readAllBytes();
    stream.close();
    stream.close();

    // then
    assertThat(content).containsExactly(2, 3, 4);
    assertThat(contextLeaked).isFalse();
    assertThat(spansWhileOpen).isZero();
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.open_range");
    assertThat(span.getAttributes().get(FOUND)).isTrue();
    assertThat(span.getAttributes().get(BYTES)).isEqualTo(3L);
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
  }

  @Test
  void shouldEndStreamSpanImmediatelyWhenObjectIsMissing() {
    // given
    final var store = traced(backing);

    // when
    final var stream = store.openStream(key);

    // then
    assertThat(stream).isEmpty();
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.open_stream");
    assertThat(span.getAttributes().get(FOUND)).isFalse();
  }

  @Test
  void shouldRecordStreamReadFailure() throws IOException {
    // given
    final var store =
        traced(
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
            });

    // when
    try (final var stream = store.openStream(key).orElseThrow()) {
      assertThatThrownBy(stream::read).isInstanceOf(IOException.class);
    }

    // then
    final var span = onlySpan();
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(span.getEvents()).anyMatch(event -> event.getName().equals("exception"));
  }

  @Test
  void shouldRecordStreamSkipFailure() throws IOException {
    // given
    final var store =
        traced(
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
            });

    // when
    try (final var stream = store.openStream(key).orElseThrow()) {
      assertThatThrownBy(() -> stream.skip(1)).isInstanceOf(IOException.class);
    }

    // then
    assertThat(onlySpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
  }

  @Test
  void shouldEndStreamSpanWhenOpeningFails() {
    // given
    final var store =
        traced(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<InputStream> openStream(final String key) {
                throw new IllegalStateException("expected");
              }
            });

    // when
    assertThatThrownBy(() -> store.openStream(key)).isInstanceOf(IllegalStateException.class);

    // then
    final var span = onlySpan();
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(Span.current().getSpanContext().isValid()).isFalse();
  }

  @Test
  void shouldRecordPutStagedFileWithDistinctOperationName(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var store = traced(backing);
    final var source = tempDir.resolve("staged.bin");
    Files.write(source, new byte[] {1, 2, 3, 4});

    // when
    store.putStagedFile(key, source);

    // then
    final var span = onlySpan();
    assertThat(span.getName()).isEqualTo("objectstore.put_staged_file");
    assertThat(span.getAttributes().get(OPERATION)).isEqualTo("put_staged_file");
    assertThat(span.getAttributes().get(KEY)).isEqualTo(key);
    assertThat(span.getAttributes().get(BYTES)).isEqualTo(4L);
  }

  private ObjectStore traced(final ObjectStore delegate) {
    return TracingObjectStore.layer(OTEL.getOpenTelemetry()).wrap(delegate);
  }

  private SpanData onlySpan() {
    assertThat(OTEL.getSpans()).hasSize(1);
    return OTEL.getSpans().getFirst();
  }
}

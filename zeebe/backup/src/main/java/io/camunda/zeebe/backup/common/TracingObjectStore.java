/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.api.StoredObject;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Creates one {@link SpanKind#CLIENT} span named {@code objectstore.<operation>} per request to the
 * wrapped {@link ObjectStore}. The span is current while the request runs, so spans created by the
 * store's client become its children, and records thrown exceptions as errors.
 *
 * <p>Streaming reads keep their span open until the returned stream is closed, record the bytes
 * read and any read failure, but do not keep the span current while the caller reads.
 */
public final class TracingObjectStore extends ForwardingObjectStore {

  static final String INSTRUMENTATION_SCOPE_NAME = "io.camunda.zeebe.backup";
  static final String SPAN_NAME_PREFIX = "objectstore.";
  static final AttributeKey<String> OPERATION = AttributeKey.stringKey("object_store.operation");
  static final AttributeKey<String> KEY = AttributeKey.stringKey("object_store.key");
  static final AttributeKey<String> PREFIX = AttributeKey.stringKey("object_store.prefix");
  static final AttributeKey<Long> RANGE_OFFSET = AttributeKey.longKey("object_store.range.offset");
  static final AttributeKey<Long> RANGE_LENGTH = AttributeKey.longKey("object_store.range.length");
  static final AttributeKey<Long> BYTES = AttributeKey.longKey("object_store.bytes");
  static final AttributeKey<Boolean> FOUND = AttributeKey.booleanKey("object_store.found");
  static final AttributeKey<Long> COUNT = AttributeKey.longKey("object_store.count");

  private final Tracer tracer;
  private final Attributes attributes;

  public TracingObjectStore(final ObjectStore delegate, final OpenTelemetry openTelemetry) {
    this(delegate, openTelemetry, Attributes.empty());
  }

  public TracingObjectStore(
      final ObjectStore delegate,
      final OpenTelemetry openTelemetry,
      final PartitionId partition,
      final String component) {
    this(
        delegate,
        openTelemetry,
        Attributes.builder()
            .put("camunda.partition.id", (long) partition.number())
            .put("camunda.physical_tenant.id", partition.group())
            .put("camunda.backup.component", component)
            .build());
  }

  private TracingObjectStore(
      final ObjectStore delegate, final OpenTelemetry openTelemetry, final Attributes attributes) {
    super(delegate);
    this.attributes = attributes;
    tracer =
        Objects.requireNonNull(openTelemetry, "openTelemetry")
            .getTracer(INSTRUMENTATION_SCOPE_NAME);
  }

  /** Returns a layer tracing every store it wraps with the given {@code openTelemetry}. */
  public static ObjectStoreLayer layer(final OpenTelemetry openTelemetry) {
    Objects.requireNonNull(openTelemetry, "openTelemetry");
    return delegate -> new TracingObjectStore(delegate, openTelemetry);
  }

  @Override
  public void put(final String key, final byte[] content) {
    final var span = startSpan("put", KEY, key);
    inSpan(
        span,
        () -> {
          span.setAttribute(BYTES, (long) content.length);
          super.put(key, content);
        });
  }

  @Override
  public void putFile(final String key, final Path file) {
    final var span = startSpan("put_file", KEY, key);
    inSpan(
        span,
        () -> {
          setFileBytes(span, file);
          super.putFile(key, file);
        });
  }

  @Override
  public void putStagedFile(final String key, final Path file) {
    final var span = startSpan("put_staged_file", KEY, key);
    inSpan(
        span,
        () -> {
          setFileBytes(span, file);
          super.putStagedFile(key, file);
        });
  }

  @Override
  public Optional<byte[]> get(final String key) {
    final var span = startSpan("get", KEY, key);
    return inSpan(span, () -> withFoundBytes(span, super.get(key)));
  }

  @Override
  public boolean getToFile(final String key, final Path target) {
    final var span = startSpan("get_to_file", KEY, key);
    return inSpan(
        span,
        () -> {
          final boolean found = super.getToFile(key, target);
          span.setAttribute(FOUND, found);
          if (found) {
            setFileBytes(span, target);
          }
          return found;
        });
  }

  @Override
  public Optional<InputStream> openStream(final String key) {
    final var span = startSpan("open_stream", KEY, key);
    return inStreamSpan(span, () -> super.openStream(key));
  }

  @Override
  public Optional<byte[]> getRange(final String key, final long offset, final int length) {
    final var span = startRangeSpan("get_range", key, offset, length);
    return inSpan(span, () -> withFoundBytes(span, super.getRange(key, offset, length)));
  }

  @Override
  public Optional<InputStream> openRange(final String key, final long offset, final long length) {
    final var span = startRangeSpan("open_range", key, offset, length);
    return inStreamSpan(span, () -> super.openRange(key, offset, length));
  }

  @Override
  public Optional<StoredObject> head(final String key) {
    final var span = startSpan("head", KEY, key);
    return inSpan(
        span,
        () -> {
          final var result = super.head(key);
          span.setAttribute(FOUND, result.isPresent());
          result.ifPresent(object -> span.setAttribute(BYTES, object.size()));
          return result;
        });
  }

  @Override
  public List<StoredObject> list(
      final String prefix, final @Nullable String startAfter, final int limit) {
    final var span = startSpan("list", PREFIX, prefix);
    return inSpan(
        span,
        () -> {
          final var result = super.list(prefix, startAfter, limit);
          span.setAttribute(COUNT, (long) result.size());
          return result;
        });
  }

  @Override
  public void delete(final String key) {
    final var span = startSpan("delete", KEY, key);
    inSpan(span, () -> super.delete(key));
  }

  @Override
  public void delete(final Collection<String> keys) {
    final var span = startSpan("delete_batch");
    if (span.isRecording() && keys != null) {
      span.setAttribute(COUNT, (long) keys.size());
    }
    try (final Scope ignored = span.makeCurrent()) {
      super.delete(keys);
    } catch (final RuntimeException | Error e) {
      // Partial-delete exceptions can include individual keys. Keep this span count-only.
      span.setStatus(StatusCode.ERROR);
      throw e;
    } finally {
      span.end();
    }
  }

  @Override
  public void deletePrefix(final String prefix) {
    final var span = startSpan("delete_prefix", PREFIX, prefix);
    inSpan(span, () -> super.deletePrefix(prefix));
  }

  @Override
  public void awaitReplication(final Collection<String> keys) {
    final var span = startSpan("await_replication");
    if (span.isRecording() && keys != null) {
      final long count = keys.size();
      span.setAttribute(COUNT, count);
      if (count > 0) {
        span.setAttribute(KEY, keys.iterator().next());
      }
    }
    inSpan(span, () -> super.awaitReplication(keys));
  }

  private Span startSpan(final String operation) {
    return tracer
        .spanBuilder(SPAN_NAME_PREFIX + operation)
        .setSpanKind(SpanKind.CLIENT)
        .setAllAttributes(attributes)
        .setAttribute(OPERATION, operation)
        .startSpan();
  }

  private Span startSpan(
      final String operation, final AttributeKey<String> target, final String value) {
    final var span = startSpan(operation);
    span.setAttribute(target, value);
    return span;
  }

  private Span startRangeSpan(
      final String operation, final String key, final long offset, final long length) {
    final var span = startSpan(operation, KEY, key);
    span.setAttribute(RANGE_OFFSET, offset);
    span.setAttribute(RANGE_LENGTH, length);
    return span;
  }

  private static <T> T inSpan(final Span span, final Supplier<T> call) {
    try (final Scope ignored = span.makeCurrent()) {
      return call.get();
    } catch (final RuntimeException | Error e) {
      recordFailure(span, e);
      throw e;
    } finally {
      span.end();
    }
  }

  private static void inSpan(final Span span, final Runnable call) {
    try (final Scope ignored = span.makeCurrent()) {
      call.run();
    } catch (final RuntimeException | Error e) {
      recordFailure(span, e);
      throw e;
    } finally {
      span.end();
    }
  }

  /** Opens the stream with the span current, then hands the span's end over to the stream. */
  private static Optional<InputStream> inStreamSpan(
      final Span span, final Supplier<Optional<InputStream>> open) {
    final Optional<InputStream> stream;
    try (final Scope ignored = span.makeCurrent()) {
      stream = open.get();
    } catch (final RuntimeException | Error e) {
      recordFailure(span, e);
      span.end();
      throw e;
    }
    span.setAttribute(FOUND, stream.isPresent());
    if (stream.isEmpty()) {
      span.end();
      return stream;
    }
    return Optional.of(new TracingInputStream(stream.get(), span));
  }

  private static Optional<byte[]> withFoundBytes(final Span span, final Optional<byte[]> result) {
    span.setAttribute(FOUND, result.isPresent());
    result.ifPresent(bytes -> span.setAttribute(BYTES, (long) bytes.length));
    return result;
  }

  private static void setFileBytes(final Span span, final Path file) {
    if (!span.isRecording()) {
      return;
    }
    try {
      span.setAttribute(BYTES, Files.size(file));
    } catch (final IOException ignored) {
      // Size is best-effort; let the transfer report any file error.
    }
  }

  private static void recordFailure(final Span span, final Throwable error) {
    span.recordException(error);
    span.setStatus(StatusCode.ERROR);
  }

  /** Counts bytes read, records read failures, and ends the span once, on the first close. */
  private static final class TracingInputStream extends FilterInputStream {

    private final Span span;
    private final AtomicLong bytesRead = new AtomicLong();
    private final AtomicBoolean ended = new AtomicBoolean();

    private TracingInputStream(final InputStream in, final Span span) {
      super(in);
      this.span = span;
    }

    @Override
    public int read() throws IOException {
      try {
        final int value = super.read();
        if (value >= 0) {
          bytesRead.incrementAndGet();
        }
        return value;
      } catch (final IOException | RuntimeException e) {
        recordFailure(span, e);
        throw e;
      }
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      try {
        final int count = super.read(b, off, len);
        if (count > 0) {
          bytesRead.addAndGet(count);
        }
        return count;
      } catch (final IOException | RuntimeException e) {
        recordFailure(span, e);
        throw e;
      }
    }

    @Override
    public long skip(final long n) throws IOException {
      try {
        return super.skip(n);
      } catch (final IOException | RuntimeException e) {
        recordFailure(span, e);
        throw e;
      }
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } catch (final IOException | RuntimeException e) {
        recordFailure(span, e);
        throw e;
      } finally {
        if (ended.compareAndSet(false, true)) {
          span.setAttribute(BYTES, bytesRead.get());
          span.end();
        }
      }
    }
  }
}

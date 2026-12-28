/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;

@ResourceLock("GlobalOpenTelemetry")
final class TracingBackupStoreTest {
  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();
  private final BackupStore delegate = mock(BackupStore.class);
  private final BackupStore store =
      new TracingBackupStore(delegate, OTEL.getOpenTelemetry(), "tenant");
  private final BackupIdentifierImpl id = new BackupIdentifierImpl(1, 2, 42);

  @Test
  void shouldForwardDelegateRequestLimit() {
    when(delegate.maxConcurrentObjectStoreRequests()).thenReturn(17);

    assertThat(store.maxConcurrentObjectStoreRequests()).isEqualTo(17);
  }

  @Test
  void shouldTraceManifestFailureUntilTheOriginalFutureCompletes() {
    // given
    final var backup = mock(Backup.class);
    when(backup.id()).thenReturn(id);
    final var save = new CompletableFuture<Void>();
    when(delegate.saveInProgress(backup)).thenReturn(save);
    final var parent = OTEL.getOpenTelemetry().getTracer("test").spanBuilder("parent").startSpan();

    // when
    try (final var ignored = parent.makeCurrent()) {
      assertThat(store.saveInProgress(backup)).isSameAs(save);
      assertThat(Span.current()).isSameAs(parent);
      assertThat(OTEL.getSpans()).isEmpty();
    } finally {
      parent.end();
    }
    save.completeExceptionally(new IllegalStateException("403 Forbidden"));

    // then
    final var span = OTEL.getSpans().getLast();
    assertThat(span.getName()).isEqualTo("camunda.backup.store.save_in_progress");
    assertThat(span.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
    assertThat(span.getKind()).isEqualTo(SpanKind.CLIENT);
    assertThat(span.getAttributes().get(AttributeKey.stringKey("camunda.physical_tenant.id")))
        .isEqualTo("tenant");
    assertThat(span.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
        .isEqualTo(2L);
    assertThat(span.getAttributes().get(AttributeKey.longKey("camunda.backup.id"))).isEqualTo(42L);
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(
            span.getEvents()
                .getFirst()
                .getAttributes()
                .get(AttributeKey.stringKey("exception.message")))
        .isEqualTo("403 Forbidden");
  }

  @Test
  void shouldPropagateUnsampledRootContextToDelegate() {
    // given
    try (final var provider =
        SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(InMemorySpanExporter.create()))
            .setSampler(Sampler.alwaysOff())
            .build()) {
      final var telemetry = mock(OpenTelemetry.class);
      when(telemetry.getTracer(TracingObjectStore.INSTRUMENTATION_SCOPE_NAME))
          .thenReturn(provider.get("test"));
      final var unsampled = new TracingBackupStore(delegate, telemetry, "tenant");
      when(delegate.loadBackupMetadata(2))
          .thenAnswer(
              ignored -> {
                final var context = Span.current().getSpanContext();
                assertThat(context.isValid()).isTrue();
                assertThat(context.isSampled()).isFalse();
                return CompletableFuture.completedFuture(Optional.empty());
              });

      // when
      unsampled.loadBackupMetadata(2).join();

      // then
      assertThat(Span.current().getSpanContext().isValid()).isFalse();
    }
  }

  @Test
  void shouldTraceSynchronousAndAsynchronousMetadataFailures() {
    // given
    final var data = new byte[] {1, 2, 3};
    final var failure = new IllegalStateException("503 Unavailable");
    when(delegate.storeBackupMetadata(2, data)).thenThrow(failure);
    when(delegate.loadBackupMetadata(2))
        .thenReturn(CompletableFuture.failedFuture(failure).thenApply(ignored -> Optional.empty()));

    // when
    assertThatThrownBy(() -> store.storeBackupMetadata(2, data)).isSameAs(failure);
    assertThat(store.loadBackupMetadata(2)).isCompletedExceptionally();

    // then
    assertThat(Span.current().getSpanContext().isValid()).isFalse();
    assertThat(OTEL.getSpans())
        .extracting(SpanData::getName)
        .containsExactly(
            "camunda.backup.store.store_backup_metadata",
            "camunda.backup.store.load_backup_metadata");
    assertThat(OTEL.getSpans())
        .allSatisfy(
            span -> {
              assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
              assertThat(
                      span.getEvents()
                          .getFirst()
                          .getAttributes()
                          .get(AttributeKey.stringKey("exception.type")))
                  .isEqualTo(IllegalStateException.class.getName());
              assertThat(span.getAttributes().size()).isEqualTo(2);
              assertThat(span.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
                  .isEqualTo(2L);
            });
  }

  @Test
  void shouldTraceBothListOverloadsWithoutInventingAPartition() {
    // given
    final var wildcard = mock(BackupIdentifierWildcard.class);
    when(wildcard.partitionId()).thenReturn(Optional.empty());
    when(delegate.list(wildcard)).thenReturn(CompletableFuture.completedFuture(List.of()));
    when(delegate.list(wildcard, ListOptions.all()))
        .thenReturn(CompletableFuture.completedFuture(List.of()));

    // when
    store.list(wildcard).join();
    store.list(wildcard, ListOptions.all()).join();

    // then
    assertThat(OTEL.getSpans())
        .hasSize(2)
        .allSatisfy(
            span -> {
              assertThat(span.getName()).isEqualTo("camunda.backup.store.list");
              assertThat(span.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
                  .isNull();
              assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
            });
  }
}

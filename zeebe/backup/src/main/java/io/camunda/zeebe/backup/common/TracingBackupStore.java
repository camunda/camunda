/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Traces asynchronous manifest and metadata operations, which bypass the streaming object store.
 */
public final class TracingBackupStore implements BackupStore {
  private final BackupStore delegate;
  private final Tracer tracer;
  private final String physicalTenantId;

  public TracingBackupStore(
      final BackupStore delegate,
      final OpenTelemetry openTelemetry,
      final String physicalTenantId) {
    this.delegate = delegate;
    tracer = openTelemetry.getTracer(TracingObjectStore.INSTRUMENTATION_SCOPE_NAME);
    this.physicalTenantId = physicalTenantId;
  }

  @Override
  public CompletableFuture<Void> save(final Backup backup) {
    return trace(manifest("save", backup.id()), () -> delegate.save(backup));
  }

  @Override
  public CompletableFuture<Void> saveInProgress(final Backup backup) {
    return trace(manifest("save_in_progress", backup.id()), () -> delegate.saveInProgress(backup));
  }

  @Override
  public CompletableFuture<Void> completeInProgress(final Backup backup) {
    return trace(
        manifest("complete_in_progress", backup.id()), () -> delegate.completeInProgress(backup));
  }

  @Override
  public CompletableFuture<Void> awaitManifestReplication(final BackupIdentifier id) {
    return trace(
        manifest("await_manifest_replication", id), () -> delegate.awaitManifestReplication(id));
  }

  @Override
  public CompletableFuture<BackupStatus> getStatus(final BackupIdentifier id) {
    return trace(manifest("get_status", id), () -> delegate.getStatus(id));
  }

  @Override
  public CompletableFuture<Collection<BackupStatus>> list(final BackupIdentifierWildcard wildcard) {
    return trace(listSpan(wildcard), () -> delegate.list(wildcard));
  }

  @Override
  public CompletableFuture<List<BackupStatus>> list(
      final BackupIdentifierWildcard wildcard, final ListOptions options) {
    return trace(listSpan(wildcard), () -> delegate.list(wildcard, options));
  }

  @Override
  public CompletableFuture<Void> delete(final BackupIdentifier id) {
    return trace(manifest("delete", id), () -> delegate.delete(id));
  }

  @Override
  public CompletableFuture<Backup> restore(final BackupIdentifier id, final Path targetFolder) {
    return delegate.restore(id, targetFolder);
  }

  @Override
  public CompletableFuture<BackupStatusCode> markFailed(
      final BackupIdentifier id, final String failureReason) {
    return trace(manifest("mark_failed", id), () -> delegate.markFailed(id, failureReason));
  }

  @Override
  public CompletableFuture<Void> markFailedIfInProgress(
      final BackupIdentifier id, final String failureReason) {
    return trace(
        manifest("mark_failed_if_in_progress", id),
        () -> delegate.markFailedIfInProgress(id, failureReason));
  }

  @Override
  public CompletableFuture<BackupStatusCode> markDeleted(final BackupIdentifier id) {
    return trace(manifest("mark_deleted", id), () -> delegate.markDeleted(id));
  }

  @Override
  public CompletableFuture<Void> storeBackupMetadata(final int partitionId, final byte[] content) {
    return trace(
        span("store_backup_metadata").setAttribute("camunda.partition.id", partitionId),
        () -> delegate.storeBackupMetadata(partitionId, content));
  }

  @Override
  public CompletableFuture<Optional<byte[]>> loadBackupMetadata(final int partitionId) {
    return trace(
        span("load_backup_metadata").setAttribute("camunda.partition.id", partitionId),
        () -> delegate.loadBackupMetadata(partitionId));
  }

  @Override
  public CompletableFuture<Void> verifyConnection() {
    return delegate.verifyConnection();
  }

  @Override
  public int maxConcurrentObjectStoreRequests() {
    return delegate.maxConcurrentObjectStoreRequests();
  }

  @Override
  public ObjectStore objectStore() {
    return delegate.objectStore();
  }

  @Override
  public ObjectStore objectStore(final ObjectStoreLayer innerLayer) {
    return delegate.objectStore(innerLayer);
  }

  @Override
  public CompletableFuture<Void> closeAsync() {
    return delegate.closeAsync();
  }

  private SpanBuilder span(final String operation) {
    return tracer
        .spanBuilder("camunda.backup.store." + operation)
        .setSpanKind(SpanKind.CLIENT)
        .setAttribute("camunda.physical_tenant.id", physicalTenantId);
  }

  private SpanBuilder manifest(final String operation, final BackupIdentifier id) {
    return span(operation)
        .setAttribute("camunda.partition.id", id.partitionId())
        .setAttribute("camunda.backup.id", id.checkpointId());
  }

  private SpanBuilder listSpan(final BackupIdentifierWildcard wildcard) {
    final var builder = span("list");
    wildcard
        .partitionId()
        .ifPresent(id -> builder.setAttribute("camunda.partition.id", id.longValue()));
    return builder;
  }

  private static <T> CompletableFuture<T> trace(
      final SpanBuilder builder, final Supplier<CompletableFuture<T>> operation) {
    final var span = builder.startSpan();
    try (final var ignored = span.makeCurrent()) {
      final var result = operation.get();
      if (span.isRecording()) {
        // Observe the original future without changing cancellation or exception semantics.
        result.whenComplete((value, error) -> finish(span, error));
      }
      return result;
    } catch (final RuntimeException | Error error) {
      finish(span, error);
      throw error;
    }
  }

  private static void finish(final Span span, final @Nullable Throwable error) {
    if (error != null) {
      span.recordException(FuturesUtil.unwrapCompletionException(error));
      span.setStatus(StatusCode.ERROR);
    }
    span.end();
  }
}

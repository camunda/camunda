/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Integration boundary providing {@link BackupService} with the streaming backup format gate,
 * active history identity, and lazily resolved {@link StreamingBackupCoordinator}.
 *
 * @param formatGate policy deciding whether newly created backups use the streaming backup layout
 * @param onDemand whether streaming backups use a snapshot reserved for each checkpoint
 * @param historySupplier active history identity used to stamp {@code clusterId}/{@code tenantId}
 *     metadata
 * @param coordinatorSupplier resolves the active coordinator, or {@code null} while streaming
 *     backups are unavailable
 * @param onClose best-effort cleanup of scoped meters and resources on partition close, returning a
 *     future that completes once no background task uses them anymore
 */
public record StreamingBackupSupport(
    BackupFormatGate formatGate,
    boolean onDemand,
    HistorySupplier historySupplier,
    Supplier<@Nullable StreamingBackupCoordinator> coordinatorSupplier,
    Supplier<CompletableFuture<Void>> onClose) {

  public StreamingBackupSupport(
      final BackupFormatGate formatGate,
      final HistorySupplier historySupplier,
      final Supplier<@Nullable StreamingBackupCoordinator> coordinatorSupplier,
      final Supplier<CompletableFuture<Void>> onClose) {
    this(formatGate, false, historySupplier, coordinatorSupplier, onClose);
  }

  public StreamingBackupSupport {
    Objects.requireNonNull(formatGate, "formatGate");
    Objects.requireNonNull(historySupplier, "historySupplier");
    Objects.requireNonNull(coordinatorSupplier, "coordinatorSupplier");
    Objects.requireNonNull(onClose, "onClose");
  }

  /** Disabled streaming support selecting legacy backup behavior everywhere. */
  public static StreamingBackupSupport disabled() {
    return new StreamingBackupSupport(
        BackupFormatGate.alwaysLegacy(),
        Optional::empty,
        () -> null,
        () -> CompletableFuture.completedFuture(null));
  }

  /** Returns the active streaming backup coordinator when streaming layout is enabled. */
  public @Nullable StreamingBackupCoordinator coordinator() {
    return coordinatorSupplier.get();
  }

  /**
   * Releases the scoped resources; the returned future completes, never exceptionally, once no
   * background task uses them anymore.
   */
  public CompletableFuture<Void> closeAsync() {
    final CompletableFuture<Void> closed;
    try {
      closed = onClose.get();
    } catch (final RuntimeException ignored) {
      // Best-effort cleanup of scoped meters/resources on partition close.
      return CompletableFuture.completedFuture(null);
    }
    return closed.exceptionally(ignored -> null);
  }
}

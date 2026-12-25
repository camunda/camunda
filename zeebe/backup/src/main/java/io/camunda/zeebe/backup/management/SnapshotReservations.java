/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Keeps a snapshot reserved while a backup store operation reads its files.
 *
 * <p>Deliberately not actor-scoped: the reservation is released on the thread that completes the
 * store operation, so it is released even when the backup service actor closed in the meantime.
 */
final class SnapshotReservations {

  private SnapshotReservations() {}

  /**
   * Runs the operation and releases the reservation once the operation's future completes, or right
   * away if starting the operation throws.
   */
  static <T> CompletableFuture<T> holdWhile(
      final Optional<SnapshotReservation> reservation,
      final Supplier<CompletableFuture<T>> operation) {
    final CompletableFuture<T> running;
    try {
      running = operation.get();
    } catch (final RuntimeException e) {
      reservation.ifPresent(SnapshotReservation::release);
      return CompletableFuture.failedFuture(e);
    }
    running.whenComplete((ignored, error) -> reservation.ifPresent(SnapshotReservation::release));
    return running;
  }
}

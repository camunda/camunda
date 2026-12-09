/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Backup store state of one partition on this broker that outlives each role's {@link
 * PartitionScopedBackupStore} handle.
 *
 * <ul>
 *   <li>Tracks in-flight saves, which read the partition's local files, so a destructive partition
 *       leave can wait for them before deleting the partition directory, while role changes never
 *       wait.
 *   <li>Serializes backup metadata writes of all handles and fences handles superseded by a newer
 *       one: a write starts only after the previous one finished and is skipped if a newer handle
 *       was opened meanwhile, so a write of a former leader can never overwrite a later one.
 * </ul>
 */
final class PartitionBackupCoordinator {

  private final Set<CompletableFuture<Void>> inFlightSaves = ConcurrentHashMap.newKeySet();
  private final Object lock = new Object();

  // guarded by lock
  private long currentGeneration;
  private CompletableFuture<Void> lastMetadataWrite = CompletableFuture.completedFuture(null);

  /** Supersedes all previously opened handles; returns the generation of the new handle. */
  long openHandle() {
    synchronized (lock) {
      return ++currentGeneration;
    }
  }

  CompletableFuture<Void> trackSave(final Supplier<CompletableFuture<Void>> save) {
    final var running = save.get();
    inFlightSaves.add(running);
    running.whenComplete((ignored, error) -> inFlightSaves.remove(running));
    // a caller cancelling its future must not end the tracking while the store still reads files
    return running.copy();
  }

  /** Completes once every save started before this call has finished, successfully or not. */
  CompletableFuture<Void> awaitSaves() {
    return CompletableFuture.allOf(inFlightSaves.toArray(CompletableFuture[]::new))
        .handle((ignored, error) -> null);
  }

  CompletableFuture<Void> storeMetadata(
      final long handleGeneration, final Supplier<CompletableFuture<Void>> write) {
    final var thisWrite = new CompletableFuture<Void>();
    final CompletableFuture<Void> previousWrite;
    synchronized (lock) {
      previousWrite = lastMetadataWrite;
      lastMetadataWrite = thisWrite;
    }
    previousWrite.whenComplete(
        (ignored, previousError) ->
            startMetadataWrite(handleGeneration, write)
                .whenComplete(
                    (done, error) -> {
                      if (error != null) {
                        thisWrite.completeExceptionally(error);
                      } else {
                        thisWrite.complete(null);
                      }
                    }));
    return thisWrite.copy();
  }

  private CompletableFuture<Void> startMetadataWrite(
      final long handleGeneration, final Supplier<CompletableFuture<Void>> write) {
    synchronized (lock) {
      if (handleGeneration != currentGeneration) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("Backup store handle is closed"));
      }
    }
    try {
      return write.get();
    } catch (final RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }
}

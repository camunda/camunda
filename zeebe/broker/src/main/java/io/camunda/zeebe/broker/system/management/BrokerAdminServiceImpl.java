/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.management;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.partitioning.PartitionAdminAccess;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.system.management.PartitionStatus.ClockStatus;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.ActorFutureCollector;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.util.health.HealthReport;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;

/**
 * A service that exposes interface to control some of the core functionalities of the broker such
 * as * Pause stream processing * Force take a snapshot
 *
 * <p>This is intended to be used only by advanced users
 */
public final class BrokerAdminServiceImpl extends Actor implements BrokerAdminService {

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;
  private static final Duration DEFAULT_PARTITION_STATUS_TIMEOUT = Duration.ofSeconds(5);
  private final Supplier<PartitionManager> partitionManager;
  private final Duration partitionStatusTimeout;

  public BrokerAdminServiceImpl(final Supplier<PartitionManager> partitionManager) {
    this(partitionManager, DEFAULT_PARTITION_STATUS_TIMEOUT);
  }

  BrokerAdminServiceImpl(
      final Supplier<PartitionManager> partitionManager, final Duration partitionStatusTimeout) {
    this.partitionManager = partitionManager;
    this.partitionStatusTimeout = partitionStatusTimeout;
  }

  private Collection<ZeebePartition> zeebePartitions() {
    final var currentPartitionManager = partitionManager.get();
    return currentPartitionManager == null
        ? List.of()
        : currentPartitionManager.getZeebePartitions();
  }

  @Override
  public void pauseStreamProcessing() {
    actor.call(this::pauseStreamProcessingOnAllPartitions);
  }

  @Override
  public void resumeStreamProcessing() {
    actor.call(this::resumeStreamProcessingOnAllPartitions);
  }

  @Override
  public void pauseExporting() {
    throw exportingControlRemoved();
  }

  @Override
  public void softPauseExporting() {
    throw exportingControlRemoved();
  }

  @Override
  public void resumeExporting() {
    throw exportingControlRemoved();
  }

  @Override
  public void takeSnapshot() {
    actor.call(this::takeSnapshotOnAllPartitions);
  }

  @Override
  public CompletableFuture<Void> restartExporter(
      final String exporterId, final Map<String, Object> args) {
    final var currentPartitionManager = partitionManager.get();
    if (currentPartitionManager == null) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("The partitions haven't started yet"));
    }
    return currentPartitionManager.restartExporter(exporterId, args).toCompletableFuture();
  }

  @Override
  public Map<Integer, PartitionStatus> getPartitionStatus() {
    final Map<Integer, CompletableFuture<PartitionStatus>> statuses = new LinkedHashMap<>();
    for (final var partition : zeebePartitions()) {
      final var status = new CompletableFuture<PartitionStatus>();
      actor.call(() -> getPartitionStatus(partition, status));
      statuses.put(partition.getPartitionId(), status);
    }

    final long deadline = System.nanoTime() + partitionStatusTimeout.toNanos();
    final Map<Integer, PartitionStatus> partitionStatuses = new LinkedHashMap<>();
    statuses.forEach(
        (partitionId, status) ->
            partitionStatuses.put(partitionId, awaitStatus(partitionId, status, deadline)));
    return partitionStatuses;
  }

  /** Returns an unknown status if the given one fails or is not available before the deadline. */
  private PartitionStatus awaitStatus(
      final int partitionId, final CompletableFuture<PartitionStatus> status, final long deadline) {
    try {
      return status.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (final TimeoutException e) {
      LOG.warn("Partition {} did not report its status in time", partitionId);
      return PartitionStatus.unknown(
          "The partition did not respond within %d ms"
              .formatted(partitionStatusTimeout.toMillis()));
    } catch (final ExecutionException e) {
      LOG.warn("Failed to query the status of partition {}", partitionId, e.getCause());
      return PartitionStatus.unknown(e.getCause().toString());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return PartitionStatus.unknown("Interrupted while waiting for the partition");
    }
  }

  private static UnsupportedOperationException exportingControlRemoved() {
    return new UnsupportedOperationException(
        "This operation is no longer supported. Use the /actuator/exporting endpoint, or the"
            + " /v2/exporting and /cluster/v2/exporting REST endpoints instead");
  }

  private void getPartitionStatus(
      final ZeebePartition partition, final CompletableFuture<PartitionStatus> partitionStatus) {
    final var currentRoleFuture = partition.getCurrentRole();
    final var streamProcessorFuture = partition.getStreamProcessor();
    final var exporterDirectorFuture = partition.getExporterDirector();
    actor.runOnCompletion(
        List.of((ActorFuture) streamProcessorFuture, (ActorFuture) exporterDirectorFuture),
        error -> {
          if (error != null) {
            partitionStatus.completeExceptionally(error);
            return;
          }
          final var role = currentRoleFuture.join();
          final var streamProcessor = streamProcessorFuture.join();
          final var exporterDirector = exporterDirectorFuture.join();

          if (streamProcessor.isEmpty()) {
            partitionStatus.completeExceptionally(
                new IllegalStateException(
                    "No streamProcessor found for partition: %d."
                        .formatted(partition.getPartitionId())));
          } else if (exporterDirector.isEmpty()) {
            partitionStatus.completeExceptionally(
                new IllegalStateException(
                    "No exporter found for partition: %d .".formatted(partition.getPartitionId())));
          } else {
            getPartitionStatus(
                role, partition, streamProcessor.get(), exporterDirector.get(), partitionStatus);
          }
        });
  }

  private Map<Integer, HealthReport> getPartitionHealth() {
    return zeebePartitions().stream()
        .collect(Collectors.toMap(ZeebePartition::getPartitionId, ZeebePartition::getHealthReport));
  }

  private void getPartitionStatus(
      final Role role,
      final ZeebePartition partition,
      final StreamProcessor streamProcessor,
      final ExporterDirector exporterDirector,
      final CompletableFuture<PartitionStatus> partitionStatus) {

    final var positionFuture = streamProcessor.getLastProcessedPositionAsync();
    final var currentPhaseFuture = streamProcessor.getCurrentPhase();
    final var exporterPhaseFuture = exporterDirector.getPhase();
    final var exporterPositionFuture = exporterDirector.getLowestPosition();
    final var snapshotId = getSnapshotId(partition);
    final var processedPositionInSnapshot =
        snapshotId
            .map(id -> FileBasedSnapshotId.ofFileName(id).getOrThrow().getProcessedPosition())
            .orElse(null);
    final var exportedPositionInSnapshot =
        snapshotId
            .map(id -> FileBasedSnapshotId.ofFileName(id).getOrThrow().getExportedPosition())
            .orElse(null);
    final var clockFuture = streamProcessor.getClock();

    final var partitionHealth = getPartitionHealth().get(partition.getPartitionId());

    actor.runOnCompletion(
        List.of(
            (ActorFuture) positionFuture,
            (ActorFuture) currentPhaseFuture,
            (ActorFuture) exporterPhaseFuture,
            (ActorFuture) exporterPositionFuture,
            (ActorFuture) clockFuture),
        error -> {
          if (error != null) {
            partitionStatus.completeExceptionally(error);
            return;
          }
          final var processedPosition = positionFuture.join();
          final var processorPhase = currentPhaseFuture.join();
          final var exporterPhase = exporterPhaseFuture.join();
          final var exporterPosition = exporterPositionFuture.join();
          final var clock = getClockStatus(clockFuture.join());
          final var status =
              new PartitionStatus(
                  role,
                  processedPosition,
                  snapshotId.orElse(null),
                  processedPositionInSnapshot,
                  processorPhase,
                  exporterPhase,
                  exporterPosition,
                  clock,
                  HealthTree.fromHealthReport(partitionHealth),
                  exportedPositionInSnapshot);
          partitionStatus.complete(status);
        });
  }

  private ClockStatus getClockStatus(final StreamClock clock) {
    final var modification = clock.currentModification();
    return new ClockStatus(clock.instant(), modification.getClass().getSimpleName(), modification);
  }

  private Optional<String> getSnapshotId(final ZeebePartition partition) {
    return partition.getSnapshotStore().getLatestSnapshot().map(PersistedSnapshot::getId);
  }

  private ActorFuture<List<Void>> pauseStreamProcessingOnAllPartitions() {
    LOG.info("Pausing StreamProcessor on all partitions.");
    return zeebePartitions().stream()
        .map(ZeebePartition::getAdminAccess)
        .map(PartitionAdminAccess::pauseProcessing)
        .collect(new ActorFutureCollector<>(actor));
  }

  private ActorFuture<List<Void>> resumeStreamProcessingOnAllPartitions() {
    LOG.info("Resume StreamProcessor on all partitions.");
    return zeebePartitions().stream()
        .map(ZeebePartition::getAdminAccess)
        .map(PartitionAdminAccess::resumeProcessing)
        .collect(new ActorFutureCollector<>(actor));
  }

  private ActorFuture<List<Void>> takeSnapshotOnAllPartitions() {
    LOG.info("Triggering Snapshots on all partitions.");
    return zeebePartitions().stream()
        .map(ZeebePartition::getAdminAccess)
        .map(PartitionAdminAccess::takeSnapshot)
        .collect(new ActorFutureCollector<>(actor));
  }
}

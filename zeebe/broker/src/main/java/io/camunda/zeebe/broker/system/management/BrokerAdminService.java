/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.management;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

public interface BrokerAdminService {

  /** Request a partition to pause its StreamProcessor */
  void pauseStreamProcessing();

  /** Request a partition to resume its StreamProcessor */
  void resumeStreamProcessing();

  /**
   * @deprecated exporting is controlled exclusively through dynamic cluster configuration; this
   *     method always throws {@link UnsupportedOperationException}. Use the {@code
   *     /actuator/exporting} endpoint, or the {@code /v2/exporting} / {@code /cluster/v2/exporting}
   *     REST endpoints, instead.
   */
  @Deprecated
  void pauseExporting();

  /**
   * @deprecated see {@link #pauseExporting()}.
   */
  @Deprecated
  void softPauseExporting();

  /**
   * @deprecated see {@link #pauseExporting()}.
   */
  @Deprecated
  void resumeExporting();

  /**
   * Trigger a snapshot. Partition will attempt to take a snapshot instead of waiting for the
   * snapshot interval.
   */
  void takeSnapshot();

  /**
   * Restarts the exporter with new arguments, preserving its position on each partition.
   *
   * @return a future that completes when all partitions close the old exporter, or fails if the
   *     partitions haven't started or the exporter rejects the arguments
   * @see io.camunda.zeebe.broker.partitioning.PartitionManager#restartExporter(String, Map)
   */
  CompletableFuture<Void> restartExporter(String exporterId, Map<String, Object> args);

  /**
   * Returns {@link PartitionStatus} of all partitions running on this broker. A partition whose
   * status cannot be determined, or not in time, is reported as {@link PartitionStatus#UNKNOWN}
   * instead of being left out.
   *
   * @return a map of partition id and partition status
   */
  Map<Integer, PartitionStatus> getPartitionStatus();
}

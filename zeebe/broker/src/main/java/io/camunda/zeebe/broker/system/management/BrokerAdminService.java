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
   * Restarts the given exporter with the given arguments on every partition of this broker, keeping
   * its position. See {@link
   * io.camunda.zeebe.broker.partitioning.PartitionManager#restartExporter(String, Map)}.
   *
   * @return a future completed once each partition has closed its current exporter, or failed if
   *     the partitions haven't started yet, or the exporter doesn't accept the arguments
   */
  CompletableFuture<Void> restartExporter(String exporterId, Map<String, Object> args);

  /**
   * Returns {@link PartitionStatus} of all partitions running on this broker.
   *
   * @return a map of partition id and partition status
   */
  Map<Integer, PartitionStatus> getPartitionStatus();
}

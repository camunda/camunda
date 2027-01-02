/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.management;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.exporter.stream.ExporterPhase;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock.Modification;
import io.camunda.zeebe.stream.impl.StreamProcessor.Phase;
import java.time.Instant;

/**
 * The status of a partition on this broker.
 *
 * @param status {@link #UNKNOWN} if the status could not be determined, in which case only {@code
 *     reason} is set; otherwise null and not serialized
 * @param reason why the status could not be determined; otherwise null and not serialized
 */
public record PartitionStatus(
    Role role,
    Long processedPosition,
    String snapshotId,
    Long processedPositionInSnapshot,
    Phase streamProcessorPhase,
    ExporterPhase exporterPhase,
    Long exportedPosition,
    ClockStatus clock,
    HealthTree health,
    Long exportedPositionInSnapshot,
    @JsonInclude(Include.NON_NULL) String status,
    @JsonInclude(Include.NON_NULL) String reason) {

  public static final String UNKNOWN = "UNKNOWN";

  public PartitionStatus(
      final Role role,
      final Long processedPosition,
      final String snapshotId,
      final Long processedPositionInSnapshot,
      final Phase streamProcessorPhase,
      final ExporterPhase exporterPhase,
      final Long exportedPosition,
      final ClockStatus clock,
      final HealthTree health,
      final Long exportedPositionInSnapshot) {
    this(
        role,
        processedPosition,
        snapshotId,
        processedPositionInSnapshot,
        streamProcessorPhase,
        exporterPhase,
        exportedPosition,
        clock,
        health,
        exportedPositionInSnapshot,
        null,
        null);
  }

  public static PartitionStatus unknown(final String reason) {
    return new PartitionStatus(
        null, null, null, null, null, null, null, null, null, null, UNKNOWN, reason);
  }

  // without the modificationType, you need to interpret the modification based on its fields, which
  // may not always be obvious
  public record ClockStatus(Instant instant, String modificationType, Modification modification) {}
}

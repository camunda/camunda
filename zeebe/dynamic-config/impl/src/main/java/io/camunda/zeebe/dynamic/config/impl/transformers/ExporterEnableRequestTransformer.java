/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.transformers;

import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationRequestFailedException.NotFound;
import io.camunda.zeebe.dynamic.config.impl.changes.ConfigurationChangeCoordinator.ConfigurationChangeRequest;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.ExporterState.State;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.PartitionChangeOperation.PartitionEnableExporterOperation;
import io.camunda.zeebe.dynamic.config.state.PhasedChangePlan.PartitionGroupPhase;
import io.camunda.zeebe.dynamic.config.state.PhasedChangePlan.Phase;
import io.camunda.zeebe.util.Either;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Enables an exporter, either for a single physical tenant or, when none is given, for every
 * physical tenant. Like disable and delete, only partitions that have the exporter configured can
 * be enabled; if no partition has it, the request fails with {@link NotFound}. The one exception is
 * the bootstrap with {@code initializeFrom}: an exporter that does not exist on a partition yet can
 * be enabled there, initialized from an existing exporter of the same type.
 */
public final class ExporterEnableRequestTransformer implements ConfigurationChangeRequest {

  private final String exporterId;
  private final Optional<String> initializeFrom;
  private final Optional<String> physicalTenantId;

  public ExporterEnableRequestTransformer(
      final String exporterId, final Optional<String> initializeFrom) {
    this(exporterId, initializeFrom, Optional.empty());
  }

  public ExporterEnableRequestTransformer(
      final String exporterId,
      final Optional<String> initializeFrom,
      final Optional<String> physicalTenantId) {
    this.exporterId = exporterId;
    this.initializeFrom = initializeFrom;
    this.physicalTenantId = physicalTenantId;
  }

  @Override
  public Either<Exception, List<Phase>> phases(
      final CurrentClusterConfiguration clusterConfiguration) {
    if (physicalTenantId.isPresent()
        && !clusterConfiguration.hasPartitionGroup(physicalTenantId.get())) {
      return Either.left(
          new NotFound(
              "Expected to enable exporter '%s' for physical tenant '%s', but the physical tenant does not exist"
                  .formatted(exporterId, physicalTenantId.get())));
    }

    final List<String> groupIds =
        physicalTenantId
            .map(List::of)
            .orElseGet(() -> List.copyOf(clusterConfiguration.partitionGroups().keySet()));

    final Map<String, List<PartitionGroupOperation>> groupOperations = new LinkedHashMap<>();
    for (final var groupId : groupIds) {
      final var operations =
          enableOperationsFor(Objects.requireNonNull(clusterConfiguration.partitionGroup(groupId)));
      if (!operations.isEmpty()) {
        groupOperations.put(groupId, operations);
      }
    }

    if (groupOperations.isEmpty()) {
      return Either.left(
          new NotFound(
              "Expected to enable exporter '%s' for physical tenant '%s', but no matching exporters were found: it is not configured, already enabled, or cannot be initialized from the given exporter on any partition"
                  .formatted(exporterId, physicalTenantId.orElse("all tenants"))));
    }
    return Either.right(List.of(PartitionGroupPhase.sequential(groupOperations)));
  }

  private List<PartitionGroupOperation> enableOperationsFor(
      final PartitionGroupConfiguration group) {
    final List<PartitionGroupOperation> operations = new ArrayList<>();
    for (final var member : group.members().entrySet()) {
      final var memberId = member.getKey();
      for (final var partition : member.getValue().partitions().entrySet()) {
        final var partitionId = partition.getKey();
        if (!canEnable(partition.getValue().config())) {
          continue;
        }
        operations.add(
            new PartitionEnableExporterOperation(
                memberId, partitionId, exporterId, initializeFrom));
      }
    }
    return operations;
  }

  /**
   * A partition can be enabled only if the exporter is configured there and not already enabled or
   * missing its configuration, since the applier rejects those states permanently and the operation
   * would be retried forever. The {@code initializeFrom} bootstrap can add an exporter that does
   * not exist on the partition yet, so there the exporter's presence is not required, but the
   * exporter to initialize from must exist there and not be disabled.
   */
  private boolean canEnable(final DynamicPartitionConfig config) {
    final var exporters = config.exporting().exporters();
    if (initializeFrom.isPresent()) {
      // the applier also rejects initializing from an exporter the partition lacks or disabled
      final var source = exporters.get(initializeFrom.get());
      if (source == null || source.state() == State.DISABLED) {
        return false;
      }
    }

    final var exporterState = exporters.get(exporterId);
    if (exporterState == null) {
      return initializeFrom.isPresent();
    }
    return exporterState.state() != State.ENABLED
        && exporterState.state() != State.CONFIG_NOT_FOUND;
  }
}

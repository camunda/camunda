/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.DistributedTypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

/**
 * Processes a partition's completion report (COMPLETE_PARTITION): it completed the work a
 * distributed command started there. The reporting partition distributes the COMPLETE_PARTITION to
 * the distributing partition, which tracks the completion. The distributing partition's own report
 * is tracked right away.
 */
@ExcludeAuthorizationCheck
public final class CommandDistributionCompletePartitionProcessor
    implements DistributedTypedRecordProcessor<CommandDistributionRecord> {

  private static final String ERROR_PENDING_COMPLETION_NOT_FOUND =
      """
      Expected to find pending distribution or completion of distribution with key %d for \
      partition %d, but none was found.""";

  private final CommandDistributionBehavior commandDistributionBehavior;
  private final KeyGenerator keyGenerator;
  private final TypedRejectionWriter rejectionWriter;
  private final int currentPartitionId;

  public CommandDistributionCompletePartitionProcessor(
      final CommandDistributionBehavior commandDistributionBehavior,
      final KeyGenerator keyGenerator,
      final Writers writers,
      final int currentPartitionId) {
    this.commandDistributionBehavior = commandDistributionBehavior;
    this.keyGenerator = keyGenerator;
    rejectionWriter = writers.rejection();
    this.currentPartitionId = currentPartitionId;
  }

  @Override
  public void processNewCommand(final TypedRecord<CommandDistributionRecord> command) {
    final var completeRecord = command.getValue();
    final var partitionRecord =
        new CommandDistributionRecord()
            .setDistributionKey(completeRecord.getDistributionKey())
            .setPartitionId(currentPartitionId)
            .setValueType(completeRecord.getValueType())
            .setIntent(completeRecord.getIntent());
    final var distributingPartition =
        Protocol.decodePartitionId(partitionRecord.getDistributionKey());
    if (distributingPartition == currentPartitionId) {
      completePartition(command, partitionRecord);
    } else {
      commandDistributionBehavior
          .withKey(keyGenerator.nextKey())
          .unordered()
          .forPartition(distributingPartition)
          .distribute(
              ValueType.COMMAND_DISTRIBUTION,
              CommandDistributionIntent.COMPLETE_PARTITION,
              partitionRecord,
              command.getAuthInfo());
    }
  }

  @Override
  public void processDistributedCommand(final TypedRecord<CommandDistributionRecord> command) {
    completePartition(command, command.getValue());
    commandDistributionBehavior.acknowledgeCommand(command);
  }

  private void completePartition(
      final TypedRecord<CommandDistributionRecord> command,
      final CommandDistributionRecord partitionRecord) {
    final var distributionKey = partitionRecord.getDistributionKey();
    final var partitionId = partitionRecord.getPartitionId();
    final var distributionState = commandDistributionBehavior.getDistributionState();
    if (!distributionState.hasPendingPartition(distributionKey, partitionId)) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.NOT_FOUND,
          ERROR_PENDING_COMPLETION_NOT_FOUND.formatted(distributionKey, partitionId));
    } else {
      commandDistributionBehavior.onCompleteDistribution(distributionKey, partitionRecord);
    }
  }
}

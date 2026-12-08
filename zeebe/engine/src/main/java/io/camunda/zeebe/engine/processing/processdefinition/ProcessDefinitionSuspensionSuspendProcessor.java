/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.deployment.StartEventHandover;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.identity.authorization.CslTenantCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.DistributedTypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedResponseWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.distribution.DistributionQueue;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Iterator;
import org.jspecify.annotations.NullMarked;

/**
 * Suspends the process definition versions a command resolves to: a single version by key or by
 * BPMN process ID and version, or all versions by BPMN process ID only. Writes a {@link
 * ProcessIntent#SUSPENDED} event for each version that wasn't suspended yet, then one request event
 * with an outcome per resolved version, like resource deletion writes {@link
 * ProcessIntent#DRAINING} per definition.
 *
 * <p>When a version changes, the command is distributed to the other partitions in the {@link
 * DistributionQueue#DEPLOYMENT} queue, behind the deployments of these versions. The response
 * doesn't wait for the other partitions, so they accept new instances of a suspended version until
 * they have applied the distributed command.
 *
 * <p>With {@code includeProcessInstances}, the caller also needs the permissions to suspend the
 * instances and to create a batch operation, and the response carries the key of the batch
 * operation that suspends the running instances of the resolved versions that are now suspended,
 * including versions that already were, and of draining versions. The command is then always
 * distributed, and the batch operation is created once every partition applied it (see {@link
 * ProcessDefinitionSuspensionBehavior#createInstanceSuspensionBatchOperation}).
 */
@NullMarked
public final class ProcessDefinitionSuspensionSuspendProcessor
    implements DistributedTypedRecordProcessor<ProcessDefinitionSuspensionRecord> {

  private final ProcessDefinitionSuspensionBehavior behavior;
  private final KeyGenerator keyGenerator;
  private final StateWriter stateWriter;
  private final TypedResponseWriter responseWriter;
  private final SuspensionMetrics suspensionMetrics;

  public ProcessDefinitionSuspensionSuspendProcessor(
      final ProcessingState processingState,
      final KeyGenerator keyGenerator,
      final Writers writers,
      final CslAuthorizationCheck cslCheck,
      final CslTenantCheck tenantCheck,
      final CommandDistributionBehavior commandDistributionBehavior,
      final StartEventHandover startEventHandover,
      final SuspensionMetrics suspensionMetrics) {
    behavior =
        new ProcessDefinitionSuspensionBehavior(
            processingState,
            keyGenerator,
            writers,
            cslCheck,
            tenantCheck,
            commandDistributionBehavior,
            startEventHandover,
            "suspend");
    this.keyGenerator = keyGenerator;
    stateWriter = writers.state();
    responseWriter = writers.response();
    this.suspensionMetrics = suspensionMetrics;
  }

  @Override
  public void processNewCommand(final TypedRecord<ProcessDefinitionSuspensionRecord> command) {
    final var resolved = behavior.findVersions(command);
    if (resolved.isLeft()) {
      behavior.reject(command, resolved.getLeft());
      return;
    }

    final var value = command.getValue();
    if (value.isIncludeProcessInstances()) {
      final var permitted = behavior.checkInstancePermissions(command);
      if (permitted.isLeft()) {
        behavior.reject(command, permitted.getLeft());
        return;
      }
    }

    final long key = behavior.nextRequestKey(value);
    final int changedVersions =
        behavior.withStartEventHandover(value, () -> suspendVersions(value, resolved.get()));
    final var instanceBatchOperation =
        behavior.createInstanceSuspensionBatchOperation(
            value, BatchOperationType.SUSPEND_PROCESS_INSTANCE);

    stateWriter.appendFollowUpEvent(key, ProcessDefinitionSuspensionIntent.SUSPENDED, value);
    // an unchanged request is distributed too, so that its batch waits until an earlier
    // suspension still on its way is applied everywhere
    if (instanceBatchOperation.isPresent()) {
      behavior.distribute(key, command, instanceBatchOperation.get());
    } else if (changedVersions > 0) {
      behavior.distribute(key, command);
    }
    responseWriter.writeAcceptedResponseOnCommand(
        key, ProcessDefinitionSuspensionIntent.SUSPENDED, value, command);
    suspensionMetrics.definitionsSuspended(changedVersions);
  }

  /** Suspends the versions the deployment partition suspended, as decided there (see ADR 0015). */
  @Override
  public void processDistributedCommand(
      final TypedRecord<ProcessDefinitionSuspensionRecord> command) {
    final var value = command.getValue();
    behavior.withStartEventHandover(
        value,
        () -> {
          final var versions =
              behavior.findVersionsWithOutcome(value, ProcessDefinitionSuspensionOutcome.SUSPENDED);
          while (versions.hasNext()) {
            stateWriter.appendFollowUpEvent(
                keyGenerator.nextKey(), ProcessIntent.SUSPENDED, versions.next().toProcessRecord());
          }
          return null;
        });

    stateWriter.appendFollowUpEvent(
        command.getKey(), ProcessDefinitionSuspensionIntent.SUSPENDED, value);
    behavior.acknowledge(command);
  }

  @Override
  public ProcessingError tryHandleError(
      final TypedRecord<ProcessDefinitionSuspensionRecord> command, final Throwable error) {
    final var processingError = behavior.rejectIfTooLarge(command, error);
    behavior.acknowledgeIfDistributedAndExpected(command, processingError);
    return processingError;
  }

  /** Returns the number of versions that changed. */
  private int suspendVersions(
      final ProcessDefinitionSuspensionRecord value, final Iterator<DeployedProcess> versions) {
    int changedVersions = 0;
    while (versions.hasNext()) {
      final var process = versions.next();
      final var outcome = outcomeOf(process);
      value.addResolvedVersion(
          ProcessDefinitionSuspensionBehavior.resolvedVersion(process, outcome));
      if (outcome == ProcessDefinitionSuspensionOutcome.SUSPENDED) {
        stateWriter.appendFollowUpEvent(
            keyGenerator.nextKey(), ProcessIntent.SUSPENDED, process.toProcessRecord());
        changedVersions++;
      }
    }
    return changedVersions;
  }

  private ProcessDefinitionSuspensionOutcome outcomeOf(final DeployedProcess process) {
    if (process.isDraining()) {
      return ProcessDefinitionSuspensionOutcome.DRAINING;
    }
    return behavior.isSuspended(process)
        ? ProcessDefinitionSuspensionOutcome.ALREADY_SUSPENDED
        : ProcessDefinitionSuspensionOutcome.SUSPENDED;
  }
}

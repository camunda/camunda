/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import io.camunda.search.filter.Operation;
import io.camunda.search.filter.ProcessInstanceFilter;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.zeebe.engine.processing.distribution.DistributionFinishedHandler;
import io.camunda.zeebe.engine.processing.historydeletion.HistoryDeletionBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

/**
 * Suspends or resumes the running instances of the versions a request with {@code
 * includeProcessInstances} suspended or resumed, through a batch operation. The batch is created
 * once every partition applied the request, so that no partition creates new instances of these
 * versions while the batch collects its items.
 *
 * <p>The deployment partition mints the batch operation key while processing the request, so that
 * the response can carry it. The batch is created when the distribution of the request finishes, or
 * right away if there is no other partition. Like {@link HistoryDeletionBehavior}, it uses
 * anonymous authentication: the request was checked for the permissions to suspend the instances
 * and to create the batch.
 */
@NullMarked
public final class ProcessDefinitionSuspensionIncludeProcessInstancesBehavior
    implements DistributionFinishedHandler {

  private static final Set<ProcessDefinitionSuspensionOutcome> SUSPENDED_OUTCOMES =
      EnumSet.of(
          ProcessDefinitionSuspensionOutcome.SUSPENDED,
          ProcessDefinitionSuspensionOutcome.ALREADY_SUSPENDED);
  private static final Set<ProcessDefinitionSuspensionOutcome> RESUMED_OUTCOMES =
      EnumSet.of(
          ProcessDefinitionSuspensionOutcome.RESUMED,
          ProcessDefinitionSuspensionOutcome.ALREADY_RESUMED);

  private final KeyGenerator keyGenerator;
  private final TypedCommandWriter commandWriter;

  public ProcessDefinitionSuspensionIncludeProcessInstancesBehavior(
      final KeyGenerator keyGenerator, final TypedCommandWriter commandWriter) {
    this.keyGenerator = keyGenerator;
    this.commandWriter = commandWriter;
  }

  /**
   * Mints the batch operation key and sets it on the record if the record asks for the instances
   * and a resolved version is now in the target state, i.e. has one of the given outcomes.
   *
   * @return whether a batch operation follows
   */
  boolean prepare(
      final ProcessDefinitionSuspensionRecord value,
      final ProcessDefinitionSuspensionOutcome... targetOutcomes) {
    if (!value.isIncludeProcessInstances()
        || versionKeysWithOutcome(value, List.of(targetOutcomes)).isEmpty()) {
      return false;
    }
    value.setBatchOperationKey(keyGenerator.nextKey());
    return true;
  }

  /**
   * Writes the command that creates the batch operation of a record {@link #prepare prepared}
   * before, for the versions in the target state of the batch operation type.
   *
   * <p>Instances are selected by the resolved keys rather than by BPMN process ID: secondary
   * storage knows the definition state only on the definition, so an ID would include the instances
   * of draining versions. The batch operation type sets the instance state.
   */
  void createBatchOperation(
      final ProcessDefinitionSuspensionRecord value, final BatchOperationType type) {
    final var targetOutcomes =
        type == BatchOperationType.SUSPEND_PROCESS_INSTANCE ? SUSPENDED_OUTCOMES : RESUMED_OUTCOMES;
    final var filter =
        new ProcessInstanceFilter.Builder()
            .processDefinitionKeyOperations(
                List.of(Operation.in(versionKeysWithOutcome(value, targetOutcomes))))
            .tenantIds(value.getTenantId())
            .build();
    final long batchOperationKey = value.getBatchOperationKey();
    final var batchOperation =
        new BatchOperationCreationRecord()
            .setBatchOperationKey(batchOperationKey)
            .setBatchOperationType(type)
            .setEntityFilter(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(filter)))
            .setAuthentication(
                new UnsafeBuffer(
                    MsgPackConverter.convertToMsgPack(CamundaAuthentication.anonymous())));
    commandWriter.appendFollowUpCommand(
        batchOperationKey, BatchOperationIntent.CREATE, batchOperation);
  }

  /** Every partition applied the distributed request, so its batch operation can start. */
  @Override
  public void onDistributionFinished(
      final long distributionKey, final CommandDistributionRecord distribution) {
    if (!(distribution.getCommandValue() instanceof final ProcessDefinitionSuspensionRecord value)
        || value.getBatchOperationKey() < 0) {
      return;
    }
    createBatchOperation(
        value,
        distribution.getIntent() == ProcessDefinitionSuspensionIntent.SUSPEND
            ? BatchOperationType.SUSPEND_PROCESS_INSTANCE
            : BatchOperationType.RESUME_PROCESS_INSTANCE);
  }

  private static List<Long> versionKeysWithOutcome(
      final ProcessDefinitionSuspensionRecord value,
      final Collection<ProcessDefinitionSuspensionOutcome> outcomes) {
    return value.getResolvedVersions().stream()
        .filter(version -> outcomes.contains(version.getOutcome()))
        .map(ProcessDefinitionSuspensionResolvedVersionValue::getProcessDefinitionKey)
        .toList();
  }
}

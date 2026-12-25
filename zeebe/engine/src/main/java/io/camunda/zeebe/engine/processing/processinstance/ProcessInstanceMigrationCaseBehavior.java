/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCase;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCase.ExecutableStage;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceMigrationMigrateProcessor.SafetyCheckFailedException;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.immutable.CaseState;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceMigrationRecordValue.ProcessInstanceMigrationMappingInstructionValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Updates the case of a migrated root process instance to match the target process definition. The
 * migration writes {@code ELEMENT_MIGRATED} directly, so the stage hooks of the BPMN processors do
 * not run; this behavior is the only writer of the case during a migration.
 *
 * <p>Stages are matched by element id. The mapping instructions only decide the state of a target
 * stage.
 */
@NullMarked
public class ProcessInstanceMigrationCaseBehavior {

  /**
   * The element instance states in which a stage is ACTIVE: after its activation and before it
   * completes or terminates.
   */
  private static final Set<ProcessInstanceIntent> ACTIVE_STAGE_INSTANCE_STATES =
      Set.of(
          ProcessInstanceIntent.ELEMENT_ACTIVATED,
          ProcessInstanceIntent.ELEMENT_COMPLETING,
          ProcessInstanceIntent.ELEMENT_TERMINATING);

  private final StateWriter stateWriter;
  private final CaseState caseState;
  private final ElementInstanceState elementInstanceState;

  public ProcessInstanceMigrationCaseBehavior(
      final StateWriter stateWriter,
      final CaseState caseState,
      final ElementInstanceState elementInstanceState) {
    this.stateWriter = stateWriter;
    this.caseState = caseState;
    this.elementInstanceState = elementInstanceState;
  }

  /**
   * Writes {@link CaseIntent#MIGRATED}, deletes the stages the target does not have, and migrates
   * or creates the stages of the target. Must run after the element instances were migrated.
   *
   * @param mappingInstructions the explicit mapping instructions of the migration command
   */
  public void migrateCase(
      final ProcessInstanceRecord processInstanceRecord,
      final DeployedProcess targetProcessDefinition,
      final List<ProcessInstanceMigrationMappingInstructionValue> mappingInstructions) {
    if (!isRootInstance(processInstanceRecord) || !isCaseDefinition(targetProcessDefinition)) {
      return;
    }
    final long processInstanceKey = processInstanceRecord.getProcessInstanceKey();
    final var storedCase = caseState.getCaseByProcessInstanceKey(processInstanceKey);
    if (storedCase == null) {
      throw new SafetyCheckFailedException(
          String.format(
              """
              Expected to migrate the case of process instance with key '%d', \
              but could not find the case. \
              Please report this as a bug""",
              processInstanceKey));
    }
    final var targetStages = caseOf(targetProcessDefinition).stages();
    final var targetStageIds =
        targetStages.stream()
            .map(ExecutableStage::elementId)
            .collect(Collectors.toUnmodifiableSet());

    // read everything before writing; applying the events changes what the state returns
    final var storedStages =
        caseState.getStages(storedCase.getCaseKey()).stream()
            .collect(
                Collectors.toMap(
                    CaseStageRecord::getElementId,
                    Function.identity(),
                    (first, second) -> second,
                    LinkedHashMap::new));
    final var activeTargetStageIds = activeTargetStageIds(processInstanceKey, targetStageIds);
    final var finishedStatesCarriedByInstructions =
        finishedStatesCarriedByInstructions(storedStages, mappingInstructions);

    migrateCase(storedCase, targetProcessDefinition);
    migrateStages(
        storedCase,
        targetProcessDefinition,
        targetStages,
        targetStageIds,
        storedStages,
        activeTargetStageIds,
        finishedStatesCarriedByInstructions);
  }

  private void migrateCase(
      final CaseRecord storedCase, final DeployedProcess targetProcessDefinition) {
    storedCase
        .setProcessDefinitionKey(targetProcessDefinition.getKey())
        .setBpmnProcessId(BufferUtil.bufferAsString(targetProcessDefinition.getBpmnProcessId()));
    stateWriter.appendFollowUpEvent(storedCase.getCaseKey(), CaseIntent.MIGRATED, storedCase);
  }

  private void migrateStages(
      final CaseRecord storedCase,
      final DeployedProcess targetProcessDefinition,
      final List<ExecutableStage> targetStages,
      final Set<String> targetStageIds,
      final Map<String, CaseStageRecord> storedStages,
      final Set<String> activeTargetStageIds,
      final Map<String, CaseStageState> finishedStatesCarriedByInstructions) {
    final long caseKey = storedCase.getCaseKey();

    storedStages.forEach(
        (stageId, storedStage) -> {
          if (!targetStageIds.contains(stageId)) {
            stateWriter.appendFollowUpEvent(caseKey, CaseStageIntent.DELETED, storedStage);
          }
        });

    for (final var stage : targetStages) {
      final var stageId = stage.elementId();
      final var storedStage = storedStages.get(stageId);
      final var state =
          stateAfterMigration(
              stageId,
              storedStage == null ? null : storedStage.getState(),
              activeTargetStageIds,
              finishedStatesCarriedByInstructions.get(stageId));

      if (storedStage == null) {
        createStage(storedCase, targetProcessDefinition, stage, state);
      } else {
        migrateStage(caseKey, targetProcessDefinition, storedStage, stage, state);
      }
    }
  }

  private void createStage(
      final CaseRecord storedCase,
      final DeployedProcess targetProcessDefinition,
      final ExecutableStage stage,
      final CaseStageState state) {
    final var created =
        new CaseStageRecord()
            .setCaseKey(storedCase.getCaseKey())
            .setElementId(stage.elementId())
            .setProcessInstanceKey(storedCase.getProcessInstanceKey())
            .setTenantId(storedCase.getTenantId())
            .setStorageOrdinal(storedCase.getStorageOrdinal())
            .setName(stage.name())
            .setAlternative(stage.alternative())
            .setStart(stage.start())
            .setNextStageIds(stage.nextStageIds())
            .setState(state)
            .setProcessDefinitionKey(targetProcessDefinition.getKey())
            .setBpmnProcessId(
                BufferUtil.bufferAsString(targetProcessDefinition.getBpmnProcessId()));
    stateWriter.appendFollowUpEvent(storedCase.getCaseKey(), CaseStageIntent.CREATED, created);
  }

  private void migrateStage(
      final long caseKey,
      final DeployedProcess targetProcessDefinition,
      final CaseStageRecord storedStage,
      final ExecutableStage stage,
      final CaseStageState state) {
    storedStage
        .setName(stage.name())
        .setAlternative(stage.alternative())
        .setStart(stage.start())
        .setNextStageIds(stage.nextStageIds())
        .setState(state)
        .setProcessDefinitionKey(targetProcessDefinition.getKey())
        .setBpmnProcessId(BufferUtil.bufferAsString(targetProcessDefinition.getBpmnProcessId()));
    stateWriter.appendFollowUpEvent(caseKey, CaseStageIntent.MIGRATED, storedStage);
  }

  private static Map<String, CaseStageState> finishedStatesCarriedByInstructions(
      final Map<String, CaseStageRecord> storedStages,
      final List<ProcessInstanceMigrationMappingInstructionValue> mappingInstructions) {
    final var finishedStates = new HashMap<String, CaseStageState>();
    for (final var instruction : mappingInstructions) {
      final var source = instruction.getSourceElementId();
      final var target = instruction.getTargetElementId();
      final var sourceStage = storedStages.get(source);
      if (sourceStage != null
          && !source.equals(target)
          && (sourceStage.getState() == CaseStageState.COMPLETED
              || sourceStage.getState() == CaseStageState.TERMINATED)) {
        finishedStates.merge(
            target,
            sourceStage.getState(),
            ProcessInstanceMigrationCaseBehavior::mergeFinishedStates);
      }
    }
    return finishedStates;
  }

  /**
   * Decides the state of a target stage; the first rule that applies wins:
   *
   * <ol>
   *   <li>the stage has an activated element instance: {@code ACTIVE}
   *   <li>mapping instructions map finished stages onto it: {@code COMPLETED} if any of them or the
   *       stage itself completed, otherwise {@code TERMINATED}
   *   <li>it was stored before: its stored state, with {@code ACTIVE} becoming {@code TERMINATED}
   *   <li>otherwise: {@code NOT_STARTED}
   * </ol>
   *
   * <p>For finished stages ({@code COMPLETED}/{@code TERMINATED}) a mapping instruction copies the
   * state to the target rather than moving it, so the source keeps its own state when it still
   * exists in the target. An active stage is moved instead: the source becomes {@code TERMINATED}
   * and the target {@code ACTIVE}.
   */
  static CaseStageState stateAfterMigration(
      final String stageId,
      final @Nullable CaseStageState storedState,
      final Set<String> activeTargetStageIds,
      final @Nullable CaseStageState finishedStateCarriedByInstructions) {
    if (activeTargetStageIds.contains(stageId)) {
      return CaseStageState.ACTIVE;
    }
    if (finishedStateCarriedByInstructions != null) {
      return storedState == CaseStageState.COMPLETED
          ? CaseStageState.COMPLETED
          : finishedStateCarriedByInstructions;
    }
    if (storedState != null) {
      return storedState == CaseStageState.ACTIVE ? CaseStageState.TERMINATED : storedState;
    }
    return CaseStageState.NOT_STARTED;
  }

  private Set<String> activeTargetStageIds(
      final long processInstanceKey, final Set<String> targetStageIds) {
    final var activeStageIds = new HashSet<String>();
    for (final var child : elementInstanceState.getChildren(processInstanceKey)) {
      final var elementId = BufferUtil.bufferAsString(child.getValue().getElementIdBuffer());
      if (targetStageIds.contains(elementId)
          && ACTIVE_STAGE_INSTANCE_STATES.contains(child.getState())) {
        activeStageIds.add(elementId);
      }
    }
    return activeStageIds;
  }

  /**
   * When instructions map several finished stages onto one stage, it is completed if any of them
   * completed.
   */
  static CaseStageState mergeFinishedStates(final CaseStageState a, final CaseStageState b) {
    if (a == CaseStageState.COMPLETED || b == CaseStageState.COMPLETED) {
      return CaseStageState.COMPLETED;
    }
    return CaseStageState.TERMINATED;
  }

  private static boolean isRootInstance(final ProcessInstanceRecord processInstanceRecord) {
    return processInstanceRecord.getParentProcessInstanceKey() <= 0;
  }

  private static boolean isCaseDefinition(final DeployedProcess processDefinition) {
    return processDefinition.getProcess().isCase();
  }

  private static ExecutableCase caseOf(final DeployedProcess definition) {
    return Objects.requireNonNull(definition.getProcess().getCaseDefinition());
  }
}

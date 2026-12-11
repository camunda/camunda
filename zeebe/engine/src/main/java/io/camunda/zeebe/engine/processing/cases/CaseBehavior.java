/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import io.camunda.zeebe.el.EvaluationResult;
import io.camunda.zeebe.el.Expression;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor.EvaluationException;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.expression.InMemoryVariableEvaluationContext;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.immutable.CaseState;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes the {@link CaseIntent#CREATED} event for a newly created root process instance if its
 * process is marked as a case ({@code zeebe:case}), followed by a {@link CaseStageIntent#CREATED}
 * event for every stage of the process. The case gets a key of its own, which is also the key of
 * all these events.
 *
 * <p>The events are written in the same processing step that creates the process instance, before
 * the instance is activated, so the case exists for every event that follows. The case event
 * carries the case in state {@link CaseLifecycleState#ACTIVE}; each stage event carries one stage
 * in state {@link CaseStageState#NOT_STARTED}, in the order the process declares them.
 *
 * <p>The {@code zeebe:case} title is static text, used as is, or a FEEL expression (leading {@code
 * =}) that is evaluated against the top-level variables the instance is created with. If the result
 * is not usable as a title (anything but a string, boolean or number, or a failed evaluation, which
 * is logged as a warning without the failure message), the title falls back to the process name or
 * process ID. See {@link CaseTitle}.
 *
 * <p>When the root process instance completes or terminates, {@link #endCaseIfExists} writes the
 * {@link CaseIntent#COMPLETED} or {@link CaseIntent#TERMINATED} event with the full case in the
 * same processing step. Applying it removes the case from the state.
 *
 * <p>The case also follows the suspension and resumption of its root process instance: the {@link
 * CaseIntent#SUSPENDED} and {@link CaseIntent#RESUMED} events are written with the process
 * instance's events, and carry the case in the matching state.
 *
 * <p>The stages follow the lifecycle of their sub-process element instance: {@link
 * CaseStageIntent#ACTIVATED}, {@link CaseStageIntent#COMPLETED} and {@link
 * CaseStageIntent#TERMINATED} are written with the case key as key. The callers write them directly
 * after the element's lifecycle event.
 */
@NullMarked
public final class CaseBehavior {

  private static final Logger LOG = LoggerFactory.getLogger(CaseBehavior.class);

  private final StateWriter stateWriter;
  private final KeyGenerator keyGenerator;
  private final CaseState caseState;
  private final ExpressionProcessor expressionProcessor;
  private final CaseRecord caseRecord = new CaseRecord();
  private final CaseStageRecord caseStageRecord = new CaseStageRecord();

  public CaseBehavior(
      final StateWriter stateWriter,
      final KeyGenerator keyGenerator,
      final CaseState caseState,
      final ExpressionProcessor expressionProcessor) {
    this.stateWriter = stateWriter;
    this.keyGenerator = keyGenerator;
    this.caseState = caseState;
    this.expressionProcessor = expressionProcessor;
  }

  /**
   * Writes the {@link CaseIntent#CREATED} event and the {@link CaseStageIntent#CREATED} events of
   * its stages if the process is a case.
   *
   * @param process the process the instance is created for
   * @param processInstance the record of the new root process instance, in the state it is
   *     activated with; the case takes over its key as process instance key, and its definition,
   *     tenant, business ID and storage ordinal
   * @param creationVariables the variables the instance is created with, to find the title in
   */
  public void createCaseIfMarked(
      final ExecutableProcess process,
      final ProcessInstanceRecord processInstance,
      final DirectBuffer creationVariables) {
    if (!process.isCase()) {
      return;
    }
    final var caseDefinition = Objects.requireNonNull(process.getCaseDefinition());

    final var titleExpression = caseDefinition.title();
    final var title =
        CaseTitle.of(
            resolveTitle(process, titleExpression, processInstance, creationVariables),
            () -> fallbackTitle(process));

    final var caseKey = keyGenerator.nextKey();
    caseRecord.reset();
    caseRecord
        .setCaseKey(caseKey)
        .setTitle(title)
        .setState(CaseLifecycleState.ACTIVE)
        .setProcessInstanceKey(processInstance.getProcessInstanceKey())
        .setProcessDefinitionKey(processInstance.getProcessDefinitionKey())
        .setBpmnProcessId(processInstance.getBpmnProcessId())
        .setTenantId(processInstance.getTenantId())
        .setBusinessId(processInstance.getBusinessId())
        .setStorageOrdinal(processInstance.getStorageOrdinal());
    stateWriter.appendFollowUpEvent(caseKey, CaseIntent.CREATED, caseRecord);

    caseDefinition
        .stages()
        .forEach(
            stage -> {
              caseStageRecord.reset();
              caseStageRecord
                  .setCaseKey(caseKey)
                  .setElementId(stage.elementId())
                  .setName(stage.name())
                  .setAlternative(stage.alternative())
                  .setStart(stage.start())
                  .setNextStageIds(stage.nextStageIds())
                  .setState(CaseStageState.NOT_STARTED)
                  .setProcessInstanceKey(processInstance.getProcessInstanceKey())
                  .setProcessDefinitionKey(processInstance.getProcessDefinitionKey())
                  .setBpmnProcessId(processInstance.getBpmnProcessId())
                  .setTenantId(processInstance.getTenantId())
                  .setStorageOrdinal(processInstance.getStorageOrdinal());
              stateWriter.appendFollowUpEvent(caseKey, CaseStageIntent.CREATED, caseStageRecord);
            });
  }

  /**
   * Writes the {@link CaseIntent#BUSINESS_ID_ASSIGNED} event, carrying the full case with the
   * assigned business ID, if the process instance is a case. Does nothing otherwise.
   *
   * @param processInstanceKey the key of the root process instance the business ID is assigned to
   * @param businessId the assigned business ID
   */
  public void assignBusinessId(final long processInstanceKey, final String businessId) {
    final var storedCase = caseState.getCaseByProcessInstanceKey(processInstanceKey);
    if (storedCase == null) {
      return;
    }

    storedCase.setBusinessId(businessId);
    stateWriter.appendFollowUpEvent(
        storedCase.getCaseKey(), CaseIntent.BUSINESS_ID_ASSIGNED, storedCase);
  }

  /**
   * Writes the {@link CaseIntent#COMPLETED} or {@link CaseIntent#TERMINATED} event, carrying the
   * full stored case, if the process instance is a case. Does nothing otherwise.
   *
   * @param processInstanceKey the key of the root process instance that ended
   * @param processEnd {@link ProcessInstanceIntent#ELEMENT_COMPLETED} or {@link
   *     ProcessInstanceIntent#ELEMENT_TERMINATED}
   */
  public void endCaseIfExists(
      final long processInstanceKey, final ProcessInstanceIntent processEnd) {
    if (processEnd == ProcessInstanceIntent.ELEMENT_COMPLETED) {
      writeStateChange(processInstanceKey, CaseLifecycleState.COMPLETED, CaseIntent.COMPLETED);
    } else {
      writeStateChange(processInstanceKey, CaseLifecycleState.TERMINATED, CaseIntent.TERMINATED);
    }
  }

  /**
   * Writes the {@link CaseIntent#SUSPENDED} event, carrying the full case in state {@link
   * CaseLifecycleState#SUSPENDED}, if the process instance is the root of a case. Does nothing
   * otherwise.
   *
   * @param processInstanceKey the key of the root process instance that is suspended
   */
  public void suspendCase(final long processInstanceKey) {
    writeStateChange(processInstanceKey, CaseLifecycleState.SUSPENDED, CaseIntent.SUSPENDED);
  }

  /**
   * Writes the {@link CaseIntent#RESUMED} event, carrying the full case in state {@link
   * CaseLifecycleState#ACTIVE}, if the process instance is the root of a case. Does nothing
   * otherwise.
   *
   * @param processInstanceKey the key of the root process instance that is resumed
   */
  public void resumeCase(final long processInstanceKey) {
    writeStateChange(processInstanceKey, CaseLifecycleState.ACTIVE, CaseIntent.RESUMED);
  }

  /** Writes {@link CaseStageIntent#ACTIVATED} if the element is a stage; otherwise does nothing. */
  public void activateStageIfMarked(
      final ExecutableFlowElement element, final ProcessInstanceRecord stageInstance) {
    writeStageStateChange(element, stageInstance, CaseStageState.ACTIVE, CaseStageIntent.ACTIVATED);
  }

  /** Writes {@link CaseStageIntent#COMPLETED} if the element is a stage; otherwise does nothing. */
  public void completeStageIfMarked(
      final ExecutableFlowElement element, final ProcessInstanceRecord stageInstance) {
    writeStageStateChange(
        element, stageInstance, CaseStageState.COMPLETED, CaseStageIntent.COMPLETED);
  }

  /**
   * Writes {@link CaseStageIntent#TERMINATED} if the element is a stage; otherwise does nothing.
   */
  public void terminateStageIfMarked(
      final ExecutableFlowElement element, final ProcessInstanceRecord stageInstance) {
    writeStageStateChange(
        element, stageInstance, CaseStageState.TERMINATED, CaseStageIntent.TERMINATED);
  }

  private void writeStageStateChange(
      final ExecutableFlowElement element,
      final ProcessInstanceRecord stageInstance,
      final CaseStageState state,
      final CaseStageIntent intent) {
    // a model check, so other elements cause no state reads
    if (!element.isStage()) {
      return;
    }

    final var storedCase =
        caseState.getCaseByProcessInstanceKey(stageInstance.getProcessInstanceKey());
    if (storedCase == null) {
      return;
    }

    final var storedStage =
        caseState.getStage(storedCase.getCaseKey(), stageInstance.getElementId());
    if (storedStage == null) {
      return;
    }

    storedStage.setState(state);
    stateWriter.appendFollowUpEvent(storedCase.getCaseKey(), intent, storedStage);
  }

  private void writeStateChange(
      final long processInstanceKey, final CaseLifecycleState state, final CaseIntent intent) {
    final var storedCase = caseState.getCaseByProcessInstanceKey(processInstanceKey);
    if (storedCase == null) {
      return;
    }

    storedCase.setState(state);
    stateWriter.appendFollowUpEvent(storedCase.getCaseKey(), intent, storedCase);
  }

  /**
   * Resolves the title text. A static title is returned as is: evaluating it would type the text
   * (e.g. "007" becoming 7) and cost a thread handoff. A FEEL title is evaluated against the
   * creation variables rather than by scope key: on the start event paths the variables are not in
   * the variable state yet at this point. Never raises an incident; a failed evaluation is logged
   * as a warning and leads to the fallback title.
   *
   * @return the static text, or the text of a string, boolean or number result; {@code null} for
   *     any other result and for a failed evaluation
   */
  private @Nullable String resolveTitle(
      final ExecutableProcess process,
      final Expression title,
      final ProcessInstanceRecord processInstance,
      final DirectBuffer creationVariables) {
    if (title.isStatic()) {
      return title.getExpression();
    }
    final Map<String, Object> variables =
        creationVariables.capacity() == 0
            ? Map.of()
            : MsgPackConverter.convertToMap(creationVariables);
    try {
      final var result =
          expressionProcessor
              .prependContext(new InMemoryVariableEvaluationContext(variables))
              .evaluateAnyExpression(title, -1, processInstance.getTenantId());
      if (result.isLeft()) {
        logFailedTitle(process, title, processInstance);
        return null;
      }
      return asText(result.get());
    } catch (final EvaluationException e) {
      logFailedTitle(process, title, processInstance);
      return null;
    }
  }

  private static @Nullable String asText(final EvaluationResult result) {
    if (result.isFailure()) {
      return null;
    }
    return switch (result.getType()) {
      case STRING -> result.getString();
      case BOOLEAN -> String.valueOf(result.getBoolean());
      case NUMBER -> result.getNumber().toString();
      default -> null;
    };
  }

  private static void logFailedTitle(
      final ExecutableProcess process,
      final Expression title,
      final ProcessInstanceRecord processInstance) {
    // The failure message is left out on purpose: it can embed variable values, which may be
    // sensitive.
    LOG.warn(
        "Failed to evaluate the title expression '{}' of the case of process '{}' (process instance {}, tenant '{}'); falling back to the process name",
        title.getExpression(),
        BufferUtil.bufferAsString(process.getId()),
        processInstance.getProcessInstanceKey(),
        processInstance.getTenantId());
  }

  /** The process name, or the BPMN process ID if the process has no name. */
  private static String fallbackTitle(final ExecutableProcess process) {
    final var name = BufferUtil.bufferAsString(process.getName());
    return name.isBlank() ? BufferUtil.bufferAsString(process.getId()) : name;
  }
}

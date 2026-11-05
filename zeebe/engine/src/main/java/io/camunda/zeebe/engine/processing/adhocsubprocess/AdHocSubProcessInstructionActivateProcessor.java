/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.adhocsubprocess;

import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.zeebe.engine.processing.Rejection;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContextImpl;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnAdHocSubProcessBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableAdHocSubProcess;
import io.camunda.zeebe.engine.processing.identity.AuthorizationRejectionMapper;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalAware;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionAware;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedResponseWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess.AdHocSubProcessActivateElementInstruction;
import io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess.AdHocSubProcessInstructionRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.AdHocSubProcessInstructionIntent;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.Either;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class AdHocSubProcessInstructionActivateProcessor
    implements TypedRecordProcessor<AdHocSubProcessInstructionRecord>,
        SuspensionAware<AdHocSubProcessInstructionRecord>,
        StorageOrdinalAware<AdHocSubProcessInstructionRecord> {

  private static final String ERROR_MSG_AD_HOC_SUB_PROCESS_NOT_FOUND =
      "Expected to activate activities for ad-hoc sub-process but no ad-hoc sub-process instance found with key '%s'.";
  private static final String ERROR_MSG_AD_HOC_SUB_PROCESS_IS_NOT_ACTIVE =
      "Expected to activate activities for ad-hoc sub-process with key '%s', but it is not active.";

  private final StateWriter stateWriter;
  private final TypedResponseWriter responseWriter;
  private final TypedRejectionWriter rejectionWriter;
  private final ElementInstanceState elementInstanceState;
  private final ProcessState processState;
  private final CslAuthorizationCheck cslCheck;
  private final BpmnAdHocSubProcessBehavior bpmnAdHocSubProcessBehavior;
  private final VariableSourceRecord source = new VariableSourceRecord();

  public AdHocSubProcessInstructionActivateProcessor(
      final Writers writers,
      final ProcessingState processingState,
      final CslAuthorizationCheck cslCheck,
      final BpmnBehaviors bpmnBehaviors) {
    stateWriter = writers.state();
    responseWriter = writers.response();
    rejectionWriter = writers.rejection();
    processState = processingState.getProcessState();
    elementInstanceState = processingState.getElementInstanceState();
    this.cslCheck = cslCheck;
    bpmnAdHocSubProcessBehavior = bpmnBehaviors.adHocSubProcessBehavior();
  }

  @Override
  public void processRecord(final TypedRecord<AdHocSubProcessInstructionRecord> command) {
    final var adHocSubProcessElementInstance =
        elementInstanceState.getInstance(command.getValue().getAdHocSubProcessInstanceKey());
    if (adHocSubProcessElementInstance == null) {
      writeRejectionError(
          command,
          RejectionType.NOT_FOUND,
          String.format(
              ERROR_MSG_AD_HOC_SUB_PROCESS_NOT_FOUND,
              command.getValue().getAdHocSubProcessInstanceKey()));

      return;
    }

    if (!adHocSubProcessElementInstance.isActive()) {
      writeRejectionError(
          command,
          RejectionType.INVALID_STATE,
          String.format(
              ERROR_MSG_AD_HOC_SUB_PROCESS_IS_NOT_ACTIVE,
              command.getValue().getAdHocSubProcessInstanceKey()));

      return;
    }

    final var authResult = authorize(command, adHocSubProcessElementInstance);
    if (authResult.isLeft()) {
      final var rejection = authResult.getLeft();
      final String errorMessage =
          RejectionType.NOT_FOUND.equals(rejection.type())
              ? ERROR_MSG_AD_HOC_SUB_PROCESS_NOT_FOUND.formatted(
                  command.getValue().getAdHocSubProcessInstanceKey())
              : rejection.reason();
      writeRejectionError(command, rejection.type(), errorMessage);

      return;
    }

    final int storageOrdinal = adHocSubProcessElementInstance.getValue().getStorageOrdinal();
    command.getValue().setStorageOrdinal(storageOrdinal);

    final var activateElements =
        command.getValue().activateElements().stream()
            .map(AdHocSubProcessActivateElementInstruction::getElementId)
            .toList();

    final var thatCompletionConditionIsNotFulfilledWhenActivatingElements =
        AdHocSubProcessUtils.validateThatCompletionConditionIsNotFulfilledWhenActivatingElements(
            adHocSubProcessElementInstance.getKey(),
            command.getValue().isCompletionConditionFulfilled(),
            activateElements);
    if (thatCompletionConditionIsNotFulfilledWhenActivatingElements.isLeft()) {
      final var rejection = thatCompletionConditionIsNotFulfilledWhenActivatingElements.getLeft();
      writeRejectionError(command, rejection.type(), rejection.reason());
      return;
    }

    final var adHocSubProcessDefinition =
        processState
            .getProcessByKeyAndTenant(
                adHocSubProcessElementInstance.getValue().getProcessDefinitionKey(),
                adHocSubProcessElementInstance.getValue().getTenantId())
            .getProcess();
    final var adHocSubProcessElement =
        adHocSubProcessDefinition.getElementById(
            adHocSubProcessElementInstance.getValue().getElementId(),
            ExecutableAdHocSubProcess.class);

    // check that the given elements exist within the ad-hoc sub-process
    final var activateElementsAreInProcess =
        AdHocSubProcessUtils.validateActivateElementsExistInAdHocSubProcess(
            adHocSubProcessElementInstance.getKey(), adHocSubProcessElement, activateElements);
    if (activateElementsAreInProcess.isLeft()) {
      final var rejection = activateElementsAreInProcess.getLeft();
      writeRejectionError(command, rejection.type(), rejection.reason());
      return;
    }

    final var bpmnElementContext = new BpmnElementContextImpl();
    bpmnElementContext.init(
        adHocSubProcessElementInstance.getKey(),
        adHocSubProcessElementInstance.getValue(),
        adHocSubProcessElementInstance.getState());

    if (command.getValue().isCancelRemainingInstances()) {
      bpmnAdHocSubProcessBehavior.terminateChildInstances(bpmnElementContext);
    }

    // activate the elements
    final var variableSource =
        variableSourceOf(command, adHocSubProcessElementInstance, adHocSubProcessElement);
    for (final var elementValue : command.getValue().activateElements()) {
      bpmnAdHocSubProcessBehavior.activateElement(
          adHocSubProcessElement,
          bpmnElementContext,
          elementValue.getElementId(),
          elementValue.getVariablesBuffer(),
          variableSource);
    }

    stateWriter.appendFollowUpEvent(
        command.getKey(), AdHocSubProcessInstructionIntent.ACTIVATED, command.getValue());

    responseWriter.writeAcceptedResponseOnCommand(
        command.getKey(), AdHocSubProcessInstructionIntent.ACTIVATED, command.getValue(), command);
  }

  @Override
  public SuspensionAction onSuspended(final TypedRecord<AdHocSubProcessInstructionRecord> record) {
    // external commands are rejected, not buffered: buffering intercepts before authorize() runs,
    // so a queued external command would replay as internal on drain and skip authorization
    return SuspensionAware.bufferInternalOnly(record);
  }

  @Override
  public SuspensionAction onResuming(final TypedRecord<AdHocSubProcessInstructionRecord> record) {
    return SuspensionAware.processInternalOnly(record);
  }

  private VariableSourceRecord variableSourceOf(
      final TypedRecord<AdHocSubProcessInstructionRecord> command,
      final ElementInstance adHocSubProcessInstance,
      final ExecutableAdHocSubProcess adHocSubProcess) {
    // JobCompleteProcessor writes this command for the job result of an ad-hoc sub-process. It is
    // the only engine writer, and only a client's command carries request metadata.
    final var type =
        command.isInternalCommand()
            ? VariableOperationType.JOB_COMPLETION
            : VariableOperationType.AD_HOC_SUB_PROCESS_ACTIVATION;
    // The id buffer of the deployed element does not change while the variables are written.
    return source
        .setType(type)
        .setElementInstanceKey(adHocSubProcessInstance.getKey())
        .setElementId(adHocSubProcess.getId());
  }

  private void writeRejectionError(
      final TypedRecord<AdHocSubProcessInstructionRecord> command,
      final RejectionType rejectionType,
      final String errorMessage) {
    rejectionWriter.appendRejection(command, rejectionType, errorMessage);
    responseWriter.writeRejectedResponseOnCommand(command, rejectionType, errorMessage);
  }

  private Either<Rejection, AdHocSubProcessInstructionRecord> authorize(
      final TypedRecord<AdHocSubProcessInstructionRecord> command,
      final ElementInstance adHocSubProcessElementInstance) {
    return cslCheck.checkAuthorizationAndTenant(
        command,
        RequiredAuthorization.of(
            b ->
                b.resourceType(
                        AuthzModelMapper.fromProtocol(AuthorizationResourceType.PROCESS_DEFINITION))
                    .permissionType(
                        AuthzModelMapper.fromProtocol(PermissionType.UPDATE_PROCESS_INSTANCE))
                    .resourceId(adHocSubProcessElementInstance.getValue().getBpmnProcessId())),
        command.getValue(),
        AuthorizationRejectionMapper.forbidden(
            PermissionType.UPDATE_PROCESS_INSTANCE, AuthorizationResourceType.PROCESS_DEFINITION),
        adHocSubProcessElementInstance.getValue().getTenantId(),
        new Rejection(
            RejectionType.NOT_FOUND,
            ERROR_MSG_AD_HOC_SUB_PROCESS_NOT_FOUND.formatted(
                command.getValue().getAdHocSubProcessInstanceKey())));
  }

  @Override
  public void restoreStorageOrdinal(
      final TypedRecord<AdHocSubProcessInstructionRecord> command, final int storageOrdinal) {
    command.getValue().setStorageOrdinal(storageOrdinal);
  }
}

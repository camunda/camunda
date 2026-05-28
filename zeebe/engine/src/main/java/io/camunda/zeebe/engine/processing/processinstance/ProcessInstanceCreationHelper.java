/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;

import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.zeebe.engine.processing.Rejection;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.common.ElementActivationBehavior;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableSequenceFlow;
import io.camunda.zeebe.engine.processing.identity.AuthorizationRejectionMapper;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalProvider;
import io.camunda.zeebe.engine.processing.variable.VariableBehavior;
import io.camunda.zeebe.engine.processing.variable.VariableValidationException;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.immutable.BannedInstanceState;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationStartInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.TagUtil;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.agrona.DirectBuffer;

public class ProcessInstanceCreationHelper {
  public static final String ERROR_MESSAGE_PROCESS_IS_DRAINING =
      "Expected to create instance of process with ID '%s' and version %d (key %d), but it is being deleted";
  public static final String ERROR_MESSAGE_PROCESS_IS_SUSPENDED =
      "Expected to create instance of process with ID '%s' and version %d (key %d), but it is suspended";
  private static final String ERROR_MESSAGE_NO_IDENTIFIER_SPECIFIED =
      "Expected at least a bpmnProcessId or a key greater than -1, but none given";
  private static final String ERROR_MESSAGE_NOT_FOUND_BY_PROCESS =
      "Expected to find process definition with process ID '%s', but no active definition was found";
  private static final String ERROR_MESSAGE_NOT_FOUND_BY_PROCESS_AND_VERSION =
      "Expected to find process definition with process ID '%s' and version '%d', but none found";
  private static final String ERROR_MESSAGE_NOT_FOUND_BY_PROCESS_AND_VERSION_TAG =
      "Expected to find process definition with process ID '%s' and version tag '%s', but none found";
  private static final String ERROR_MESSAGE_VERSION_AND_VERSION_TAG =
      "Expected to create process instance by either version or version tag, but both were provided: version '%d', version tag '%s'";
  private static final String ERROR_MESSAGE_VERSION_TAG_WITH_KEY =
      "Expected to create process instance by either process definition key or version tag, but both were provided: key '%d', version tag '%s'";
  private static final String ERROR_MESSAGE_NOT_FOUND_BY_KEY =
      "Expected to find process definition with key '%d', but none found";
  private static final String ERROR_MESSAGE_NO_NONE_START_EVENT =
      "Expected to create instance of process with none start event, but there is no such event";
  private static final String ERROR_MESSAGE_BUSINESS_ID_ALREADY_EXISTS =
      "Expected to create instance of process with business id '%s', but an instance with this business id already exists for process definition '%s'";
  private static final String ERROR_MESSAGE_PROCESS_NOT_FOUND =
      "Expected to create an instance of process with key '%d', but no such process was found";
  private static final Set<BpmnElementType> UNSUPPORTED_ELEMENT_TYPES =
      Set.of(
          BpmnElementType.START_EVENT,
          BpmnElementType.SEQUENCE_FLOW,
          BpmnElementType.BOUNDARY_EVENT,
          BpmnElementType.UNSPECIFIED);
  private static final Either<Rejection, Object> VALID = Either.right(null);
  private static final int MAX_REPORTED_INVALID_ELEMENT_IDS = 5;
  private final CslAuthorizationCheck cslCheck;
  private final ProcessState processState;
  private final VariableBehavior variableBehavior;
  private final ElementActivationBehavior elementActivationBehavior;
  private final StorageOrdinalProvider storageOrdinalProvider;
  private final boolean businessIdUniquenessEnabled;
  private final ElementInstanceState elementInstanceState;
  private final BannedInstanceState bannedInstanceState;

  public ProcessInstanceCreationHelper(
      final ProcessState processState,
      final ElementInstanceState elementInstanceState,
      final BannedInstanceState bannedInstanceState,
      final CslAuthorizationCheck cslCheck,
      final BpmnBehaviors bpmnBehaviors,
      final StorageOrdinalProvider storageOrdinalProvider,
      final boolean businessIdUniquenessEnabled) {
    this.processState = processState;
    this.elementInstanceState = elementInstanceState;
    this.bannedInstanceState = bannedInstanceState;
    this.cslCheck = cslCheck;
    variableBehavior =
        bpmnBehaviors
            .variableBehavior()
            .withVariableSource(
                new VariableSourceRecord()
                    .setType(VariableOperationType.PROCESS_INSTANCE_CREATION));
    elementActivationBehavior = bpmnBehaviors.elementActivationBehavior();
    this.storageOrdinalProvider = storageOrdinalProvider;
    this.businessIdUniquenessEnabled = businessIdUniquenessEnabled;
  }

  public Either<Rejection, DeployedProcess> findRelevantProcess(
      final ProcessInstanceCreationRecord record) {
    final DirectBuffer bpmnProcessId = record.getBpmnProcessIdBuffer();

    if (bpmnProcessId.capacity() > 0) {
      return findProcessById(bpmnProcessId, record);
    } else if (record.getProcessDefinitionKey() >= 0) {
      return findProcessByKey(record);
    } else {
      return Either.left(
          new Rejection(RejectionType.INVALID_ARGUMENT, ERROR_MESSAGE_NO_IDENTIFIER_SPECIFIED));
    }
  }

  private Either<Rejection, DeployedProcess> findProcessById(
      final DirectBuffer bpmnProcessId, final ProcessInstanceCreationRecord record) {
    final String versionTag = record.getVersionTag();
    final int version = record.getVersion();
    final String tenantId = record.getTenantId();

    if (!versionTag.isEmpty() && version >= 0) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              String.format(ERROR_MESSAGE_VERSION_AND_VERSION_TAG, version, versionTag)));
    }
    // gRPC sends key 0 when unset; real keys are always positive
    final long processDefinitionKey = record.getProcessDefinitionKey();
    if (!versionTag.isEmpty() && processDefinitionKey > 0) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              String.format(ERROR_MESSAGE_VERSION_TAG_WITH_KEY, processDefinitionKey, versionTag)));
    }
    if (!versionTag.isEmpty()) {
      return getProcess(bpmnProcessId, versionTag, tenantId);
    }
    if (version >= 0) {
      return getProcess(bpmnProcessId, version, tenantId);
    }
    return getProcess(bpmnProcessId, tenantId);
  }

  private Either<Rejection, DeployedProcess> findProcessByKey(
      final ProcessInstanceCreationRecord record) {
    final long processDefinitionKey = record.getProcessDefinitionKey();
    final String versionTag = record.getVersionTag();

    if (!versionTag.isEmpty()) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              String.format(ERROR_MESSAGE_VERSION_TAG_WITH_KEY, processDefinitionKey, versionTag)));
    }
    return getProcess(processDefinitionKey, record.getTenantId());
  }

  /**
   * Rejects a version that was targeted directly but takes no new instances. Creation by BPMN
   * process ID only already skips such versions. Runs after the authorization check, so callers
   * without access can't learn the version's state.
   */
  public Either<Rejection, DeployedProcess> rejectIfCannotCreateNewInstances(
      final DeployedProcess process) {
    return cannotCreateNewInstancesReason(process, processState.isSuspended(process.getKey()))
        .<Either<Rejection, DeployedProcess>>map(
            reason -> Either.left(new Rejection(RejectionType.INVALID_STATE, reason)))
        .orElseGet(() -> Either.right(process));
  }

  /**
   * A version that is being deleted (draining) or is suspended stays in state, so its running
   * instances can continue, but no new instances may be created for it.
   *
   * @return why no new instances may be created, or empty if they may
   */
  public static Optional<String> cannotCreateNewInstancesReason(
      final DeployedProcess process, final boolean suspended) {
    final String message;
    if (process.isDraining()) {
      message = ERROR_MESSAGE_PROCESS_IS_DRAINING;
    } else if (suspended) {
      message = ERROR_MESSAGE_PROCESS_IS_SUSPENDED;
    } else {
      return Optional.empty();
    }
    return Optional.of(
        String.format(
            message,
            bufferAsString(process.getBpmnProcessId()),
            process.getVersion(),
            process.getKey()));
  }

  public ProcessInstanceRecord initProcessInstanceRecord(
      final DeployedProcess process,
      final long processInstanceKey,
      final Set<String> tags,
      final DirectBuffer businessId) {
    return new ProcessInstanceRecord()
        .setBpmnProcessId(process.getBpmnProcessId())
        .setVersion(process.getVersion())
        .setProcessDefinitionKey(process.getKey())
        .setProcessInstanceKey(processInstanceKey)
        .setRootProcessInstanceKey(processInstanceKey)
        .setStorageOrdinal(storageOrdinalProvider.getStorageOrdinal())
        .setBpmnElementType(BpmnElementType.PROCESS)
        .setElementId(process.getProcess().getId())
        .setFlowScopeKey(-1)
        .setTenantId(process.getTenantId())
        .setTags(tags)
        .setBusinessId(businessId);
  }

  private Either<Rejection, DeployedProcess> getProcess(
      final DirectBuffer bpmnProcessId, final String tenantId) {
    final DeployedProcess process =
        processState.getLatestActiveProcessVersionByProcessId(bpmnProcessId, tenantId);
    if (process != null) {
      return Either.right(process);
    } else {
      return Either.left(
          new Rejection(
              RejectionType.NOT_FOUND,
              String.format(ERROR_MESSAGE_NOT_FOUND_BY_PROCESS, bufferAsString(bpmnProcessId))));
    }
  }

  private Either<Rejection, DeployedProcess> getProcess(
      final DirectBuffer bpmnProcessId, final int version, final String tenantId) {
    final DeployedProcess process =
        processState.getProcessByProcessIdAndVersion(bpmnProcessId, version, tenantId);
    if (process != null) {
      return Either.right(process);
    } else {
      return Either.left(
          new Rejection(
              RejectionType.NOT_FOUND,
              String.format(
                  ERROR_MESSAGE_NOT_FOUND_BY_PROCESS_AND_VERSION,
                  bufferAsString(bpmnProcessId),
                  version)));
    }
  }

  private Either<Rejection, DeployedProcess> getProcess(
      final DirectBuffer bpmnProcessId, final String versionTag, final String tenantId) {
    final DeployedProcess process =
        processState.getProcessByProcessIdAndVersionTag(bpmnProcessId, versionTag, tenantId);
    if (process != null) {
      return Either.right(process);
    } else {
      return Either.left(
          new Rejection(
              RejectionType.NOT_FOUND,
              String.format(
                  ERROR_MESSAGE_NOT_FOUND_BY_PROCESS_AND_VERSION_TAG,
                  bufferAsString(bpmnProcessId),
                  versionTag)));
    }
  }

  private Either<Rejection, DeployedProcess> getProcess(final long key, final String tenantId) {
    final DeployedProcess process = processState.getProcessByKeyAndTenant(key, tenantId);
    if (process != null) {
      return Either.right(process);
    } else {
      return Either.left(
          new Rejection(
              RejectionType.NOT_FOUND, String.format(ERROR_MESSAGE_NOT_FOUND_BY_KEY, key)));
    }
  }

  public Either<Rejection, DeployedProcess> isAuthorized(
      final TypedRecord<ProcessInstanceCreationRecord> command,
      final DeployedProcess deployedProcess) {
    final var processId = bufferAsString(deployedProcess.getBpmnProcessId());
    return cslCheck.checkAuthorizationAndTenant(
        command,
        RequiredAuthorization.of(
            b ->
                b.resourceType(
                        AuthzModelMapper.fromProtocol(AuthorizationResourceType.PROCESS_DEFINITION))
                    .permissionType(
                        AuthzModelMapper.fromProtocol(PermissionType.CREATE_PROCESS_INSTANCE))
                    .resourceId(processId)),
        deployedProcess,
        AuthorizationRejectionMapper.forbidden(
            PermissionType.CREATE_PROCESS_INSTANCE, AuthorizationResourceType.PROCESS_DEFINITION),
        command.getValue().getTenantId(),
        new Rejection(
            RejectionType.NOT_FOUND,
            ERROR_MESSAGE_PROCESS_NOT_FOUND.formatted(
                command.getValue().getProcessDefinitionKey())));
  }

  public Either<Rejection, DeployedProcess> validateCommand(
      final ProcessInstanceCreationRecord command, final DeployedProcess deployedProcess) {
    final var process = deployedProcess.getProcess();
    final var startInstructions = command.startInstructions();
    final var runtimeInstructions = command.runtimeInstructions();
    final var tags = command.getTags();
    final var businessId = command.getBusinessId();

    return validateHasNoneStartEventOrStartInstructions(process, startInstructions)
        .flatMap(valid -> validateElementsExist(process, startInstructions))
        .flatMap(valid -> validateElementsNotInsideMultiInstance(process, startInstructions))
        .flatMap(valid -> validateTargetsSupportedElementType(process, startInstructions))
        .flatMap(
            valid -> validateElementNotBelongingToEventBasedGateway(process, startInstructions))
        .flatMap(valid -> validateRuntimeInstructions(process, runtimeInstructions))
        .flatMap(valid -> validateTags(tags))
        .flatMap(valid -> validateBusinessIdFormat(businessId))
        .flatMap(
            valid ->
                validateBusinessIdUniqueness(
                    businessId,
                    bufferAsString(deployedProcess.getBpmnProcessId()),
                    command.getTenantId()))
        .map(valid -> deployedProcess);
  }

  public void updateCreationRecord(
      final ProcessInstanceCreationRecord record,
      final ProcessInstanceRecord processInstance,
      final DeployedProcess deployedProcess) {
    record
        .setProcessInstanceKey(processInstance.getProcessInstanceKey())
        .setRootProcessInstanceKey(processInstance.getRootProcessInstanceKey())
        .setStorageOrdinal(processInstance.getStorageOrdinal())
        .setBpmnProcessId(processInstance.getBpmnProcessId())
        .setVersion(processInstance.getVersion())
        .setProcessDefinitionKey(processInstance.getProcessDefinitionKey());
    final DirectBuffer processName = deployedProcess.getProcess().getName();
    if (processName != null) {
      record.setProcessName(processName);
    }
  }

  public void setVariablesFromDocument(
      final ProcessInstanceRecord processInstance, final DirectBuffer variablesBuffer)
      throws VariableValidationException {
    variableBehavior.mergeLocalDocument(
        processInstance.getProcessInstanceKey(),
        processInstance.getProcessDefinitionKey(),
        processInstance.getProcessInstanceKey(),
        processInstance.getRootProcessInstanceKey(),
        processInstance.getStorageOrdinal(),
        processInstance.getBpmnProcessIdBuffer(),
        processInstance.getTenantId(),
        variablesBuffer);
  }

  public void activateElementsForStartInstructions(
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions,
      final DeployedProcess process,
      final ProcessInstanceRecord processInstance) {

    startInstructions.forEach(
        instruction -> {
          final var element = process.getProcess().getElementById(instruction.getElementId());
          elementActivationBehavior.activateElement(processInstance, element);
        });
  }

  private Either<Rejection, ?> validateHasNoneStartEventOrStartInstructions(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions) {

    if (process.getNoneStartEvent() != null || !startInstructions.isEmpty()) {
      return VALID;
    } else {
      return Either.left(
          new Rejection(RejectionType.INVALID_STATE, ERROR_MESSAGE_NO_NONE_START_EVENT));
    }
  }

  private Either<Rejection, ?> validateElementsExist(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions) {

    return startInstructions.stream()
        .map(ProcessInstanceCreationStartInstruction::getElementId)
        .filter(elementId -> !isElementOfProcess(process, elementId))
        .findAny()
        .map(
            elementId ->
                Either.left(
                    new Rejection(
                        RejectionType.INVALID_ARGUMENT,
                        "Expected to create instance of process with start instructions but no element found with id '%s'."
                            .formatted(elementId))))
        .orElse(VALID);
  }

  private boolean isElementOfProcess(final ExecutableProcess process, final String elementId) {
    return process.getElementById(wrapString(elementId)) != null;
  }

  private Either<Rejection, ?> validateElementsNotInsideMultiInstance(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions) {

    return startInstructions.stream()
        .map(ProcessInstanceCreationStartInstruction::getElementId)
        .filter(elementId -> isElementInsideMultiInstance(process, elementId))
        .findAny()
        .map(
            elementId ->
                Either.left(
                    new Rejection(
                        RejectionType.INVALID_ARGUMENT,
                        "Expected to create instance of process with start instructions but the element with id '%s' is inside a multi-instance subprocess. The creation of elements inside a multi-instance subprocess is not supported."
                            .formatted(elementId))))
        .orElse(VALID);
  }

  private boolean isElementInsideMultiInstance(
      final ExecutableProcess process, final String elementId) {
    final var element = process.getElementById(wrapString(elementId));
    return element != null && hasMultiInstanceScope(element);
  }

  private boolean hasMultiInstanceScope(final ExecutableFlowElement flowElement) {
    final var flowScope = flowElement.getFlowScope();
    if (flowScope == null) {
      return false;
    }

    if (flowScope.getElementType() == BpmnElementType.MULTI_INSTANCE_BODY) {
      return true;
    } else {
      return hasMultiInstanceScope(flowScope);
    }
  }

  private Either<Rejection, ?> validateTargetsSupportedElementType(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions) {

    return startInstructions.stream()
        .map(
            instruction ->
                new ElementIdAndType(
                    instruction.getElementId(),
                    process.getElementById(instruction.getElementIdBuffer()).getElementType()))
        .filter(
            elementIdAndType -> UNSUPPORTED_ELEMENT_TYPES.contains(elementIdAndType.elementType))
        .findAny()
        .map(
            elementIdAndType ->
                Either.left(
                    new Rejection(
                        RejectionType.INVALID_ARGUMENT,
                        ("Expected to create instance of process with start instructions but the element with id '%s' targets unsupported element type '%s'. "
                                + "Supported element types are: %s")
                            .formatted(
                                elementIdAndType.elementId,
                                elementIdAndType.elementType,
                                Arrays.stream(BpmnElementType.values())
                                    .filter(
                                        elementType ->
                                            !UNSUPPORTED_ELEMENT_TYPES.contains(elementType))
                                    .collect(Collectors.toSet())))))
        .orElse(VALID);
  }

  private Either<Rejection, ?> validateElementNotBelongingToEventBasedGateway(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationStartInstruction> startInstructions) {

    return startInstructions.stream()
        .map(ProcessInstanceCreationStartInstruction::getElementId)
        .filter(elementId -> doesElementBelongToAnEventBasedGateway(process, elementId))
        .findAny()
        .map(
            elementId ->
                Either.left(
                    new Rejection(
                        RejectionType.INVALID_ARGUMENT,
                        "Expected to create instance of process with start instructions but the element with id '%s' belongs to an event-based gateway. The creation of elements belonging to an event-based gateway is not supported."
                            .formatted(elementId))))
        .orElse(VALID);
  }

  private Either<Rejection, ?> validateRuntimeInstructions(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationRuntimeInstruction> runtimeInstructions) {
    return validateStubCallActivitiesInstructions(runtimeInstructions)
        .flatMap(valid -> validateTerminateInstructionsHaveNoProcessIds(runtimeInstructions))
        .flatMap(
            valid -> validateRuntimeInstructionAfterElementsExist(process, runtimeInstructions));
  }

  private Either<Rejection, ?> validateStubCallActivitiesInstructions(
      final ArrayProperty<ProcessInstanceCreationRuntimeInstruction> runtimeInstructions) {

    final var stubInstructions =
        runtimeInstructions.stream()
            .filter(
                instruction -> instruction.getType() == RuntimeInstructionType.STUB_CALL_ACTIVITIES)
            .toList();

    if (stubInstructions.size() > 1) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with at most one runtime instruction 'STUB_CALL_ACTIVITIES' but got %d."
                  .formatted(stubInstructions.size())));
    }

    if (stubInstructions.isEmpty()) {
      return VALID;
    }

    final var instruction = stubInstructions.getFirst();
    final var processIds = instruction.getBpmnProcessIds();
    final var afterElementId = instruction.getAfterElementId();

    if (processIds.isEmpty()) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but no process ids were given."));
    }
    if (processIds.stream().anyMatch(String::isBlank)) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but a process id is blank."));
    }
    if (!afterElementId.isEmpty()) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with runtime instruction 'STUB_CALL_ACTIVITIES' but it must not have an after element id, got '%s'."
                  .formatted(afterElementId)));
    }
    return VALID;
  }

  private Either<Rejection, ?> validateTerminateInstructionsHaveNoProcessIds(
      final ArrayProperty<ProcessInstanceCreationRuntimeInstruction> runtimeInstructions) {

    final var hasProcessIds =
        runtimeInstructions.stream()
            .filter(
                instruction ->
                    instruction.getType() == RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
            .anyMatch(instruction -> !instruction.getBpmnProcessIds().isEmpty());

    if (hasProcessIds) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with runtime instruction 'TERMINATE_PROCESS_INSTANCE' but it must not have process ids."));
    }
    return VALID;
  }

  private Either<Rejection, ?> validateRuntimeInstructionAfterElementsExist(
      final ExecutableProcess process,
      final ArrayProperty<ProcessInstanceCreationRuntimeInstruction> runtimeInstructions) {

    final var unknownIds =
        runtimeInstructions.stream()
            .filter(
                instruction ->
                    instruction.getType() == RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
            .map(ProcessInstanceCreationRuntimeInstruction::getAfterElementId)
            .filter(elementId -> !isElementOfProcess(process, elementId))
            .distinct()
            .toList();

    if (unknownIds.isEmpty()) {
      return VALID;
    }

    final var processId = bufferAsString(process.getId());
    if (unknownIds.size() <= MAX_REPORTED_INVALID_ELEMENT_IDS) {
      final var joined = unknownIds.stream().collect(Collectors.joining("', '", "'", "'"));
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with runtime instructions but no element found with id %s in process definition '%s'."
                  .formatted(joined, processId)));
    }

    final var head = unknownIds.subList(0, MAX_REPORTED_INVALID_ELEMENT_IDS);
    final var remaining = unknownIds.size() - MAX_REPORTED_INVALID_ELEMENT_IDS;
    final var joined = head.stream().collect(Collectors.joining("', '", "'", "'"));
    return Either.left(
        new Rejection(
            RejectionType.INVALID_ARGUMENT,
            "Expected to create instance of process with runtime instructions but no element found with id %s and %d more in process definition '%s'."
                .formatted(joined, remaining, processId)));
  }

  private Either<Rejection, ?> validateTags(final Set<String> tags) {
    if (tags.size() > TagUtil.MAX_NUMBER_OF_TAGS) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              String.format(
                  "Expected to create instance of process with tags, but the number of tags exceeds the limit of %s.",
                  TagUtil.MAX_NUMBER_OF_TAGS)));
    }

    final List<String> invalidTags = tags.stream().filter(tag -> !TagUtil.isValidTag(tag)).toList();
    if (!invalidTags.isEmpty()) {
      return Either.left(
          new Rejection(
              RejectionType.INVALID_ARGUMENT,
              "Expected to create instance of process with tags, but the tags '%s' are invalid. %s"
                  .formatted(String.join("', '", invalidTags), TagUtil.TAG_FORMAT_DESCRIPTION)));
    }

    return VALID;
  }

  private Either<Rejection, ?> validateBusinessIdFormat(final String businessId) {
    return BusinessIdValidator.validate(businessId)
        .mapLeft(
            reason ->
                new Rejection(
                    RejectionType.INVALID_ARGUMENT,
                    "Expected to create instance of process with a valid business id, but the business id %s."
                        .formatted(reason)));
  }

  private Either<Rejection, ?> validateBusinessIdUniqueness(
      final String businessId, final String processDefinitionId, final String tenantId) {
    // If the uniqueness check is disabled or if no business id is provided, skip validation
    if (!businessIdUniquenessEnabled || businessId == null || businessId.isEmpty()) {
      return VALID;
    }

    // Check if a process instance with this business id already exists
    if (elementInstanceState.hasActiveProcessInstanceWithBusinessId(
        businessId, processDefinitionId, tenantId, bannedInstanceState::isProcessInstanceBanned)) {
      return Either.left(
          new Rejection(
              RejectionType.ALREADY_EXISTS,
              String.format(
                  ERROR_MESSAGE_BUSINESS_ID_ALREADY_EXISTS, businessId, processDefinitionId)));
    }

    return VALID;
  }

  private boolean doesElementBelongToAnEventBasedGateway(
      final ExecutableProcess process, final String elementId) {
    final ExecutableFlowNode element = process.getElementById(elementId, ExecutableFlowNode.class);
    return element.getIncoming().stream()
        .map(ExecutableSequenceFlow::getSource)
        .anyMatch(
            flowNode -> flowNode.getElementType().equals(BpmnElementType.EVENT_BASED_GATEWAY));
  }

  private record ElementIdAndType(String elementId, BpmnElementType elementType) {}
}

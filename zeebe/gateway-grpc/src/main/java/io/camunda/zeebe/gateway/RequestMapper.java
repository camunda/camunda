/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;

import io.camunda.zeebe.gateway.cmd.InvalidBusinessIdException;
import io.camunda.zeebe.gateway.cmd.InvalidTenantRequestException;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerAssignProcessInstanceBusinessIdRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerBroadcastSignalRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCancelProcessInstanceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCompleteJobRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCreateProcessInstanceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCreateProcessInstanceWithResultRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerDeleteResourceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerDeployResourceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerEvaluateConditionalRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerEvaluateDecisionRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerFailJobRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerMigrateProcessInstanceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerModifyProcessInstanceRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerPublishMessageRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerResolveIncidentRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerResumeProcessDefinitionRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerSetVariablesRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerSuspendProcessDefinitionRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerThrowErrorRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUpdateJobRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUpdateJobRetriesRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUpdateJobTimeoutRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.AssignProcessInstanceBusinessIdRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.BroadcastSignalRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.CancelProcessInstanceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.CompleteJobRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.CreateProcessInstanceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.CreateProcessInstanceWithResultRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.DeleteResourceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.DeployProcessRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.DeployResourceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.EvaluateConditionalRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.EvaluateDecisionRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.FailJobRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.MigrateProcessInstanceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ModifyProcessInstanceRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ProcessRequestObject;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.PublishMessageRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ResolveIncidentRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.Resource;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ResumeProcessDefinitionRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.SetVariablesRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.StreamActivatedJobsRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.SuspendProcessDefinitionRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ThrowErrorRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.UpdateJobPriorityRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.UpdateJobRetriesRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.UpdateJobTimeoutRequest;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResult;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultActivateElement;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultCorrections;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationProperties;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationPropertiesImpl;
import io.camunda.zeebe.protocol.record.value.JobResultType;
import io.camunda.zeebe.protocol.record.value.TenantFilter;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.apache.commons.lang3.StringUtils;

public final class RequestMapper extends RequestUtil {

  private static final Pattern TENANT_ID_MASK = Pattern.compile("^[\\w\\.-]{1,31}$");
  private static final int MAX_BUSINESS_ID_LENGTH = 256;
  private static boolean isMultiTenancyEnabled = false;
  private static VariableNameLimits variableNameLimits = VariableNameLimits.DEFAULT;

  /**
   * Sets whether multi-tenancy is enabled or not. This typically does not change at runtime. We
   * need it during mapping, but it's hard to pass along in the mapper functions.
   *
   * <p>Expected to only be called by the constructor of {@link EndpointManager}, and from tests.
   *
   * @param isEnabled true when multi-tenancy is enabled, otherwise false
   */
  public static void setMultiTenancyEnabled(final boolean isEnabled) {
    isMultiTenancyEnabled = isEnabled;
  }

  public static void setVariableNameLimits(final VariableNameLimits variableNameLimits) {
    RequestMapper.variableNameLimits = variableNameLimits;
  }

  public static BrokerDeployResourceRequest toDeployProcessRequest(
      final DeployProcessRequest grpcRequest) {
    ensureTenantIdSet("DeployProcess", TenantOwned.DEFAULT_TENANT_IDENTIFIER);
    final BrokerDeployResourceRequest brokerRequest = new BrokerDeployResourceRequest();

    for (final ProcessRequestObject process : grpcRequest.getProcessesList()) {
      brokerRequest.addResource(process.getName(), process.getDefinition().toByteArray());
    }
    brokerRequest.setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER);

    return brokerRequest;
  }

  public static BrokerDeployResourceRequest toDeployResourceRequest(
      final DeployResourceRequest grpcRequest) {
    final BrokerDeployResourceRequest brokerRequest = new BrokerDeployResourceRequest();

    final String tenantId = grpcRequest.getTenantId();
    brokerRequest.setTenantId(ensureTenantIdSet("DeployResource", tenantId));

    for (final Resource resource : grpcRequest.getResourcesList()) {
      brokerRequest.addResource(resource.getName(), resource.getContent().toByteArray());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerPublishMessageRequest toPublishMessageRequest(
      final PublishMessageRequest grpcRequest) {
    if (StringUtils.isBlank(grpcRequest.getName())) {
      throw new IllegalArgumentException(
          "Expected to publish message with a non-empty name, but no name was provided");
    }
    final BrokerPublishMessageRequest brokerRequest =
        new BrokerPublishMessageRequest(grpcRequest.getName(), grpcRequest.getCorrelationKey());

    brokerRequest
        .setMessageId(grpcRequest.getMessageId())
        .setTimeToLive(grpcRequest.getTimeToLive())
        .setVariables(ensureJsonSet(grpcRequest.getVariables()))
        .setTenantId(ensureTenantIdSet("PublishMessage", grpcRequest.getTenantId()))
        .setBusinessId(ensureBusinessIdValid(grpcRequest.getBusinessId()));
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerUpdateJobRetriesRequest toUpdateJobRetriesRequest(
      final UpdateJobRetriesRequest grpcRequest) {
    final var brokerRequest =
        new BrokerUpdateJobRetriesRequest(grpcRequest.getJobKey(), grpcRequest.getRetries());
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerUpdateJobTimeoutRequest toUpdateJobTimeoutRequest(
      final UpdateJobTimeoutRequest grpcRequest) {
    final var brokerRequest =
        new BrokerUpdateJobTimeoutRequest(grpcRequest.getJobKey(), grpcRequest.getTimeout());
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerUpdateJobRequest toUpdateJobPriorityRequest(
      final UpdateJobPriorityRequest grpcRequest) {
    if (!grpcRequest.hasPriority()) {
      throw new IllegalArgumentException(
          "Expected to update job priority, but priority must be provided");
    }
    final var brokerRequest =
        new BrokerUpdateJobRequest(grpcRequest.getJobKey(), null, null, grpcRequest.getPriority());
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerFailJobRequest toFailJobRequest(final FailJobRequest grpcRequest) {
    final var brokerRequest =
        new BrokerFailJobRequest(
                grpcRequest.getJobKey(), grpcRequest.getRetries(), grpcRequest.getRetryBackOff())
            .setErrorMessage(grpcRequest.getErrorMessage())
            .setVariables(ensureJsonSet(grpcRequest.getVariables()));
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerThrowErrorRequest toThrowErrorRequest(final ThrowErrorRequest grpcRequest) {
    final var brokerRequest =
        new BrokerThrowErrorRequest(grpcRequest.getJobKey(), grpcRequest.getErrorCode())
            .setErrorMessage(grpcRequest.getErrorMessage())
            .setVariables(ensureJsonSet(grpcRequest.getVariables()));
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerCompleteJobRequest toCompleteJobRequest(
      final CompleteJobRequest grpcRequest) {

    final var brokerRequest =
        new BrokerCompleteJobRequest(
            grpcRequest.getJobKey(),
            ensureJsonSet(grpcRequest.getVariables()),
            getJobResultOrDefault(grpcRequest),
            variableNameLimits);
    if (grpcRequest.hasJobLeaseToken()) {
      brokerRequest.setJobLeaseToken(grpcRequest.getJobLeaseToken());
    }
    if (grpcRequest.hasBusinessId()) {
      brokerRequest.setBusinessId(ensureRequiredBusinessIdValid(grpcRequest.getBusinessId()));
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  private static JobResult getJobResultOrDefault(final CompleteJobRequest request) {
    if (!request.hasResult()) {
      return null;
    }

    return switch (request.getResult().getType()) {
      case "userTask" -> getUserTaskJobResult(request.getResult());
      case "adHocSubProcess" -> getAdHocSubProcessJobResult(request.getResult());
      default -> getUserTaskJobResult(request.getResult());
    };
  }

  private static JobResult getUserTaskJobResult(final GatewayOuterClass.JobResult result) {
    if (!result.hasCorrections()) {
      return new JobResult()
          .setType(JobResultType.from(result.getType()))
          .setDenied(result.getDenied())
          .setDeniedReason(result.getDeniedReason());
    }

    final JobResultCorrections corrections = new JobResultCorrections();
    final List<String> correctedAttributes = new ArrayList<>();

    final GatewayOuterClass.JobResultCorrections requestCorrections = result.getCorrections();

    if (requestCorrections.hasAssignee()) {
      corrections.setAssignee(requestCorrections.getAssignee());
      correctedAttributes.add(UserTaskRecord.ASSIGNEE);
    }
    if (requestCorrections.hasDueDate()) {
      corrections.setDueDate(requestCorrections.getDueDate());
      correctedAttributes.add(UserTaskRecord.DUE_DATE);
    }
    if (requestCorrections.hasFollowUpDate()) {
      corrections.setFollowUpDate(requestCorrections.getFollowUpDate());
      correctedAttributes.add(UserTaskRecord.FOLLOW_UP_DATE);
    }
    if (requestCorrections.hasCandidateUsers()) {
      corrections.setCandidateUsersList(requestCorrections.getCandidateUsers().getValuesList());
      correctedAttributes.add(UserTaskRecord.CANDIDATE_USERS);
    }
    if (requestCorrections.hasCandidateGroups()) {
      corrections.setCandidateGroupsList(requestCorrections.getCandidateGroups().getValuesList());
      correctedAttributes.add(UserTaskRecord.CANDIDATE_GROUPS);
    }
    if (requestCorrections.hasPriority()) {
      corrections.setPriority(requestCorrections.getPriority());
      correctedAttributes.add(UserTaskRecord.PRIORITY);
    }

    return new JobResult()
        .setType(JobResultType.from(result.getType()))
        .setDenied(result.getDenied())
        .setDeniedReason(result.getDeniedReason())
        .setCorrections(corrections)
        .setCorrectedAttributes(correctedAttributes);
  }

  private static JobResult getAdHocSubProcessJobResult(final GatewayOuterClass.JobResult result) {
    final JobResult jobResult = new JobResult();
    jobResult
        .setType(JobResultType.from(result.getType()))
        .setCompletionConditionFulfilled(result.getIsCompletionConditionFulfilled())
        .setCancelRemainingInstances(result.getIsCancelRemainingInstances());
    result.getActivateElementsList().stream()
        .map(
            element -> {
              final var activateElement =
                  new JobResultActivateElement().setElementId(element.getElementId());
              if (!element.getVariables().isEmpty()) {
                activateElement.setVariables(
                    new UnsafeBuffer(MsgPackConverter.convertToMsgPack(element.getVariables())));
              }
              return activateElement;
            })
        .forEach(jobResult::addActivateElement);
    return jobResult;
  }

  public static BrokerCreateProcessInstanceRequest toCreateProcessInstanceRequest(
      final CreateProcessInstanceRequest grpcRequest) {
    final var brokerRequest = new BrokerCreateProcessInstanceRequest(variableNameLimits);

    brokerRequest
        .setBpmnProcessId(grpcRequest.getBpmnProcessId())
        .setKey(grpcRequest.getProcessDefinitionKey())
        .setVersion(grpcRequest.getVersion())
        .setTenantId(ensureTenantIdSet("CreateProcessInstance", grpcRequest.getTenantId()))
        .setVariables(ensureJsonSet(grpcRequest.getVariables()))
        .setStartInstructions(grpcRequest.getStartInstructionsList())
        .setRuntimeInstructions(grpcRequest.getRuntimeInstructionsList())
        .setTags(Set.copyOf(grpcRequest.getTagsList()))
        .setBusinessId(ensureBusinessIdValid(grpcRequest.getBusinessId()));

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    if (grpcRequest.hasVersionTag()) {
      brokerRequest
          .setVersionTag(ensureVersionTagValid(grpcRequest.getVersionTag()))
          .setVersion(versionOrLatestIfUnset(grpcRequest.getVersion()));
    }

    return brokerRequest;
  }

  public static BrokerCreateProcessInstanceWithResultRequest
      toCreateProcessInstanceWithResultRequest(
          final CreateProcessInstanceWithResultRequest grpcRequest) {
    final var brokerRequest = new BrokerCreateProcessInstanceWithResultRequest(variableNameLimits);

    final var request = grpcRequest.getRequest();

    brokerRequest
        .setBpmnProcessId(request.getBpmnProcessId())
        .setKey(request.getProcessDefinitionKey())
        .setVersion(request.getVersion())
        .setTenantId(ensureTenantIdSet("CreateProcessInstanceWithResult", request.getTenantId()))
        .setVariables(ensureJsonSet(request.getVariables()))
        .setStartInstructions(request.getStartInstructionsList())
        .setRuntimeInstructions(request.getRuntimeInstructionsList())
        .setTags(Set.copyOf(request.getTagsList()))
        .setFetchVariables(grpcRequest.getFetchVariablesList())
        .setBusinessId(ensureBusinessIdValid(request.getBusinessId()));

    if (request.hasOperationReference()) {
      brokerRequest.setOperationReference(request.getOperationReference());
    }
    if (request.hasVersionTag()) {
      brokerRequest
          .setVersionTag(ensureVersionTagValid(request.getVersionTag()))
          .setVersion(versionOrLatestIfUnset(request.getVersion()));
    }
    return brokerRequest;
  }

  public static BrokerEvaluateDecisionRequest toEvaluateDecisionRequest(
      final EvaluateDecisionRequest grpcRequest) {
    final BrokerEvaluateDecisionRequest brokerRequest = new BrokerEvaluateDecisionRequest();

    brokerRequest
        .setDecisionId(grpcRequest.getDecisionId())
        .setDecisionKey(grpcRequest.getDecisionKey())
        .setVariables(ensureJsonSet(grpcRequest.getVariables()))
        .setTenantId(ensureTenantIdSet("EvaluateDecision", grpcRequest.getTenantId()));
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerCancelProcessInstanceRequest toCancelProcessInstanceRequest(
      final CancelProcessInstanceRequest grpcRequest) {
    final var brokerRequest = new BrokerCancelProcessInstanceRequest();
    brokerRequest.setProcessInstanceKey(grpcRequest.getProcessInstanceKey());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerSetVariablesRequest toSetVariablesRequest(
      final SetVariablesRequest grpcRequest) {
    final var brokerRequest = new BrokerSetVariablesRequest();

    brokerRequest.setElementInstanceKey(grpcRequest.getElementInstanceKey());
    brokerRequest.setVariables(ensureJsonSet(grpcRequest.getVariables()));
    brokerRequest.setLocal(grpcRequest.getLocal());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerActivateJobsRequest toActivateJobsRequest(
      final ActivateJobsRequest grpcRequest) {

    final List<String> tenantIds;
    final var tenantFilter =
        switch (grpcRequest.getTenantFilter()) {
          case ASSIGNED -> {
            // When ASSIGNED, tenant IDs will be determined from authorized tenants, not from
            // request
            tenantIds = List.of();
            yield TenantFilter.ASSIGNED;
          }
          case PROVIDED -> {
            tenantIds = ensureTenantIdsSet("ActivateJobs", grpcRequest.getTenantIdsList());
            yield TenantFilter.PROVIDED;
          }
          case UNRECOGNIZED ->
              throw new IllegalArgumentException(
                  "Unrecognized tenantFilter option; expected one of ASSIGNED or PROVIDED.");
        };

    return new BrokerActivateJobsRequest(grpcRequest.getType())
        .setTimeout(grpcRequest.getTimeout())
        .setWorker(grpcRequest.getWorker())
        .setMaxJobsToActivate(grpcRequest.getMaxJobsToActivate())
        .setVariables(grpcRequest.getFetchVariableList())
        .setTenantIds(tenantIds)
        .setTenantFilter(tenantFilter)
        .setWithLease(grpcRequest.getWithLease());
  }

  public static BrokerResolveIncidentRequest toResolveIncidentRequest(
      final ResolveIncidentRequest grpcRequest) {
    final var brokerRequest = new BrokerResolveIncidentRequest(grpcRequest.getIncidentKey());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest;
  }

  public static BrokerModifyProcessInstanceRequest toModifyProcessInstanceRequest(
      final ModifyProcessInstanceRequest grpcRequest) {
    final var brokerRequest =
        new BrokerModifyProcessInstanceRequest()
            .setProcessInstanceKey(grpcRequest.getProcessInstanceKey())
            .addActivateInstructions(grpcRequest.getActivateInstructionsList())
            .addMoveInstructions(grpcRequest.getMoveInstructionsList())
            .addTerminateInstructions(grpcRequest.getTerminateInstructionsList());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerMigrateProcessInstanceRequest toMigrateProcessInstanceRequest(
      final MigrateProcessInstanceRequest grpcRequest) {
    final var brokerRequest =
        new BrokerMigrateProcessInstanceRequest()
            .setProcessInstanceKey(grpcRequest.getProcessInstanceKey())
            .setTargetProcessDefinitionKey(
                grpcRequest.getMigrationPlan().getTargetProcessDefinitionKey())
            .addMappingInstructions(grpcRequest.getMigrationPlan().getMappingInstructionsList());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerAssignProcessInstanceBusinessIdRequest
      toAssignProcessInstanceBusinessIdRequest(
          final AssignProcessInstanceBusinessIdRequest grpcRequest) {
    final var brokerRequest =
        new BrokerAssignProcessInstanceBusinessIdRequest()
            .setProcessInstanceKey(grpcRequest.getProcessInstanceKey())
            .setBusinessId(ensureRequiredBusinessIdValid(grpcRequest.getBusinessId()));
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerDeleteResourceRequest toDeleteResourceRequest(
      final DeleteResourceRequest grpcRequest) {
    final var brokerRequest =
        new BrokerDeleteResourceRequest()
            .setResourceKey(grpcRequest.getResourceKey())
            .setDeleteHistory(grpcRequest.getDeleteHistory());

    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerSuspendProcessDefinitionRequest toSuspendProcessDefinitionRequest(
      final SuspendProcessDefinitionRequest grpcRequest) {
    final var selection =
        toValidProcessDefinitionSelection(
            "SuspendProcessDefinition",
            grpcRequest.getProcessDefinitionKey(),
            grpcRequest.getBpmnProcessId(),
            grpcRequest.hasVersion(),
            grpcRequest.getVersion(),
            grpcRequest.getTenantId());
    return new BrokerSuspendProcessDefinitionRequest()
        .setProcessDefinitionKey(selection.processDefinitionKey())
        .setBpmnProcessId(selection.bpmnProcessId())
        .setVersion(selection.version())
        .setTenantId(selection.tenantId())
        .setIncludeProcessInstances(grpcRequest.getIncludeProcessInstances());
  }

  public static BrokerResumeProcessDefinitionRequest toResumeProcessDefinitionRequest(
      final ResumeProcessDefinitionRequest grpcRequest) {
    final var selection =
        toValidProcessDefinitionSelection(
            "ResumeProcessDefinition",
            grpcRequest.getProcessDefinitionKey(),
            grpcRequest.getBpmnProcessId(),
            grpcRequest.hasVersion(),
            grpcRequest.getVersion(),
            grpcRequest.getTenantId());
    return new BrokerResumeProcessDefinitionRequest()
        .setProcessDefinitionKey(selection.processDefinitionKey())
        .setBpmnProcessId(selection.bpmnProcessId())
        .setVersion(selection.version())
        .setTenantId(selection.tenantId())
        .setIncludeProcessInstances(grpcRequest.getIncludeProcessInstances());
  }

  /**
   * Selects the process definition versions to suspend or resume. A key identifies exactly one
   * version, so the version and tenant can only be set together with the BPMN process id. Without a
   * version, all versions of the BPMN process id are selected, which the broker expects as {@code
   * -1}. A key request keeps the default tenant id, like the REST path, because the key already
   * determines the tenant.
   */
  private static ProcessDefinitionSelection toValidProcessDefinitionSelection(
      final String commandName,
      final long processDefinitionKey,
      final String bpmnProcessId,
      final boolean hasVersion,
      final int version,
      final String tenantId) {
    final boolean hasKey = processDefinitionKey != 0;
    final boolean hasBpmnProcessId = !StringUtils.isBlank(bpmnProcessId);

    if (hasKey == hasBpmnProcessId) {
      throw new IllegalArgumentException(
          "Expected to %s by either a process definition key or a BPMN process id, but %s"
              .formatted(commandName, hasKey ? "both were provided" : "neither was provided"));
    }

    if (hasKey) {
      if (processDefinitionKey < 0) {
        throw new IllegalArgumentException(
            "Expected to %s with a positive process definition key, but got '%d'"
                .formatted(commandName, processDefinitionKey));
      }
      if (hasVersion || !StringUtils.isBlank(tenantId)) {
        throw new IllegalArgumentException(
            "Expected to %s by process definition key without a version or tenant id, but one was provided. The version and tenant id can only be set together with a BPMN process id"
                .formatted(commandName));
      }
      return new ProcessDefinitionSelection(
          processDefinitionKey, "", -1, TenantOwned.DEFAULT_TENANT_IDENTIFIER);
    }

    if (hasVersion && version < 1) {
      throw new IllegalArgumentException(
          "Expected to %s with a positive version, but got '%d'".formatted(commandName, version));
    }
    return new ProcessDefinitionSelection(
        -1L, bpmnProcessId, hasVersion ? version : -1, ensureTenantIdSet(commandName, tenantId));
  }

  public static BrokerBroadcastSignalRequest toBroadcastSignalRequest(
      final BroadcastSignalRequest grpcRequest) {
    final var brokerRequest =
        new BrokerBroadcastSignalRequest(grpcRequest.getSignalName())
            .setVariables(ensureJsonSet(grpcRequest.getVariables()))
            .setTenantId(ensureTenantIdSet("BroadcastSignal", grpcRequest.getTenantId()));
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }
    return brokerRequest;
  }

  public static BrokerEvaluateConditionalRequest toEvaluateConditionalRequest(
      final EvaluateConditionalRequest grpcRequest) {
    final BrokerEvaluateConditionalRequest brokerRequest = new BrokerEvaluateConditionalRequest();

    if (grpcRequest.hasProcessDefinitionKey()) {
      brokerRequest.setProcessDefinitionKey(grpcRequest.getProcessDefinitionKey());
    }
    if (grpcRequest.hasOperationReference()) {
      brokerRequest.setOperationReference(grpcRequest.getOperationReference());
    }

    return brokerRequest
        .setVariables(ensureJsonSet(grpcRequest.getVariables()))
        .setTenantId(ensureTenantIdSet("EvaluateConditional", grpcRequest.getTenantId()));
  }

  public static JobActivationProperties toJobActivationProperties(
      final StreamActivatedJobsRequest request, final Map<String, Object> claims) {

    final List<String> tenantIds;
    final var tenantFilter =
        switch (convertTenantFilter(request.getTenantFilter())) {
          case ASSIGNED -> {
            tenantIds = List.of();
            yield TenantFilter.ASSIGNED;
          }
          case PROVIDED -> {
            tenantIds = ensureTenantIdsSet("StreamActivatedJobs", request.getTenantIdsList());
            yield TenantFilter.PROVIDED;
          }
        };

    final JobActivationPropertiesImpl jobActivationProperties = new JobActivationPropertiesImpl();
    final DirectBuffer worker = wrapString(request.getWorker());
    jobActivationProperties
        .setWorker(worker, 0, worker.capacity())
        .setTimeout(request.getTimeout())
        .setFetchVariables(
            request.getFetchVariableList().stream()
                .map(StringValue::new)
                .collect(Collectors.toUnmodifiableSet()))
        .setTenantIds(tenantIds)
        .setTenantFilter(tenantFilter)
        .setClaims(claims)
        .setWithLease(request.getWithLease());

    return jobActivationProperties;
  }

  private static String ensureVersionTagValid(final String versionTag) {
    if (StringUtils.isBlank(versionTag)) {
      throw new IllegalArgumentException(
          "Expected to create process instance with a non-empty version tag, but no version tag was provided");
    }
    return versionTag;
  }

  // proto3 can't leave the version unset, so a request with only a version tag arrives with
  // version 0, which is never a deployed version; treat it as not set instead of conflicting
  private static int versionOrLatestIfUnset(final int version) {
    return version == 0 ? -1 : version;
  }

  public static String ensureBusinessIdValid(final String businessId) {
    if (businessId != null && businessId.length() > MAX_BUSINESS_ID_LENGTH) {
      throw new InvalidBusinessIdException(
          businessId,
          "business id exceeds the limit of %d characters".formatted(MAX_BUSINESS_ID_LENGTH));
    }
    return businessId;
  }

  public static String ensureRequiredBusinessIdValid(final String businessId) {
    if (StringUtils.isBlank(businessId)) {
      throw new InvalidBusinessIdException(businessId, "no business id was provided");
    }
    return ensureBusinessIdValid(businessId);
  }

  public static String ensureTenantIdSet(final String commandName, final String tenantId) {

    final boolean hasTenantId = !StringUtils.isBlank(tenantId);
    if (!isMultiTenancyEnabled) {
      if (hasTenantId && !TenantOwned.DEFAULT_TENANT_IDENTIFIER.equals(tenantId)) {
        throw new InvalidTenantRequestException(commandName, tenantId, "multi-tenancy is disabled");
      }

      return TenantOwned.DEFAULT_TENANT_IDENTIFIER;
    }

    if (!hasTenantId) {
      throw new InvalidTenantRequestException(
          commandName, tenantId, "no tenant identifier was provided.");
    }

    if (tenantId.length() > 31) {
      throw new InvalidTenantRequestException(
          commandName, tenantId, "tenant identifier is longer than 31 characters");
    }

    if (!TenantOwned.DEFAULT_TENANT_IDENTIFIER.equals(tenantId)
        && !TENANT_ID_MASK.matcher(tenantId).matches()) {
      throw new InvalidTenantRequestException(
          commandName, tenantId, "tenant identifier contains illegal characters");
    }

    return tenantId;
  }

  public static List<String> ensureTenantIdsSet(
      final String commandName, final List<String> tenantIds) {

    if (tenantIds.isEmpty()) {
      if (!isMultiTenancyEnabled) {
        return List.of(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
      }

      throw new InvalidTenantRequestException(
          commandName, tenantIds, "no tenant identifiers were provided.");
    }

    tenantIds.stream().forEach(tenantId -> ensureTenantIdSet(commandName, tenantId));

    return tenantIds;
  }

  private static TenantFilter convertTenantFilter(
      final GatewayOuterClass.TenantFilter grpcTenantFilter) {
    return switch (grpcTenantFilter) {
      case ASSIGNED -> TenantFilter.ASSIGNED;
      case PROVIDED -> TenantFilter.PROVIDED;
      case UNRECOGNIZED ->
          throw new IllegalArgumentException(
              "Unrecognized tenantFilter option; expected one of ASSIGNED or PROVIDED.");
    };
  }

  private record ProcessDefinitionSelection(
      long processDefinitionKey, String bpmnProcessId, int version, String tenantId) {}
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.engine.service.zeebe;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.persistence.incident.IncidentDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto.FailureReasonDto;
import io.camunda.optimize.dto.optimize.query.process.FlowNodeInstanceDto;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Calculates the process data of a completed agent run: its incidents, its failure reasons and the
 * BPMN process ID of its top-level process. The agent record does not carry this data, so it comes
 * from the process instance of the run once the process instance has ended in Optimize.
 *
 * <p>The calculation reads only its arguments, so the same inputs always give the same result. This
 * lets the enrichment job calculate a run again after a late incident.
 *
 * <p>The incident import stores the element instance key of an incident in {@code activityId}, and
 * the process import later replaces it with the element ID. An incident with the key belongs to the
 * run that holds this key. An incident with the element ID belongs to the runs of the process
 * instance with this element; when there are several, the time of the incident decides. Runs at the
 * same time (a parallel multi-instance agent) all get the incident.
 */
public final class AgentRunEnrichment {

  public static final String KIND_LIMIT = "LIMIT";
  public static final String KIND_AGENT_INCIDENT = "AGENT_INCIDENT";
  public static final String KIND_TOOL_INCIDENT = "TOOL_INCIDENT";

  /** Incident messages are kept to show an example per failure reason, not in full. */
  static final int MAX_MESSAGE_LENGTH = 500;

  private static final String ERROR_VARIABLES_MARKER = " | Error variables: ";
  private static final Pattern ERROR_CODE =
      Pattern.compile("[{,]\\s*code=([A-Za-z0-9_.-]+)\\s*[,}]");
  private static final Comparator<IncidentDto> BY_CREATE_TIME =
      Comparator.comparing(
          IncidentDto::getCreateTime, Comparator.nullsLast(Comparator.naturalOrder()));

  private AgentRunEnrichment() {}

  /**
   * @param run the completed run to enrich
   * @param runsOfProcessInstance every run of the run's process instance, enriched or not; the time
   *     of an incident decides between them
   * @param processInstance the process instance of the run, with its flow node instances and
   *     incidents
   * @param rootProcessDefinitionKey the BPMN process ID of the top-level process instance when it
   *     is not the run's own process instance; null when unknown
   * @param now the enrichment time
   */
  public static Result calculate(
      final AgentRunDto run,
      final List<AgentRunDto> runsOfProcessInstance,
      final ProcessInstanceDto processInstance,
      final String rootProcessDefinitionKey,
      final OffsetDateTime now) {
    final List<AgentRunDto> runs = withRun(run, runsOfProcessInstance);
    final Map<String, String> elementIdByInstanceKey =
        elementIdByInstanceKey(processInstance.getFlowNodeInstances());

    final List<IncidentDto> agentIncidents = new ArrayList<>();
    final List<IncidentDto> toolIncidents = new ArrayList<>();
    for (final IncidentDto incident : processInstance.getIncidents()) {
      final String activityId = incident.getActivityId();
      if (activityId == null) {
        continue;
      }
      if (run.getFlowNodeInstanceIds().contains(activityId)) {
        agentIncidents.add(incident);
        continue;
      }
      final boolean isInstanceKey = elementIdByInstanceKey.containsKey(activityId);
      final String elementId = isInstanceKey ? elementIdByInstanceKey.get(activityId) : activityId;
      if (Objects.equals(elementId, run.getFlowNodeId())) {
        final Optional<AgentRunDto> owner =
            isInstanceKey ? ownerOfInstanceKey(runs, activityId) : Optional.empty();
        final boolean isOfRun =
            owner.isPresent()
                ? isSameRun(owner.get(), run)
                : isOfRunByTime(
                    run,
                    runs.stream()
                        .filter(other -> Objects.equals(other.getFlowNodeId(), elementId))
                        .toList(),
                    incident.getCreateTime());
        if (isOfRun) {
          agentIncidents.add(incident);
        }
      } else if (toolFlowNodeIds(run).contains(elementId)
          && isOfRunByTime(
              run,
              runs.stream().filter(other -> toolFlowNodeIds(other).contains(elementId)).toList(),
              incident.getCreateTime())) {
        toolIncidents.add(incident);
      }
    }

    final List<FailureReasonDto> failureReasons = new ArrayList<>(limitReasons(run));
    failureReasons.addAll(
        incidentReasons(KIND_AGENT_INCIDENT, agentIncidents, run, elementIdByInstanceKey));
    failureReasons.addAll(
        incidentReasons(KIND_TOOL_INCIDENT, toolIncidents, run, elementIdByInstanceKey));

    return new Result(
        !agentIncidents.isEmpty(),
        toolIncidents.size(),
        failureReasons,
        isOwnProcessInstanceTheRoot(run)
            ? processInstance.getProcessDefinitionKey()
            : rootProcessDefinitionKey,
        now);
  }

  /**
   * The error code of the connector that raised the incident, from the error variables the
   * connector runtime adds to the incident message. Null when the message has none.
   */
  static String errorCode(final String incidentMessage) {
    if (incidentMessage == null) {
      return null;
    }
    final int markerIndex = incidentMessage.indexOf(ERROR_VARIABLES_MARKER);
    if (markerIndex < 0) {
      return null;
    }
    final Matcher matcher =
        ERROR_CODE.matcher(
            incidentMessage.substring(markerIndex + ERROR_VARIABLES_MARKER.length()));
    String code = null;
    while (matcher.find()) {
      code = matcher.group(1);
    }
    return code;
  }

  private static List<AgentRunDto> withRun(
      final AgentRunDto run, final List<AgentRunDto> runsOfProcessInstance) {
    final List<AgentRunDto> runs = new ArrayList<>(runsOfProcessInstance);
    if (runs.stream().noneMatch(other -> isSameRun(other, run))) {
      runs.add(run);
    }
    return runs;
  }

  private static Map<String, String> elementIdByInstanceKey(
      final List<FlowNodeInstanceDto> flowNodeInstances) {
    final Map<String, String> elementIds = new HashMap<>();
    for (final FlowNodeInstanceDto flowNodeInstance : flowNodeInstances) {
      if (flowNodeInstance.getFlowNodeInstanceId() != null
          && flowNodeInstance.getFlowNodeId() != null) {
        elementIds.putIfAbsent(
            flowNodeInstance.getFlowNodeInstanceId(), flowNodeInstance.getFlowNodeId());
      }
    }
    return elementIds;
  }

  private static Optional<AgentRunDto> ownerOfInstanceKey(
      final List<AgentRunDto> runs, final String instanceKey) {
    return runs.stream()
        .filter(other -> other.getFlowNodeInstanceIds().contains(instanceKey))
        .findFirst();
  }

  /**
   * Picks the runs of the incident among the runs with the incident's element. One run gets it
   * without a check. Of several, the runs active at the incident time get it: from their start to
   * their last reported usage. A failed model call reports no usage, so an incident after the last
   * usage of every run goes to the latest run that started before it.
   */
  private static boolean isOfRunByTime(
      final AgentRunDto run, final List<AgentRunDto> candidates, final OffsetDateTime time) {
    if (candidates.size() <= 1 || time == null) {
      return true;
    }
    final List<AgentRunDto> active =
        candidates.stream().filter(candidate -> isActiveAt(candidate, time)).toList();
    if (!active.isEmpty()) {
      return active.stream().anyMatch(candidate -> isSameRun(candidate, run));
    }
    return candidates.stream()
        .filter(candidate -> candidate.getStartDate() != null)
        .filter(candidate -> !candidate.getStartDate().isAfter(time))
        .max(Comparator.comparing(AgentRunDto::getStartDate))
        .or(
            () ->
                candidates.stream()
                    .filter(candidate -> candidate.getStartDate() != null)
                    .min(Comparator.comparing(AgentRunDto::getStartDate)))
        .map(latest -> isSameRun(latest, run))
        .orElse(true);
  }

  private static boolean isActiveAt(final AgentRunDto run, final OffsetDateTime time) {
    final OffsetDateTime start = run.getStartDate();
    final OffsetDateTime end =
        run.getLastActivityDate() != null ? run.getLastActivityDate() : start;
    return start != null && !time.isBefore(start) && end != null && !time.isAfter(end);
  }

  /** A run stays without tools until the import reads a record that carries them. */
  private static List<String> toolFlowNodeIds(final AgentRunDto run) {
    return run.getToolFlowNodeIds() != null ? run.getToolFlowNodeIds() : List.of();
  }

  private static boolean isSameRun(final AgentRunDto one, final AgentRunDto other) {
    return Objects.equals(one.getAgentInstanceId(), other.getAgentInstanceId());
  }

  private static boolean isOwnProcessInstanceTheRoot(final AgentRunDto run) {
    return run.getRootProcessInstanceId() == null
        || run.getRootProcessInstanceId().equals(run.getProcessInstanceId());
  }

  private static List<FailureReasonDto> limitReasons(final AgentRunDto run) {
    return run.getLimitHit().stream()
        .map(
            limit -> {
              final FailureReasonDto reason = new FailureReasonDto();
              reason.setKind(KIND_LIMIT);
              reason.setLimit(limit);
              reason.setCount(1L);
              return reason;
            })
        .toList();
  }

  /** One reason per element and error code, with the message of the first incident. */
  private static List<FailureReasonDto> incidentReasons(
      final String kind,
      final List<IncidentDto> incidents,
      final AgentRunDto run,
      final Map<String, String> elementIdByInstanceKey) {
    final Map<List<String>, FailureReasonDto> reasons = new LinkedHashMap<>();
    incidents.stream()
        .sorted(BY_CREATE_TIME)
        .forEach(
            incident -> {
              final String elementId =
                  KIND_AGENT_INCIDENT.equals(kind)
                      ? run.getFlowNodeId()
                      : elementIdByInstanceKey.getOrDefault(
                          incident.getActivityId(), incident.getActivityId());
              final String errorCode = errorCode(incident.getIncidentMessage());
              final FailureReasonDto reason =
                  reasons.computeIfAbsent(
                      Arrays.asList(elementId, errorCode),
                      key -> {
                        final FailureReasonDto created = new FailureReasonDto();
                        created.setKind(kind);
                        created.setFlowNodeId(elementId);
                        created.setErrorType(errorCode);
                        created.setMessage(truncate(incident.getIncidentMessage()));
                        created.setCount(0L);
                        return created;
                      });
              reason.setCount(reason.getCount() + 1);
            });
    return new ArrayList<>(reasons.values());
  }

  private static String truncate(final String message) {
    if (message == null || message.length() <= MAX_MESSAGE_LENGTH) {
      return message;
    }
    return message.substring(0, MAX_MESSAGE_LENGTH);
  }

  /**
   * The enrichment fields of a run, for a partial update that leaves the fields from the agent
   * record alone.
   */
  public record Result(
      boolean hasIncident,
      long toolIncidentCount,
      List<FailureReasonDto> failureReasons,
      String rootProcessDefinitionKey,
      OffsetDateTime enrichedAt) {}
}

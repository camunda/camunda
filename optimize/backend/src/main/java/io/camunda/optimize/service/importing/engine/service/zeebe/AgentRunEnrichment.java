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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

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

  /**
   * The {@code enrichedAt} of a run the enrichment job gave up on, because its process instance did
   * not end in Optimize. No enrichment happens this early, so the value cannot be mistaken for an
   * enrichment time. The job reads only runs with no {@code enrichedAt}, so it does not read these
   * runs again, and the dashboard shows only runs enriched after this time. A late incident removes
   * {@code enrichedAt}, so the job tries such a run again.
   */
  public static final OffsetDateTime ENRICHMENT_GAVE_UP =
      OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

  /** Incident messages are kept to show an example per failure reason, not in full. */
  static final int MAX_MESSAGE_LENGTH = 500;

  private static final String ERROR_VARIABLES_MARKER = " | Error variables: ";
  private static final String ERROR_OBJECT_START = "{error={";
  private static final String CODE_KEY = "code=";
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
        // An agent element instance that no run holds failed before it created a run.
        final boolean isOfRun =
            isInstanceKey
                ? ownerOfInstanceKey(runs, activityId)
                    .map(owner -> isSameRun(owner, run))
                    .orElse(false)
                : isOfRunByTime(
                    run,
                    runs.stream()
                        .filter(other -> Objects.equals(other.getFlowNodeId(), elementId))
                        .toList(),
                    incident.getCreateTime());
        if (isOfRun) {
          agentIncidents.add(incident);
        }
      } else if (run.getToolFlowNodeIds().contains(elementId)
          && isOfRunByTime(
              run,
              runs.stream()
                  .filter(other -> other.getToolFlowNodeIds().contains(elementId))
                  .toList(),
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
        duration(run, processInstance.getFlowNodeInstances()),
        now);
  }

  /**
   * The duration of the run: the sum of the durations of its element instances. An element instance
   * belongs to one run only, so the element instances of a multi-instance agent or of other runs do
   * not count. For an AI Agent Sub-process the element instance includes the time in its tools; for
   * an AI Agent Task the tools are other elements, so their time does not count. Null when no
   * element instance of the run has a duration, for example when the process instance holds more
   * flow node instances than Optimize stores.
   */
  static Long duration(final AgentRunDto run, final List<FlowNodeInstanceDto> flowNodeInstances) {
    final Set<String> runInstanceKeys = new HashSet<>(run.getFlowNodeInstanceIds());
    final Set<String> counted = new HashSet<>();
    Long duration = null;
    for (final FlowNodeInstanceDto flowNodeInstance : flowNodeInstances) {
      final String instanceKey = flowNodeInstance.getFlowNodeInstanceId();
      final Long instanceDuration = flowNodeInstance.getTotalDurationInMs();
      if (instanceDuration != null
          && runInstanceKeys.contains(instanceKey)
          && counted.add(instanceKey)) {
        duration = duration == null ? instanceDuration : duration + instanceDuration;
      }
    }
    return duration;
  }

  /**
   * The error code of the connector that raised the incident, from the error variables the
   * connector runtime adds to the incident message as {@code {error={type=..., message=...,
   * code=..., variables={...}}}}. Only the {@code code} key of the error object itself counts: the
   * nested {@code variables} can hold a {@code code} of their own, such as one from an HTTP
   * response. The map is printed without escaping, so a brace or {@code ", code="} inside the
   * message text can still mislead this. A code is free text, for example {@code Failed to upload
   * file}, so it ends only at a comma or a closing brace. Null when the error object has no code,
   * or when the message ends before the code does.
   */
  static String errorCode(final String incidentMessage) {
    if (incidentMessage == null) {
      return null;
    }
    final int markerIndex = incidentMessage.indexOf(ERROR_VARIABLES_MARKER);
    if (markerIndex < 0) {
      return null;
    }
    final String variables =
        incidentMessage.substring(markerIndex + ERROR_VARIABLES_MARKER.length());
    final int errorIndex = variables.indexOf(ERROR_OBJECT_START);
    if (errorIndex < 0) {
      return null;
    }
    int depth = 0;
    boolean atKey = true;
    for (int i = errorIndex + ERROR_OBJECT_START.length(); i < variables.length(); i++) {
      final char c = variables.charAt(i);
      if (depth == 0 && atKey) {
        if (c == ' ') {
          continue;
        }
        atKey = false;
        if (variables.startsWith(CODE_KEY, i)) {
          return codeValue(variables, i + CODE_KEY.length());
        }
      }
      if (c == '{') {
        depth++;
      } else if (c == '}') {
        if (depth == 0) {
          return null;
        }
        depth--;
      } else if (c == ',' && depth == 0) {
        atKey = true;
      }
    }
    return null;
  }

  private static String codeValue(final String variables, final int start) {
    int end = start;
    while (end < variables.length()
        && variables.charAt(end) != ','
        && variables.charAt(end) != '}') {
      end++;
    }
    // The connector runtime cuts long incident messages, which can cut a code in half.
    if (end == variables.length()) {
      return null;
    }
    final String code = variables.substring(start, end).trim();
    return code.isEmpty() ? null : code;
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
   * Picks the runs of the incident among the runs with the incident's element. No run gets an
   * incident from before its start. Of several runs, the runs active at the incident time get it:
   * from their start to their last reported usage. A failed model call reports no usage, so an
   * incident after the last usage of every run goes to the runs that started latest before it.
   * Parallel runs can share that start, so they all get it.
   */
  private static boolean isOfRunByTime(
      final AgentRunDto run, final List<AgentRunDto> candidates, final OffsetDateTime time) {
    if (time == null) {
      return true;
    }
    if (run.getStartDate() != null && time.isBefore(run.getStartDate())) {
      return false;
    }
    if (candidates.size() <= 1) {
      return true;
    }
    final List<AgentRunDto> active =
        candidates.stream().filter(candidate -> isActiveAt(candidate, time)).toList();
    if (!active.isEmpty()) {
      return active.stream().anyMatch(candidate -> isSameRun(candidate, run));
    }
    return candidates.stream()
        .map(AgentRunDto::getStartDate)
        .filter(Objects::nonNull)
        .filter(start -> !start.isAfter(time))
        .max(Comparator.naturalOrder())
        .map(latestStart -> run.getStartDate() != null && latestStart.isEqual(run.getStartDate()))
        .orElse(true);
  }

  private static boolean isActiveAt(final AgentRunDto run, final OffsetDateTime time) {
    final OffsetDateTime start = run.getStartDate();
    final OffsetDateTime end =
        run.getLastActivityDate() != null ? run.getLastActivityDate() : start;
    return start != null && !time.isBefore(start) && end != null && !time.isAfter(end);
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
      Long durationMs,
      OffsetDateTime enrichedAt) {}
}

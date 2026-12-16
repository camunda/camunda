/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.engine.service.zeebe;

import static io.camunda.optimize.dto.optimize.ProcessInstanceConstants.COMPLETED_STATE;
import static io.camunda.optimize.dto.optimize.ProcessInstanceConstants.EXTERNALLY_TERMINATED_STATE;
import static io.camunda.optimize.dto.optimize.ProcessInstanceConstants.INTERNALLY_TERMINATED_STATE;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.index.PositionBasedImportIndexDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.service.AbstractScheduledService;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader.PendingRun;
import io.camunda.optimize.service.db.reader.importindex.PositionBasedImportIndexReader;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.RunUpdate;
import io.camunda.optimize.service.importing.zeebe.handler.ZeebeProcessInstanceImportIndexHandler;
import io.camunda.optimize.service.security.util.LocalDateUtil;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.zeebe.protocol.Protocol;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.PeriodicTrigger;
import org.springframework.stereotype.Component;

/**
 * Enriches completed agent runs once their process instance has ended in Optimize.
 *
 * <p>The agent run import does not wait for the process instance and incident imports, so the
 * process instance of a run can be missing or incomplete when the run completes. At each interval,
 * this job reads the completed runs that have no {@code enrichedAt}, in pages. For a run whose
 * process instance has ended, it calculates the enrichment ({@link AgentRunEnrichment}) and sets
 * {@code enrichedAt}. Any other run is left as it is and read again at the next interval.
 *
 * <p>A run whose process instance does not end in Optimize (history cleanup, or a process that is
 * not imported) is given up: the job sets {@code enrichedAt} to {@link
 * AgentRunEnrichment#ENRICHMENT_GAVE_UP}, logs a warning and does not read the run again. It gives
 * up only when both conditions hold:
 *
 * <ul>
 *   <li>The process import on the run's partition has imported records up to the run's end date or
 *       later. Zeebe ends a run only when its process instance ends, so the end record of the
 *       process instance has about the same time as the run's end. A stuck or slow process import,
 *       or a backlog after an upgrade, does not meet this condition.
 *   <li>The job has seen the run waiting for {@link #GIVE_UP_AFTER}. This leaves time for records
 *       that the exporter makes visible late. The time is kept in memory, so a restart delays the
 *       give-up but never causes a wrong one.
 * </ul>
 *
 * <p>Each write is conditional on the version the run had when it was read. A late incident that
 * removed {@code enrichedAt} in the meantime makes the write fail, and the run is read again at the
 * next interval.
 *
 * <p>The job runs only when agentic Phase 2 is enabled.
 */
@Component
public class AgentRunEnrichmentSchedulerService extends AbstractScheduledService {

  static final Duration GIVE_UP_AFTER = Duration.ofHours(24);
  static final int PAGE_SIZE = 1000;

  private static final Logger LOG =
      org.slf4j.LoggerFactory.getLogger(AgentRunEnrichmentSchedulerService.class);
  private static final Set<String> ENDED_STATES =
      Set.of(COMPLETED_STATE, EXTERNALLY_TERMINATED_STATE, INTERNALLY_TERMINATED_STATE);

  private final ConfigurationService configurationService;
  private final AgentRunEnrichmentReader reader;
  private final AgentRunEnrichmentWriter writer;
  private final PositionBasedImportIndexReader importIndexReader;

  /** When the job first saw each run that waits for its process instance. */
  private final Map<String, OffsetDateTime> firstSeenWaiting = new ConcurrentHashMap<>();

  public AgentRunEnrichmentSchedulerService(
      final ConfigurationService configurationService,
      final AgentRunEnrichmentReader reader,
      final AgentRunEnrichmentWriter writer,
      final PositionBasedImportIndexReader importIndexReader) {
    this.configurationService = configurationService;
    this.reader = reader;
    this.writer = writer;
    this.importIndexReader = importIndexReader;
  }

  @PostConstruct
  public void init() {
    if (configurationService.getAgenticPhase2Configuration().isEnabled()) {
      startScheduling();
    }
  }

  @PreDestroy
  public synchronized void stop() {
    stopScheduling();
  }

  /** Runs one interval of the job now. */
  public void enrichPendingRuns() {
    run();
  }

  @Override
  protected synchronized boolean startScheduling() {
    LOG.info("Scheduling the agent run enrichment job.");
    return super.startScheduling();
  }

  @Override
  protected void run() {
    try {
      enrichAllPages();
    } catch (final Exception e) {
      // The next interval tries again; a failed interval must not end the schedule.
      LOG.error("Could not enrich agent runs. The next interval tries again.", e);
    }
  }

  @Override
  protected Trigger createScheduleTrigger() {
    return new PeriodicTrigger(
        Duration.ofSeconds(
            configurationService.getAgenticPhase2Configuration().getEnrichmentIntervalInSeconds()));
  }

  private synchronized void enrichAllPages() {
    final OffsetDateTime now = LocalDateUtil.getCurrentDateTime();
    final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition = new HashMap<>();
    final Set<String> stillWaiting = new HashSet<>();
    String after = null;
    List<PendingRun> page;
    do {
      page = reader.getPendingRuns(after, PAGE_SIZE);
      if (!page.isEmpty()) {
        enrichPage(page, now, importedUntilByPartition, stillWaiting);
        after = page.get(page.size() - 1).run().getAgentInstanceId();
      }
    } while (page.size() == PAGE_SIZE);
    // A run that is no longer pending was enriched, given up or removed.
    firstSeenWaiting.keySet().retainAll(stillWaiting);
  }

  private void enrichPage(
      final List<PendingRun> page,
      final OffsetDateTime now,
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition,
      final Set<String> stillWaiting) {
    final Map<String, String> processDefinitionKeyByProcessInstanceId = new HashMap<>();
    for (final PendingRun pending : page) {
      final AgentRunDto run = pending.run();
      if (run.getProcessInstanceId() != null && run.getProcessDefinitionKey() != null) {
        processDefinitionKeyByProcessInstanceId.put(
            run.getProcessInstanceId(), run.getProcessDefinitionKey());
      }
    }
    final Map<String, ProcessInstanceDto> endedProcessInstances =
        reader.getProcessInstances(processDefinitionKeyByProcessInstanceId).entrySet().stream()
            .filter(entry -> hasEnded(entry.getValue()))
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    final Map<String, List<AgentRunDto>> runsByProcessInstanceId =
        endedProcessInstances.isEmpty()
            ? Map.of()
            : reader.getRunsOfProcessInstances(endedProcessInstances.keySet()).stream()
                .collect(Collectors.groupingBy(AgentRunDto::getProcessInstanceId));
    final Set<String> rootProcessInstanceIds =
        page.stream()
            .map(PendingRun::run)
            .filter(run -> endedProcessInstances.containsKey(run.getProcessInstanceId()))
            .filter(AgentRunEnrichmentSchedulerService::hasOtherRoot)
            .map(AgentRunDto::getRootProcessInstanceId)
            .collect(Collectors.toSet());
    final Map<String, String> rootProcessDefinitionKeys =
        reader.getProcessDefinitionKeys(rootProcessInstanceIds);

    final List<RunUpdate> updates = new ArrayList<>();
    for (final PendingRun pending : page) {
      final AgentRunDto run = pending.run();
      final ProcessInstanceDto processInstance =
          endedProcessInstances.get(run.getProcessInstanceId());
      if (processInstance != null) {
        final AgentRunEnrichment.Result result =
            AgentRunEnrichment.calculate(
                run,
                runsByProcessInstanceId.getOrDefault(run.getProcessInstanceId(), List.of()),
                processInstance,
                hasOtherRoot(run)
                    ? rootProcessDefinitionKeys.get(run.getRootProcessInstanceId())
                    : null,
                now);
        updates.add(update(pending, enrichmentFields(result)));
      } else if (shouldGiveUp(run, now, importedUntilByPartition)) {
        LOG.warn(
            "Gave up enriching agent run [{}]: its process instance [{}] of process [{}] has not "
                + "ended in Optimize for {} after the process import passed the end of the run. "
                + "History cleanup may have removed it, or Optimize does not import this process. "
                + "The dashboard does not show this run.",
            run.getAgentInstanceId(),
            run.getProcessInstanceId(),
            run.getProcessDefinitionKey(),
            GIVE_UP_AFTER);
        final Map<String, Object> fields = new HashMap<>();
        fields.put(AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP);
        updates.add(update(pending, fields));
      } else {
        stillWaiting.add(run.getAgentInstanceId());
      }
    }

    final List<String> changedSinceRead = writer.updateRuns(updates);
    if (!changedSinceRead.isEmpty()) {
      LOG.debug(
          "Agent runs {} changed after the enrichment job read them. The next interval reads them "
              + "again.",
          changedSinceRead);
    }
  }

  private boolean shouldGiveUp(
      final AgentRunDto run,
      final OffsetDateTime now,
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition) {
    final OffsetDateTime firstSeen =
        firstSeenWaiting.computeIfAbsent(run.getAgentInstanceId(), id -> now);
    if (now.isBefore(firstSeen.plus(GIVE_UP_AFTER)) || run.getEndDate() == null) {
      return false;
    }
    return partitionOf(run)
        .flatMap(
            partition ->
                importedUntilByPartition.computeIfAbsent(partition, this::processImportedUntil))
        .map(importedUntil -> !importedUntil.isBefore(run.getEndDate()))
        .orElse(false);
  }

  /** The time of the last record the process import stored on the partition, if any. */
  private Optional<OffsetDateTime> processImportedUntil(final int partitionId) {
    return importIndexReader
        .getImportIndex(
            ZeebeProcessInstanceImportIndexHandler.ZEEBE_PROC_INST_IMPORT_INDEX_DOC_ID,
            new ZeebeDataSourceDto(
                configurationService.getConfiguredZeebe().getName(), partitionId))
        .map(PositionBasedImportIndexDto::getTimestampOfLastEntity);
  }

  /** A run's key is the key of its Zeebe record, which encodes the partition. */
  private static Optional<Integer> partitionOf(final AgentRunDto run) {
    try {
      return Optional.of(Protocol.decodePartitionId(Long.parseLong(run.getAgentInstanceId())));
    } catch (final NumberFormatException e) {
      return Optional.empty();
    }
  }

  /**
   * Other imports, such as the incident and agent run imports, can store a process instance before
   * the process import does, without a state.
   */
  private static boolean hasEnded(final ProcessInstanceDto processInstance) {
    return processInstance.getState() != null && ENDED_STATES.contains(processInstance.getState());
  }

  private static boolean hasOtherRoot(final AgentRunDto run) {
    return run.getRootProcessInstanceId() != null
        && !Objects.equals(run.getRootProcessInstanceId(), run.getProcessInstanceId());
  }

  private static Map<String, Object> enrichmentFields(final AgentRunEnrichment.Result result) {
    // A HashMap, since the top-level process key and the duration can be null and must still be
    // written.
    final Map<String, Object> fields = new HashMap<>();
    fields.put(AgentRunIndex.HAS_INCIDENT, result.hasIncident());
    fields.put(AgentRunIndex.TOOL_INCIDENT_COUNT, result.toolIncidentCount());
    fields.put(AgentRunIndex.FAILURE_REASONS, result.failureReasons());
    fields.put(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, result.rootProcessDefinitionKey());
    fields.put(AgentRunIndex.ACTIVE_DURATION_MS, result.durationMs());
    fields.put(AgentRunIndex.ENRICHED_AT, result.enrichedAt());
    return fields;
  }

  private static RunUpdate update(final PendingRun pending, final Map<String, Object> fields) {
    return new RunUpdate(
        pending.run().getAgentInstanceId(), pending.seqNo(), pending.primaryTerm(), fields);
  }
}

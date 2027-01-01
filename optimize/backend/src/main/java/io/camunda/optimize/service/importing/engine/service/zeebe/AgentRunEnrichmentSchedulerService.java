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
import io.camunda.optimize.dto.optimize.query.process.FlowNodeInstanceDto;
import io.camunda.optimize.service.AbstractScheduledService;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader.PendingRun;
import io.camunda.optimize.service.db.reader.importindex.PositionBasedImportIndexReader;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.RunUpdate;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.UpdateResult;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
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
 * <p>A run whose process instance is not in Optimize (removed by history cleanup, or never
 * imported) is given up: the job sets {@code enrichedAt} to {@link
 * AgentRunEnrichment#ENRICHMENT_GAVE_UP}, logs a warning and does not read the run again. It gives
 * up only when both conditions hold:
 *
 * <ul>
 *   <li>The process import on the run's partition has imported records up to the run's end date or
 *       later. Zeebe completes a run when its process instance starts to complete, so the process
 *       import has stored the process instance by then. A stuck or slow process import, or a
 *       backlog after an upgrade, does not meet this condition.
 *   <li>The job has seen the run waiting for {@link #GIVE_UP_AFTER}. This leaves time for records
 *       that the exporter makes visible late. The time is kept in memory, so a restart delays the
 *       give-up but never causes a wrong one.
 * </ul>
 *
 * <p>A run whose process instance the process import has stored, but which has not ended, is not
 * given up. The job tells this from the state of the process instance, or from an element instance
 * of the run in it. Zeebe completes the runs of a process instance before the end execution
 * listeners of the process run, and the process instance ends only after them. A listener without a
 * worker, or with an incident, can keep it active for any time.
 *
 * <p>The import progress is read before the process instances, so a process instance that the
 * process import stored just before the progress read is seen.
 *
 * <p>A run whose top-level process instance is another process instance waits up to {@link
 * #ROOT_WAIT} for it to be found, since it is searched for and a recent write is not searchable
 * yet. After that, the run is enriched without the process of its top-level process instance.
 *
 * <p>Each write is conditional on the version the run had when it was read. A late incident that
 * removed {@code enrichedAt} in the meantime makes the write fail, and a later scan reads the run
 * again.
 *
 * <p>A page that fails is logged, and its runs that were not written stay pending. The scan goes on
 * with the next page. A scan stops between pages when the job is stopped.
 *
 * <p>At the end of a scan that read every page, the job drops the waits it keeps in memory for runs
 * that are no longer pending. It keeps the waits of the runs on failed pages, and of the runs whose
 * write found them changed since they were read. A scan that ends early, by a stop or a failed read
 * of the pending runs, drops no wait, since it did not read the later pages.
 *
 * <p>The job runs only when agentic Phase 2 is enabled.
 */
@Component
public class AgentRunEnrichmentSchedulerService extends AbstractScheduledService {

  static final Duration GIVE_UP_AFTER = Duration.ofHours(24);
  static final Duration ROOT_WAIT = Duration.ofMinutes(5);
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

  /** When the job first saw each run whose top-level process instance it could not find. */
  private final Map<String, OffsetDateTime> firstSeenWithoutRoot = new ConcurrentHashMap<>();

  private final Object scanLock = new Object();

  /**
   * Set by {@link #stop()}. A database client can turn an interrupt into an error and clear the
   * interrupt flag, so the flag alone does not tell a stop apart from a failed read.
   */
  private volatile boolean stopped;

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
      configurationService.getAgenticPhase2Configuration().validate();
      startScheduling();
    }
  }

  @PreDestroy
  public void stop() {
    stopped = true;
    stopScheduling();
  }

  /** Runs one interval of the job now. */
  public void enrichPendingRuns() {
    run();
  }

  @Override
  protected synchronized boolean startScheduling() {
    LOG.info("Scheduling the agent run enrichment job.");
    stopped = false;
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

  private void enrichAllPages() {
    // A lock of its own: the scheduling methods lock this object, and a scan must not hold up
    // stop() while it reads and writes.
    synchronized (scanLock) {
      final OffsetDateTime now = LocalDateUtil.getCurrentDateTime();
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition = new HashMap<>();
      final Set<String> stillWaiting = new HashSet<>();
      final Set<String> stillWithoutRoot = new HashSet<>();
      // The runs of failed pages: some may not have been written, so their waits are kept.
      final Set<String> onFailedPages = new HashSet<>();
      String after = null;
      List<PendingRun> page;
      do {
        if (stopped || Thread.currentThread().isInterrupted()) {
          LOG.debug("The agent run enrichment job was stopped during a scan.");
          return;
        }
        try {
          page = reader.getPendingRuns(after, PAGE_SIZE);
        } catch (final RuntimeException e) {
          if (endIfStopped(e)) {
            return;
          }
          // Without the page, later pages cannot be found; the next interval reads them again.
          throw e;
        }
        if (page.isEmpty()) {
          break;
        }
        final String first = page.get(0).run().getAgentInstanceId();
        after = page.get(page.size() - 1).run().getAgentInstanceId();
        try {
          enrichPage(page, now, importedUntilByPartition, stillWaiting, stillWithoutRoot);
        } catch (final Exception e) {
          if (endIfStopped(e)) {
            return;
          }
          // The runs of this page that were not written stay pending; the next interval tries
          // them again. Later pages do not depend on this one.
          page.forEach(pending -> onFailedPages.add(pending.run().getAgentInstanceId()));
          LOG.error(
              "Could not enrich some or all agent runs from [{}] to [{}]. The next interval tries "
                  + "those that are still pending again.",
              first,
              after,
              e);
        }
      } while (page.size() == PAGE_SIZE);
      // A run that is no longer pending was enriched, given up or removed, so its wait is
      // dropped.
      stillWaiting.addAll(onFailedPages);
      stillWithoutRoot.addAll(onFailedPages);
      firstSeenWaiting.keySet().retainAll(stillWaiting);
      firstSeenWithoutRoot.keySet().retainAll(stillWithoutRoot);
    }
  }

  private void enrichPage(
      final List<PendingRun> page,
      final OffsetDateTime now,
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition,
      final Set<String> stillWaiting,
      final Set<String> stillWithoutRoot) {
    // The import progress is read before the process instances. Read after them, it could
    // include the end of a process instance that the process instance read did not see yet.
    readProcessImportProgress(page, now, importedUntilByPartition);

    final Map<String, String> processDefinitionKeyByProcessInstanceId = new HashMap<>();
    for (final PendingRun pending : page) {
      final AgentRunDto run = pending.run();
      if (run.getProcessInstanceId() != null && run.getProcessDefinitionKey() != null) {
        processDefinitionKeyByProcessInstanceId.put(
            run.getProcessInstanceId(), run.getProcessDefinitionKey());
      }
    }
    final Map<String, ProcessInstanceDto> processInstances =
        reader.getProcessInstances(processDefinitionKeyByProcessInstanceId);
    final Map<String, ProcessInstanceDto> endedProcessInstances =
        processInstances.entrySet().stream()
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
    final Map<String, AgentRunDto> givenUp = new HashMap<>();
    for (final PendingRun pending : page) {
      final AgentRunDto run = pending.run();
      final ProcessInstanceDto processInstance =
          endedProcessInstances.get(run.getProcessInstanceId());
      if (processInstance != null) {
        final String rootProcessDefinitionKey =
            hasOtherRoot(run)
                ? rootProcessDefinitionKeys.get(run.getRootProcessInstanceId())
                : null;
        if (hasOtherRoot(run) && rootProcessDefinitionKey == null && waitsForRoot(run, now)) {
          stillWithoutRoot.add(run.getAgentInstanceId());
          continue;
        }
        final AgentRunEnrichment.Result result =
            AgentRunEnrichment.calculate(
                run,
                runsByProcessInstanceId.getOrDefault(run.getProcessInstanceId(), List.of()),
                processInstance,
                rootProcessDefinitionKey,
                now);
        updates.add(update(pending, enrichmentFields(result)));
      } else if (isStoredByTheProcessImport(
          run, processInstances.get(run.getProcessInstanceId()))) {
        // An end listener of the process can keep it active for any time, so the run waits
        // without a give-up.
        firstSeenWaiting.remove(run.getAgentInstanceId());
      } else if (shouldGiveUp(run, now, importedUntilByPartition)) {
        final Map<String, Object> fields = new HashMap<>();
        fields.put(AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP);
        updates.add(update(pending, fields));
        givenUp.put(run.getAgentInstanceId(), run);
      } else {
        stillWaiting.add(run.getAgentInstanceId());
      }
    }

    final UpdateResult result = writer.updateRuns(updates);
    if (!result.changedSinceRead().isEmpty()) {
      LOG.debug(
          "Agent runs {} changed after the enrichment job read them. A later scan can retry them "
              + "if they are still pending.",
          result.changedSinceRead());
    }
    // A run that changed since the read is read again by a later scan, so it keeps its waits.
    stillWaiting.addAll(result.changedSinceRead());
    stillWithoutRoot.addAll(result.changedSinceRead());
    givenUp.keySet().removeAll(result.changedSinceRead());
    givenUp.keySet().removeAll(result.failureById().keySet());
    givenUp.values().forEach(AgentRunEnrichmentSchedulerService::logGaveUp);
    if (!result.failureById().isEmpty()) {
      throw new OptimizeRuntimeException(
          "Could not write the enrichment of %d agent runs, for example: %s"
              .formatted(
                  result.failureById().size(),
                  result.failureById().entrySet().stream().limit(10).toList()));
    }
  }

  /**
   * Reads the process import progress of the partitions of the runs that have waited long enough to
   * be given up, once per interval and partition.
   */
  private void readProcessImportProgress(
      final List<PendingRun> page,
      final OffsetDateTime now,
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition) {
    for (final PendingRun pending : page) {
      final AgentRunDto run = pending.run();
      final OffsetDateTime firstSeen = firstSeenWaiting.get(run.getAgentInstanceId());
      if (firstSeen != null && hasWaitedLongEnough(firstSeen, now)) {
        partitionOf(run)
            .ifPresent(
                partition ->
                    importedUntilByPartition.computeIfAbsent(
                        partition, this::processImportedUntil));
      }
    }
  }

  private boolean shouldGiveUp(
      final AgentRunDto run,
      final OffsetDateTime now,
      final Map<Integer, Optional<OffsetDateTime>> importedUntilByPartition) {
    final OffsetDateTime firstSeen =
        firstSeenWaiting.computeIfAbsent(run.getAgentInstanceId(), id -> now);
    if (!hasWaitedLongEnough(firstSeen, now) || run.getEndDate() == null) {
      return false;
    }
    return partitionOf(run)
        .flatMap(partition -> importedUntilByPartition.getOrDefault(partition, Optional.empty()))
        .map(importedUntil -> !importedUntil.isBefore(run.getEndDate()))
        .orElse(false);
  }

  /** Whether the scan ends because the job was stopped while it read or wrote. */
  private boolean endIfStopped(final Exception error) {
    if (!wasStopped(error)) {
      return false;
    }
    if (isCausedByInterrupt(error)) {
      // The database client turned the interrupt into an exception and cleared the flag.
      Thread.currentThread().interrupt();
    }
    LOG.debug("The agent run enrichment job was stopped during a scan.");
    return true;
  }

  /**
   * Whether the job was stopped: {@link #stop()} was called, the thread is interrupted, or the
   * error came from an interrupt. An {@link java.io.InterruptedIOException} alone does not count:
   * read and connect timeouts extend it, and a timeout must fail the page, not end the scan.
   */
  private boolean wasStopped(final Throwable error) {
    return stopped || Thread.currentThread().isInterrupted() || isCausedByInterrupt(error);
  }

  private static boolean isCausedByInterrupt(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof InterruptedException) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasWaitedLongEnough(
      final OffsetDateTime firstSeen, final OffsetDateTime now) {
    return !now.isBefore(firstSeen.plus(GIVE_UP_AFTER));
  }

  /**
   * Whether the run waits for its top-level process instance. The process instance of the run is
   * read in real time, but the top-level one is searched for, so one stored within the last refresh
   * interval is not found yet. A top-level process instance that is still not found after {@link
   * #ROOT_WAIT} is taken as not in Optimize, and the run is enriched without it.
   */
  private boolean waitsForRoot(final AgentRunDto run, final OffsetDateTime now) {
    final OffsetDateTime firstSeen =
        firstSeenWithoutRoot.computeIfAbsent(run.getAgentInstanceId(), id -> now);
    return now.isBefore(firstSeen.plus(ROOT_WAIT));
  }

  private static void logGaveUp(final AgentRunDto run) {
    LOG.warn(
        "Gave up enriching agent run [{}]: its process instance [{}] of process [{}] is not in "
            + "Optimize. The job has seen the run waiting for at least {}, and the process "
            + "import of its partition has reached the end of the run. History cleanup may have "
            + "removed the process instance, or Optimize does not import this process. The "
            + "dashboard does not show this run.",
        run.getAgentInstanceId(),
        run.getProcessInstanceId(),
        run.getProcessDefinitionKey(),
        GIVE_UP_AFTER);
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

  /**
   * Only the process import sets the state, and only from the records of the process itself. If
   * Optimize lost the first of them, for example to the retention of the exported records, the
   * process instance has no state until it ends. An element instance of the run shows that the
   * process import stores it too: no other import writes the element instance of an agent.
   */
  private static boolean isStoredByTheProcessImport(
      final AgentRunDto run, final ProcessInstanceDto processInstance) {
    if (processInstance == null) {
      return false;
    }
    return processInstance.getState() != null
        || processInstance.getFlowNodeInstances().stream()
            .map(FlowNodeInstanceDto::getFlowNodeInstanceId)
            .anyMatch(run.getFlowNodeInstanceIds()::contains);
  }

  private static boolean hasOtherRoot(final AgentRunDto run) {
    return !AgentRunEnrichment.isOwnProcessInstanceTheRoot(run);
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

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_AGENT_INSTANCE_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_INCIDENT_INDEX_NAME;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.ProcessInstanceConstants;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.index.PositionBasedImportIndexDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.process.FlowNodeInstanceDto;
import io.camunda.optimize.dto.zeebe.agentinstance.ZeebeAgentInstanceDataDto;
import io.camunda.optimize.dto.zeebe.agentinstance.ZeebeAgentInstanceRecordDto;
import io.camunda.optimize.dto.zeebe.incident.ZeebeIncidentDataDto;
import io.camunda.optimize.dto.zeebe.incident.ZeebeIncidentRecordDto;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader.PendingRun;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.RunUpdate;
import io.camunda.optimize.service.db.writer.PositionBasedImportIndexWriter;
import io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment;
import io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichmentSchedulerService;
import io.camunda.optimize.service.importing.zeebe.handler.ZeebeProcessInstanceImportIndexHandler;
import io.camunda.optimize.service.security.util.LocalDateUtil;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AgentInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.AgentInstanceStatus;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AgentRunEnrichmentIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final int PARTITION = 1;
  private static final long BASE_TIMESTAMP_MS = 1_704_103_200_000L;
  private static final Duration GIVE_UP_AFTER = Duration.ofHours(24);

  // Instance fields: JUnit creates a new test instance per method, so each test starts fresh. The
  // keys are random, because the job keeps the runs it waits for in memory across tests.
  private final AtomicLong positionCounter = new AtomicLong(1);
  private final AtomicLong keyCounter =
      new AtomicLong(ThreadLocalRandom.current().nextLong(1_000_000L, 1_000_000_000L));
  private final String processId = "enrichedProcess-" + UUID.randomUUID();
  private final long processInstanceKey = nextKey();
  private final long processDefinitionKey =
      ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE / 2);

  @BeforeEach
  void setUp() {
    setAgenticPhase2Enabled(true);
  }

  @AfterEach
  void resetClock() {
    LocalDateUtil.reset();
  }

  @Test
  void shouldEnrichRunOnceItsLaggingProcessInstanceHasEnded() {
    // given a completed run whose process instance Optimize has not imported yet
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    enrich();
    assertThat(getRun(runKey).getEnrichedAt()).isNull();

    // when the process instance comes in, ended
    persistProcessInstance(ProcessInstanceConstants.COMPLETED_STATE);
    enrich();

    // then
    final AgentRunDto run = getRun(runKey);
    assertThat(run.getEnrichedAt()).isNotNull();
    assertThat(run.getHasIncident()).isFalse();
    assertThat(run.getToolIncidentCount()).isZero();
    assertThat(run.getFailureReasons()).isEmpty();
    assertThat(run.getRootProcessDefinitionKey()).isEqualTo(processId);
  }

  @Test
  void shouldStoreTheDurationOfTheRunsElementInstances() {
    // given a completed run, and its process instance with the run's element instance and another
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    persistProcessInstance(
        ProcessInstanceConstants.COMPLETED_STATE,
        flowNode(String.valueOf(runKey + 1), "agent", 42_000L),
        flowNode(String.valueOf(nextKey()), "askCustomer", 300_000L));

    // when
    enrich();

    // then only the run's own element instance counts
    final AgentRunDto run = getRun(runKey);
    assertThat(run.getEnrichedAt()).isNotNull();
    assertThat(run.getActiveDurationMs()).isEqualTo(42_000L);
  }

  @Test
  void shouldNotEnrichRunWhileItsProcessInstanceIsRunning() {
    // given
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    persistProcessInstance(ProcessInstanceConstants.ACTIVE_STATE);

    // when
    enrich();

    // then
    assertThat(getRun(runKey).getEnrichedAt()).isNull();
  }

  @Test
  void shouldEnrichRunAgainAfterALateIncident() {
    // given an enriched run
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    persistProcessInstance(ProcessInstanceConstants.COMPLETED_STATE);
    enrich();
    assertThat(getRun(runKey).getHasIncident()).isFalse();

    // when an incident on the agent element comes in late
    seedIncident(runKey + 1);
    importAllZeebeEntitiesFromLastIndex();

    // then the incident import marks the run for enrichment again
    assertThat(getRun(runKey).getEnrichedAt()).isNull();

    // when
    enrich();

    // then
    final AgentRunDto run = getRun(runKey);
    assertThat(run.getEnrichedAt()).isNotNull();
    assertThat(run.getHasIncident()).isTrue();
    assertThat(run.getFailureReasons())
        .singleElement()
        .satisfies(
            reason -> {
              assertThat(reason.getKind()).isEqualTo(AgentRunEnrichment.KIND_AGENT_INCIDENT);
              assertThat(reason.getMessage()).isEqualTo("model call failed");
            });
  }

  @Test
  void shouldRejectAnEnrichmentReadBeforeALateIncident() {
    // given the job read a completed run that it has not enriched yet
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    persistProcessInstance(ProcessInstanceConstants.COMPLETED_STATE);
    final PendingRun pending =
        embeddedOptimizeExtension
            .getBean(AgentRunEnrichmentReader.class)
            .getPendingRuns(null, 10_000)
            .stream()
            .filter(run -> run.run().getAgentInstanceId().equals(String.valueOf(runKey)))
            .findFirst()
            .orElseThrow();
    final AgentRunEnrichmentWriter writer =
        embeddedOptimizeExtension.getBean(AgentRunEnrichmentWriter.class);

    // when an incident comes in before the job writes what it calculated from that read
    writer.removeEnrichment(List.of(String.valueOf(processInstanceKey)));
    final List<String> changedSinceRead =
        writer.updateRuns(
            List.of(
                new RunUpdate(
                    pending.run().getAgentInstanceId(),
                    pending.seqNo(),
                    pending.primaryTerm(),
                    Map.of(AgentRunIndex.ENRICHED_AT, LocalDateUtil.getCurrentDateTime()))));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();

    // then the write is rejected, and the next interval enriches the run from fresh data
    assertThat(changedSinceRead).containsExactly(String.valueOf(runKey));
    assertThat(getRun(runKey).getEnrichedAt()).isNull();
  }

  @Test
  void shouldGiveUpOnRunWhoseProcessInstanceNeverEnds() {
    // given a run whose process instance never comes in, while the process import moves past the
    // end of the run
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    processImportedUntil(getRun(runKey).getEndDate().plusMinutes(1));
    final OffsetDateTime firstSeen = OffsetDateTime.now();
    LocalDateUtil.setCurrentTime(firstSeen);
    enrich();
    assertThat(getRun(runKey).getEnrichedAt()).isNull();

    // when
    LocalDateUtil.setCurrentTime(firstSeen.plus(GIVE_UP_AFTER));
    enrich();

    // then
    assertThat(getRun(runKey).getEnrichedAt())
        .isAtSameInstantAs(AgentRunEnrichment.ENRICHMENT_GAVE_UP);
  }

  @Test
  void shouldTryAGivenUpRunAgainAfterALateIncident() {
    // given a run the job gave up on
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    processImportedUntil(getRun(runKey).getEndDate().plusMinutes(1));
    final OffsetDateTime firstSeen = OffsetDateTime.now();
    LocalDateUtil.setCurrentTime(firstSeen);
    enrich();
    LocalDateUtil.setCurrentTime(firstSeen.plus(GIVE_UP_AFTER));
    enrich();
    assertThat(getRun(runKey).getEnrichedAt())
        .isAtSameInstantAs(AgentRunEnrichment.ENRICHMENT_GAVE_UP);

    // when its process instance and an incident come in after all
    persistProcessInstance(ProcessInstanceConstants.COMPLETED_STATE);
    seedIncident(runKey + 1);
    importAllZeebeEntitiesFromLastIndex();
    enrich();

    // then
    final AgentRunDto run = getRun(runKey);
    assertThat(run.getEnrichedAt()).isAfter(AgentRunEnrichment.ENRICHMENT_GAVE_UP);
    assertThat(run.getHasIncident()).isTrue();
  }

  @Test
  void shouldKeepWaitingWhileTheProcessImportHasNotPassedTheEndOfTheRun() {
    // given a process import that is behind the end of the run
    final long runKey = seedCompletedRun();
    importAllZeebeEntitiesFromScratch();
    processImportedUntil(getRun(runKey).getEndDate().minusMinutes(1));
    final OffsetDateTime firstSeen = OffsetDateTime.now();
    LocalDateUtil.setCurrentTime(firstSeen);
    enrich();

    // when
    LocalDateUtil.setCurrentTime(firstSeen.plus(GIVE_UP_AFTER).plusDays(7));
    enrich();

    // then
    assertThat(getRun(runKey).getEnrichedAt()).isNull();
  }

  @Test
  void shouldNotScheduleTheJobWhenAgenticPhase2IsDisabled() {
    // given the embedded Optimize started with the shipped configuration, where Phase 2 is off

    // when
    final AgentRunEnrichmentSchedulerService job =
        embeddedOptimizeExtension.getBean(AgentRunEnrichmentSchedulerService.class);

    // then
    assertThat(job.isScheduledToRun()).isFalse();
  }

  private void enrich() {
    embeddedOptimizeExtension.getBean(AgentRunEnrichmentSchedulerService.class).enrichPendingRuns();
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  private void setAgenticPhase2Enabled(final boolean enabled) {
    embeddedOptimizeExtension
        .getConfigurationService()
        .getAgenticPhase2Configuration()
        .setEnabled(enabled);
    embeddedOptimizeExtension.reloadConfiguration();
  }

  private AgentRunDto getRun(final long runKey) {
    return databaseIntegrationTestExtension
        .getAllDocumentsOfIndexAs(AGENT_INSTANCE_INDEX_NAME, AgentRunDto.class)
        .stream()
        .filter(run -> run.getAgentInstanceId().equals(String.valueOf(runKey)))
        .findFirst()
        .orElseThrow();
  }

  private void persistProcessInstance(final String state, final FlowNodeInstanceDto... flowNodes) {
    final ProcessInstanceDto processInstance =
        completedInstance(processId)
            .processInstanceId(String.valueOf(processInstanceKey))
            .processDefinitionId(String.valueOf(processDefinitionKey))
            .state(state)
            .dataSource(new ZeebeDataSourceDto(ZEEBE_RECORD_PREFIX, PARTITION))
            .flowNodeInstances(List.of(flowNodes))
            .build();
    persistProcessInstances(List.of(processInstance));
  }

  private FlowNodeInstanceDto flowNode(
      final String instanceKey, final String elementId, final long durationMs) {
    final FlowNodeInstanceDto flowNode =
        new FlowNodeInstanceDto(
            processId,
            "1",
            null,
            String.valueOf(processInstanceKey),
            elementId,
            "serviceTask",
            instanceKey);
    final OffsetDateTime end = OffsetDateTime.now().minusHours(1);
    flowNode.setStartDate(end.minusNanos(durationMs * 1_000_000L));
    flowNode.setEndDate(end);
    flowNode.setTotalDurationInMs(durationMs);
    return flowNode;
  }

  private void processImportedUntil(final OffsetDateTime timestamp) {
    final PositionBasedImportIndexDto importIndex = new PositionBasedImportIndexDto();
    importIndex.setDbTypeIndexRefersTo(
        ZeebeProcessInstanceImportIndexHandler.ZEEBE_PROC_INST_IMPORT_INDEX_DOC_ID);
    importIndex.setDataSource(new ZeebeDataSourceDto(ZEEBE_RECORD_PREFIX, PARTITION));
    importIndex.setPositionOfLastEntity(positionCounter.get());
    importIndex.setTimestampOfLastEntity(timestamp);
    importIndex.setLastImportExecutionTimestamp(timestamp);
    embeddedOptimizeExtension
        .getBean(PositionBasedImportIndexWriter.class)
        .importIndexes(List.of(importIndex));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  private long seedCompletedRun() {
    final long runKey = nextKey();
    seedAgentRecord(runKey, AgentInstanceIntent.CREATED, AgentInstanceStatus.INITIALIZING);
    seedAgentRecord(runKey, AgentInstanceIntent.COMPLETED, AgentInstanceStatus.COMPLETED);
    return runKey;
  }

  private void seedAgentRecord(
      final long runKey, final AgentInstanceIntent intent, final AgentInstanceStatus status) {
    final ZeebeAgentInstanceDataDto value = new ZeebeAgentInstanceDataDto();
    value.setAgentInstanceKey(runKey);
    value.setElementId("agent");
    value.setElementInstanceKey(runKey + 1);
    value.setElementInstanceKeys(List.of(runKey + 1));
    value.setBpmnProcessId(processId);
    value.setProcessDefinitionKey(processDefinitionKey);
    value.setProcessDefinitionVersion(1);
    value.setProcessInstanceKey(processInstanceKey);
    value.setRootProcessInstanceKey(processInstanceKey);
    value.setStatus(status);

    final long position = positionCounter.getAndIncrement();
    final ZeebeAgentInstanceRecordDto record = new ZeebeAgentInstanceRecordDto();
    record.setPosition(position);
    record.setKey(runKey);
    record.setPartitionId(PARTITION);
    record.setTimestamp(timestamp(position));
    record.setRecordType(RecordType.EVENT);
    record.setValueType(ValueType.AGENT_INSTANCE);
    record.setIntent(intent);
    record.setValue(value);
    databaseIntegrationTestExtension.addEntryWithRawIndex(
        ZEEBE_RECORD_PREFIX + "-" + ZEEBE_AGENT_INSTANCE_INDEX_NAME,
        String.valueOf(position),
        record);
  }

  private void seedIncident(final long elementInstanceKey) {
    final ZeebeIncidentDataDto value = new ZeebeIncidentDataDto();
    value.setBpmnProcessId(processId);
    value.setProcessDefinitionKey(processDefinitionKey);
    value.setProcessInstanceKey(processInstanceKey);
    value.setElementId("agent");
    value.setElementInstanceKey(elementInstanceKey);
    value.setErrorType(ErrorType.JOB_NO_RETRIES);
    value.setErrorMessage("model call failed");
    value.setTenantId("<default>");

    final long position = positionCounter.getAndIncrement();
    final ZeebeIncidentRecordDto record = new ZeebeIncidentRecordDto();
    record.setPosition(position);
    record.setKey(nextKey());
    record.setPartitionId(PARTITION);
    record.setTimestamp(timestamp(position));
    record.setRecordType(RecordType.EVENT);
    record.setValueType(ValueType.INCIDENT);
    record.setIntent(IncidentIntent.CREATED);
    record.setValue(value);
    databaseIntegrationTestExtension.addEntryWithRawIndex(
        ZEEBE_RECORD_PREFIX + "-" + ZEEBE_INCIDENT_INDEX_NAME, String.valueOf(position), record);
  }

  /** A key of a record on the test partition, as Zeebe creates them. */
  private long nextKey() {
    return Protocol.encodePartitionId(PARTITION, keyCounter.getAndIncrement());
  }

  private static long timestamp(final long position) {
    return BASE_TIMESTAMP_MS + position * 1000;
  }
}

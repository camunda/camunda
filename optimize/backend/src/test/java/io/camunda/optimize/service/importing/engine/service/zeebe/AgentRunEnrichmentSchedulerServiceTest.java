/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.engine.service.zeebe;

import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichmentSchedulerService.GIVE_UP_AFTER;
import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichmentSchedulerService.PAGE_SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.ProcessInstanceConstants;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.index.PositionBasedImportIndexDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.process.FlowNodeInstanceDto;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader;
import io.camunda.optimize.service.db.reader.AgentRunEnrichmentReader.PendingRun;
import io.camunda.optimize.service.db.reader.importindex.PositionBasedImportIndexReader;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.RunUpdate;
import io.camunda.optimize.service.importing.zeebe.handler.ZeebeProcessInstanceImportIndexHandler;
import io.camunda.optimize.service.security.util.LocalDateUtil;
import io.camunda.optimize.service.util.configuration.AgenticPhase2Configuration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import io.camunda.zeebe.protocol.Protocol;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AgentRunEnrichmentSchedulerServiceTest {

  private static final int PARTITION = 2;
  private static final OffsetDateTime RUN_END =
      OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
  private static final OffsetDateTime NOW = RUN_END.plusMinutes(5);
  private static final String PROCESS = "orderSupport";
  private static final String PROCESS_INSTANCE_ID = "500";

  private final AgentRunEnrichmentReader reader = mock(AgentRunEnrichmentReader.class);
  private final AgentRunEnrichmentWriter writer = mock(AgentRunEnrichmentWriter.class);
  private final PositionBasedImportIndexReader importIndexReader =
      mock(PositionBasedImportIndexReader.class);
  private ConfigurationService configurationService;
  private AgentRunEnrichmentSchedulerService service;

  @BeforeEach
  void setUp() {
    configurationService = ConfigurationServiceBuilder.createDefaultConfiguration();
    setPhase2Enabled(true);
    service =
        new AgentRunEnrichmentSchedulerService(
            configurationService, reader, writer, importIndexReader);
    LocalDateUtil.setCurrentTime(NOW);
    when(writer.updateRuns(any())).thenReturn(List.of());
  }

  @AfterEach
  void tearDown() {
    service.stop();
    LocalDateUtil.reset();
  }

  @Test
  void shouldEnrichRunWhoseProcessInstanceHasEnded() {
    // given
    final AgentRunDto run = run(1);
    pending(new PendingRun(run, 7L, 3L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getRunsOfProcessInstances(any())).thenReturn(List.of(run));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update -> {
              assertThat(update.agentInstanceId()).isEqualTo(run.getAgentInstanceId());
              assertThat(update.seqNo()).isEqualTo(7L);
              assertThat(update.primaryTerm()).isEqualTo(3L);
              assertThat(update.fields())
                  .containsEntry(AgentRunIndex.ENRICHED_AT, NOW)
                  .containsEntry(AgentRunIndex.HAS_INCIDENT, false)
                  .containsEntry(AgentRunIndex.TOOL_INCIDENT_COUNT, 0L)
                  .containsEntry(AgentRunIndex.FAILURE_REASONS, List.of())
                  .containsEntry(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, PROCESS);
            });
  }

  @Test
  void shouldWriteTheDurationOfTheRunsElementInstances() {
    // given
    final AgentRunDto run = run(1);
    run.setFlowNodeInstanceIds(List.of("10", "11"));
    pending(new PendingRun(run, 1L, 1L));
    processInstance(
        ProcessInstanceConstants.COMPLETED_STATE,
        flowNode("10", 4_000L),
        flowNode("11", 1_500L),
        flowNode("12", 9_000L));
    when(reader.getRunsOfProcessInstances(any())).thenReturn(List.of(run));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(AgentRunIndex.ACTIVE_DURATION_MS, 5_500L));
  }

  @Test
  void shouldWriteNoDurationWhenNoElementInstanceOfTheRunIsStored() {
    // given
    final AgentRunDto run = run(1);
    run.setFlowNodeInstanceIds(List.of("10"));
    pending(new PendingRun(run, 1L, 1L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getRunsOfProcessInstances(any())).thenReturn(List.of(run));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsKey(AgentRunIndex.ACTIVE_DURATION_MS)
                    .extractingByKey(AgentRunIndex.ACTIVE_DURATION_MS)
                    .isNull());
  }

  @Test
  void shouldEnrichRunOfTerminatedProcessInstance() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    processInstance(ProcessInstanceConstants.EXTERNALLY_TERMINATED_STATE);

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update -> assertThat(update.fields()).containsEntry(AgentRunIndex.ENRICHED_AT, NOW));
  }

  @Test
  void shouldLeaveRunWhoseProcessInstanceIsStillRunning() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    processInstance(ProcessInstanceConstants.ACTIVE_STATE);

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates()).isEmpty();
    verify(reader, never()).getRunsOfProcessInstances(any());
  }

  @Test
  void shouldLeaveRunWhoseProcessInstanceHasNoStateYet() {
    // given another import stored the process instance before the process import did
    pending(new PendingRun(run(1), 1L, 1L));
    processInstance(null);

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates()).isEmpty();
  }

  @Test
  void shouldLeaveRunWhoseProcessInstanceIsMissing() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());

    // when
    service.enrichPendingRuns();

    // then
    assertThat(writtenUpdates()).isEmpty();
  }

  @Test
  void shouldReadProcessInstanceFromTheIndexOfItsProcess() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());

    // when
    service.enrichPendingRuns();

    // then
    verify(reader).getProcessInstances(Map.of(PROCESS_INSTANCE_ID, PROCESS));
  }

  @Test
  void shouldPassTheProcessOfAnotherTopLevelProcessInstance() {
    // given a run reached through a call activity
    final AgentRunDto run = run(1);
    run.setRootProcessInstanceId("100");
    pending(new PendingRun(run, 1L, 1L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getProcessDefinitionKeys(any())).thenReturn(Map.of("100", "orderIntake"));

    // when
    service.enrichPendingRuns();

    // then
    verify(reader).getProcessDefinitionKeys(Set.of("100"));
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, "orderIntake"));
  }

  @Test
  void shouldReadEveryPageOfPendingRuns() {
    // given a full first page and a second page with one run
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    final PendingRun lastRun = new PendingRun(run(PAGE_SIZE + 1), 1L, 1L);
    final String lastIdOfFirstPage = firstPage.get(PAGE_SIZE - 1).run().getAgentInstanceId();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getPendingRuns(eq(lastIdOfFirstPage), anyInt())).thenReturn(List.of(lastRun));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);

    // when
    service.enrichPendingRuns();

    // then
    verify(reader).getPendingRuns(null, PAGE_SIZE);
    verify(reader).getPendingRuns(lastIdOfFirstPage, PAGE_SIZE);
    assertThat(allWrittenUpdates()).hasSize(PAGE_SIZE + 1);
  }

  @Test
  void shouldGiveUpOnRunAfterWaitingOnceTheProcessImportPassedTheEndOfTheRun() {
    // given a run whose process instance never arrives
    pending(new PendingRun(run(1), 4L, 2L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then
    final List<List<RunUpdate>> writes = allWrites();
    assertThat(writes.get(0)).isEmpty();
    assertThat(writes.get(1))
        .singleElement()
        .satisfies(
            update -> {
              assertThat(update.seqNo()).isEqualTo(4L);
              assertThat(update.primaryTerm()).isEqualTo(2L);
              assertThat(update.fields())
                  .containsExactly(
                      Map.entry(AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP));
            });
  }

  @Test
  void shouldReadTheProcessImportOfTheRunsPartition() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then
    final ArgumentCaptor<ZeebeDataSourceDto> dataSource =
        ArgumentCaptor.forClass(ZeebeDataSourceDto.class);
    verify(importIndexReader)
        .getImportIndex(
            eq(ZeebeProcessInstanceImportIndexHandler.ZEEBE_PROC_INST_IMPORT_INDEX_DOC_ID),
            dataSource.capture());
    assertThat(dataSource.getValue().getPartitionId()).isEqualTo(PARTITION);
  }

  @Test
  void shouldKeepWaitingWhileTheProcessImportHasNotReachedTheEndOfTheRun() {
    // given a process import that is stuck before the end of the run
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.minusSeconds(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER).plusDays(30));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldKeepWaitingBeforeTheRunWaitedLongEnough() {
    // given the process import has passed the end of the run
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusDays(3));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER).minusMinutes(1));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldKeepWaitingForRunWithoutProcessImportProgress() {
    // given the process import has stored nothing for the partition
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    when(importIndexReader.getImportIndex(any(), any())).thenReturn(Optional.empty());
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldStartTheWaitAgainForRunThatWasNoLongerPending() {
    // given a run that waited, then left the pending runs (a late incident later brings it back)
    final PendingRun pending = new PendingRun(run(1), 1L, 1L);
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusDays(3));
    when(reader.getPendingRuns(any(), anyInt()))
        .thenReturn(List.of(pending))
        .thenReturn(List.of())
        .thenReturn(List.of(pending));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plusHours(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then the 24 hours count from when the run came back
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldContinueAfterAFailedInterval() {
    // given
    when(reader.getPendingRuns(any(), anyInt())).thenThrow(new IllegalStateException("down"));

    // when / then the scheduled task survives for the next interval
    assertThatNoException().isThrownBy(service::enrichPendingRuns);
  }

  @Test
  void shouldScheduleTheJobWhenPhase2IsEnabled() {
    // when
    service.init();

    // then
    assertThat(service.isScheduledToRun()).isTrue();
  }

  @Test
  void shouldNotScheduleTheJobWhenPhase2IsDisabled() {
    // given
    setPhase2Enabled(false);

    // when
    service.init();

    // then
    assertThat(service.isScheduledToRun()).isFalse();
    verify(reader, never()).getPendingRuns(any(), anyInt());
  }

  private void setPhase2Enabled(final boolean enabled) {
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();
    phase2.setEnabled(enabled);
    configurationService.setAgenticPhase2Configuration(phase2);
  }

  private void pending(final PendingRun... runs) {
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(List.of(runs));
  }

  private void processInstance(final String state, final FlowNodeInstanceDto... flowNodes) {
    final ProcessInstanceDto processInstance = new ProcessInstanceDto();
    processInstance.setProcessInstanceId(PROCESS_INSTANCE_ID);
    processInstance.setProcessDefinitionKey(PROCESS);
    processInstance.setState(state);
    processInstance.setFlowNodeInstances(new ArrayList<>(List.of(flowNodes)));
    processInstance.setIncidents(new ArrayList<>());
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, processInstance));
  }

  private void processImportedUntil(final OffsetDateTime timestamp) {
    final PositionBasedImportIndexDto importIndex = new PositionBasedImportIndexDto();
    importIndex.setTimestampOfLastEntity(timestamp);
    when(importIndexReader.getImportIndex(any(), any())).thenReturn(Optional.of(importIndex));
  }

  private List<RunUpdate> writtenUpdates() {
    final List<List<RunUpdate>> writes = allWrites();
    assertThat(writes).hasSize(1);
    return writes.get(0);
  }

  private List<RunUpdate> allWrittenUpdates() {
    return allWrites().stream().flatMap(List::stream).toList();
  }

  @SuppressWarnings("unchecked")
  private List<List<RunUpdate>> allWrites() {
    final ArgumentCaptor<List<RunUpdate>> updates = ArgumentCaptor.forClass(List.class);
    verify(writer, atLeast(0)).updateRuns(updates.capture());
    return updates.getAllValues();
  }

  private static FlowNodeInstanceDto flowNode(final String instanceKey, final long durationMs) {
    final FlowNodeInstanceDto flowNode = new FlowNodeInstanceDto();
    flowNode.setFlowNodeInstanceId(instanceKey);
    flowNode.setFlowNodeId("agent");
    flowNode.setTotalDurationInMs(durationMs);
    return flowNode;
  }

  private static AgentRunDto run(final int sequence) {
    final AgentRunDto run = new AgentRunDto();
    run.setAgentInstanceId(String.valueOf(Protocol.encodePartitionId(PARTITION, sequence)));
    run.setAgentId(PROCESS + ":agent");
    run.setFlowNodeId("agent");
    run.setProcessDefinitionKey(PROCESS);
    run.setProcessInstanceId(PROCESS_INSTANCE_ID);
    run.setRootProcessInstanceId(PROCESS_INSTANCE_ID);
    run.setStartDate(RUN_END.minusMinutes(1));
    run.setLastActivityDate(RUN_END.minusSeconds(10));
    run.setEndDate(RUN_END);
    return run;
  }
}

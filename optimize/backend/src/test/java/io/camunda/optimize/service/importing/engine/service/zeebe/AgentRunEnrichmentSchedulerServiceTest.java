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
import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichmentSchedulerService.ROOT_WAIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter.UpdateResult;
import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.importing.zeebe.handler.ZeebeProcessInstanceImportIndexHandler;
import io.camunda.optimize.service.security.util.LocalDateUtil;
import io.camunda.optimize.service.util.configuration.AgenticPhase2Configuration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import io.camunda.zeebe.protocol.Protocol;
import io.github.netmikey.logunit.api.LogCapturer;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.event.Level;

class AgentRunEnrichmentSchedulerServiceTest {

  private static final int PARTITION = 2;
  private static final OffsetDateTime RUN_END =
      OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
  private static final OffsetDateTime NOW = RUN_END.plusMinutes(5);
  private static final String PROCESS = "orderSupport";
  private static final String PROCESS_INSTANCE_ID = "500";

  @RegisterExtension
  private final LogCapturer logs =
      LogCapturer.create().captureForType(AgentRunEnrichmentSchedulerService.class, Level.DEBUG);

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
    when(writer.updateRuns(any())).thenReturn(new UpdateResult(List.of(), Map.of()));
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
  void shouldNotLookUpATopLevelProcessForARunWhoseRecordHasNoRootKey() {
    // given a process instance from before 8.8, whose agent record has the root key -1
    final AgentRunDto run = run(1);
    run.setRootProcessInstanceId("-1");
    pending(new PendingRun(run, 1L, 1L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);

    // when
    service.enrichPendingRuns();

    // then
    verify(reader).getProcessDefinitionKeys(Set.of());
    assertThat(writtenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, PROCESS));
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
  void shouldNotGiveUpOnARunWhoseProcessInstanceIsStillActive() {
    // given a run whose process instance stays active, as with an end execution listener of the
    // process that has no worker, and a process import that has passed the end of the run
    pending(new PendingRun(run(1), 1L, 1L));
    processInstance(ProcessInstanceConstants.ACTIVE_STATE);
    processImportedUntil(RUN_END.plusDays(3));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER).plusDays(30));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates()).isEmpty();
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.WARN);
  }

  @Test
  void shouldEnrichARunWhoseProcessInstanceHasItsElementInstanceButNoStateOnceItEnds() {
    // given a process instance without a state, because Optimize lost its activation record, that
    // holds the element instance of the run, and a process import that has passed the end of the
    // run
    final AgentRunDto run = run(1);
    run.setFlowNodeInstanceIds(new ArrayList<>(List.of("100")));
    pending(new PendingRun(run, 1L, 1L));
    final ProcessInstanceDto withoutState = processInstanceWithState(null);
    final FlowNodeInstanceDto elementInstance = new FlowNodeInstanceDto();
    elementInstance.setFlowNodeInstanceId("100");
    elementInstance.setFlowNodeId("agent");
    withoutState.setFlowNodeInstances(new ArrayList<>(List.of(elementInstance)));
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, withoutState));
    processImportedUntil(RUN_END.plusDays(3));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER).plusDays(30));
    service.enrichPendingRuns();

    // when the process instance ends after that wait
    final OffsetDateTime end = NOW.plus(GIVE_UP_AFTER).plusDays(31);
    LocalDateUtil.setCurrentTime(end);
    final ProcessInstanceDto ended = endedProcessInstance();
    ended.setFlowNodeInstances(new ArrayList<>(List.of(elementInstance)));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of(PROCESS_INSTANCE_ID, ended));
    service.enrichPendingRuns();

    // then the run was not given up, and is enriched
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update -> assertThat(update.fields()).containsEntry(AgentRunIndex.ENRICHED_AT, end));
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.WARN);
  }

  @Test
  void shouldGiveUpOnARunWhoseProcessInstanceHasNoStateAndOnlyOtherElementInstances() {
    // given a process instance without a state that holds only an element instance of another
    // element, as the user task import writes it
    final AgentRunDto run = run(1);
    run.setFlowNodeInstanceIds(new ArrayList<>(List.of("100")));
    pending(new PendingRun(run, 1L, 1L));
    final ProcessInstanceDto withoutState = processInstanceWithState(null);
    final FlowNodeInstanceDto userTask = new FlowNodeInstanceDto();
    userTask.setFlowNodeInstanceId("200");
    userTask.setFlowNodeId("userTask");
    withoutState.setFlowNodeInstances(new ArrayList<>(List.of(userTask)));
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, withoutState));
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsExactly(
                        Map.entry(
                            AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP)));
  }

  @Test
  void shouldGiveUpOnARunWhoseProcessInstanceOnlyOtherImportsStored() {
    // given a process instance without a state, which the process import never stored
    pending(new PendingRun(run(1), 1L, 1L));
    processInstance(null);
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsExactly(
                        Map.entry(
                            AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP)));
  }

  @Test
  void shouldStartTheWaitAgainForARunWhoseProcessInstanceWasActiveInBetween() {
    // given a run whose process instance is missing, then active, then missing again
    pending(new PendingRun(run(1), 1L, 1L));
    processImportedUntil(RUN_END.plusDays(3));
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of())
        .thenReturn(
            Map.of(
                PROCESS_INSTANCE_ID,
                processInstanceWithState(ProcessInstanceConstants.ACTIVE_STATE)))
        .thenReturn(Map.of());
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plusHours(1));
    service.enrichPendingRuns();

    // when the first wait would be over
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then the wait counts from the interval after the process instance was active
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

  @Test
  void shouldReadTheProcessImportBeforeTheProcessInstances() {
    // given a run that has waited long enough to be given up
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));

    // when
    service.enrichPendingRuns();

    // then
    final InOrder order = inOrder(importIndexReader, reader);
    order.verify(importIndexReader).getImportIndex(any(), any());
    order.verify(reader).getProcessInstances(anyMap());
  }

  @Test
  void shouldNotGiveUpWhenTheProcessImportReachesTheRunAfterTheProcessInstanceRead() {
    // given a process import that stores the ended process instance right after the job read it
    pending(new PendingRun(run(1), 1L, 1L));
    final PositionBasedImportIndexDto beforeTheRunEnd = importIndex(RUN_END.minusSeconds(1));
    final PositionBasedImportIndexDto afterTheRunEnd = importIndex(RUN_END.plusSeconds(1));
    final AtomicReference<PositionBasedImportIndexDto> progress =
        new AtomicReference<>(beforeTheRunEnd);
    when(importIndexReader.getImportIndex(any(), any()))
        .thenAnswer(invocation -> Optional.of(progress.get()));
    when(reader.getProcessInstances(anyMap()))
        .thenAnswer(
            invocation -> {
              progress.set(afterTheRunEnd);
              return Map.of();
            });
    service.enrichPendingRuns();
    progress.set(beforeTheRunEnd);
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));

    // when
    service.enrichPendingRuns();

    // then the progress read before the process instance read decides, so the run keeps waiting
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldNotReadTheProcessImportForRunsThatHaveNotWaitedLongEnough() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());

    // when
    service.enrichPendingRuns();

    // then
    verify(importIndexReader, never()).getImportIndex(any(), any());
  }

  @Test
  void shouldLogTheGiveUpOnceItIsWritten() {
    // given
    pending(new PendingRun(run(1), 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getMessage())
                  .contains("Gave up enriching agent run [" + run(1).getAgentInstanceId() + "]")
                  .contains("waiting for at least PT24H")
                  .contains("has reached the end of the run");
            });
  }

  @Test
  void shouldNotLogTheGiveUpOfARunThatChangedSinceItWasRead() {
    // given a late incident that changed the run before the give-up was written
    final AgentRunDto run = run(1);
    pending(new PendingRun(run, 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    when(writer.updateRuns(any()))
        .thenReturn(new UpdateResult(List.of(run.getAgentInstanceId()), Map.of()));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.WARN);
  }

  @Test
  void shouldLogTheGiveUpOfARunWrittenWhileAnotherRunOfTheWriteFailed() {
    // given two runs to give up, and a write in which the second one fails, for example because
    // it no longer exists
    final AgentRunDto written = run(1);
    final AgentRunDto failed = run(2);
    pending(new PendingRun(written, 1L, 1L), new PendingRun(failed, 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    when(writer.updateRuns(any()))
        .thenReturn(
            new UpdateResult(List.of(), Map.of(failed.getAgentInstanceId(), "document missing")));

    // when
    service.enrichPendingRuns();

    // then
    assertThat(logs.getEvents())
        .filteredOn(event -> event.getLevel() == Level.WARN)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage())
                    .contains(
                        "Gave up enriching agent run [" + written.getAgentInstanceId() + "]"));
    assertThat(logs.getEvents())
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.ERROR);
              assertThat(event.getThrowable())
                  .hasMessageContaining(failed.getAgentInstanceId())
                  .hasMessageContaining("document missing");
            });
  }

  @Test
  void shouldGiveUpRightAwayOnTheNextScanAfterAGiveUpThatChangedSinceItWasRead() {
    // given a give-up whose write found the run changed, for example by the incident import
    final AgentRunDto run = run(1);
    pending(new PendingRun(run, 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    processImportedUntil(RUN_END.plusSeconds(1));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    when(writer.updateRuns(any()))
        .thenReturn(new UpdateResult(List.of(run.getAgentInstanceId()), Map.of()))
        .thenReturn(new UpdateResult(List.of(), Map.of()));
    service.enrichPendingRuns();

    // when the run is still pending at the next scan
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER).plusSeconds(10));
    service.enrichPendingRuns();

    // then the run is given up again, without waiting another 24 hours
    assertThat(allWrittenUpdates()).hasSize(2);
    assertThat(logs.getEvents())
        .filteredOn(event -> event.getLevel() == Level.WARN)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage())
                    .contains("Gave up enriching agent run [" + run.getAgentInstanceId() + "]"));
  }

  @Test
  void shouldEnrichTheNextPageWhenAPageFails() {
    // given two pages, and a process instance read that fails for the first one
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    final PendingRun lastRun = new PendingRun(run(PAGE_SIZE + 1), 1L, 1L);
    final String lastIdOfFirstPage = firstPage.get(PAGE_SIZE - 1).run().getAgentInstanceId();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getPendingRuns(eq(lastIdOfFirstPage), anyInt())).thenReturn(List.of(lastRun));
    when(reader.getProcessInstances(anyMap()))
        .thenThrow(new IllegalStateException("shard unavailable"))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, endedProcessInstance()));

    // when
    service.enrichPendingRuns();

    // then the second page is enriched, and the first page stays pending
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.agentInstanceId()).isEqualTo(lastRun.run().getAgentInstanceId()));
    assertThat(logs.getEvents())
        .anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.ERROR));
  }

  @Test
  void shouldDropTheWaitOfARunThatLeftThePendingRunsWhileAnotherPageFailed() {
    // given a run that waited, then left the pending runs in an interval in which another page
    // failed, and later came back
    final PendingRun returning = new PendingRun(run(1), 1L, 1L);
    final List<PendingRun> failingPage =
        IntStream.rangeClosed(2, PAGE_SIZE + 1)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    when(reader.getPendingRuns(
            eq(failingPage.get(PAGE_SIZE - 1).run().getAgentInstanceId()), anyInt()))
        .thenReturn(List.of());
    when(reader.getPendingRuns(isNull(), anyInt()))
        .thenReturn(List.of(returning))
        .thenReturn(failingPage)
        .thenReturn(List.of(returning));
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of())
        .thenThrow(new IllegalStateException("shard unavailable"))
        .thenReturn(Map.of());
    processImportedUntil(RUN_END.plusDays(3));
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plusHours(1));
    service.enrichPendingRuns();

    // when the first wait would be over
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then the 24 hours count from when the run came back
    verify(reader, times(3)).getPendingRuns(isNull(), anyInt());
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldKeepTheWaitOfRunsOnAFailedPage() {
    // given a run that waits, then is on a page that fails one interval later
    pending(new PendingRun(run(1), 1L, 1L));
    processImportedUntil(RUN_END.plusSeconds(1));
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of())
        .thenThrow(new IllegalStateException("shard unavailable"))
        .thenReturn(Map.of());
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plusHours(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(GIVE_UP_AFTER));
    service.enrichPendingRuns();

    // then the 24 hours still count from the first interval
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(
                        AgentRunIndex.ENRICHED_AT, AgentRunEnrichment.ENRICHMENT_GAVE_UP));
  }

  @Test
  void shouldEndTheIntervalWhenTheNextPageCannotBeRead() {
    // given a full first page, and a failing read of the second page
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getPendingRuns(
            eq(firstPage.get(PAGE_SIZE - 1).run().getAgentInstanceId()), anyInt()))
        .thenThrow(new IllegalStateException("down"));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);

    // when
    service.enrichPendingRuns();

    // then the first page is written, and the failure ends the interval without ending the job
    assertThat(allWrittenUpdates()).hasSize(PAGE_SIZE);
    assertThat(logs.getEvents())
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.ERROR);
              assertThat(event.getMessage()).contains("Could not enrich agent runs");
            });
  }

  @Test
  void shouldStopTheScanBetweenPagesOnceTheJobIsStopped() {
    // given a full first page, read while the job is being stopped
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    when(reader.getPendingRuns(isNull(), anyInt()))
        .thenAnswer(
            invocation -> {
              Thread.currentThread().interrupt();
              return firstPage;
            });
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);

    // when
    try {
      service.enrichPendingRuns();
    } finally {
      Thread.interrupted();
    }

    // then the page in hand is finished, and no further page is read
    verify(reader).getPendingRuns(any(), anyInt());
    assertThat(allWrittenUpdates()).hasSize(PAGE_SIZE);
  }

  @Test
  void shouldStopTheScanWhenTheDatabaseClientTurnsTheStopIntoAnError() {
    // given a full first page whose process instance read is ended by a stop, and a client that
    // reports the stop as an error and clears the interrupt flag
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getProcessInstances(anyMap()))
        .thenAnswer(
            invocation -> {
              service.stop();
              throw new OptimizeRuntimeException(
                  "Could not read", new InterruptedIOException("interrupted while waiting"));
            });

    // when
    service.enrichPendingRuns();

    // then no further page is read, and nothing is logged as an error
    verify(reader).getPendingRuns(any(), anyInt());
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.ERROR);
  }

  @Test
  void shouldNotLogAnErrorWhenTheJobIsStoppedWhileReadingAPage() {
    // given a read of the pending runs that is ended by a stop, and a client that reports the
    // stop as an error
    when(reader.getPendingRuns(isNull(), anyInt()))
        .thenAnswer(
            invocation -> {
              service.stop();
              throw new OptimizeRuntimeException(
                  "Could not read", new InterruptedIOException("interrupted while waiting"));
            });

    // when
    service.enrichPendingRuns();

    // then the scan ends without an error, and nothing is written
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.ERROR);
    verify(writer, never()).updateRuns(any());
  }

  @Test
  void shouldRestoreTheInterruptWhenTheDatabaseClientClearsIt() {
    // given a full first page whose process instance read is interrupted, and a client that
    // reports the interrupt as an error and clears the flag
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getProcessInstances(anyMap()))
        .thenThrow(
            new OptimizeRuntimeException(
                "Could not read", new InterruptedException("interrupted while waiting")));

    // when
    try {
      service.enrichPendingRuns();

      // then the thread is interrupted again, no further page is read, and nothing is logged as
      // an error
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    verify(reader).getPendingRuns(any(), anyInt());
    assertThat(logs.getEvents()).noneMatch(event -> event.getLevel() == Level.ERROR);
  }

  @Test
  void shouldGoOnWithTheNextPageAfterADatabaseTimeout() {
    // given two pages, and a process instance read of the first page that times out
    final List<PendingRun> firstPage =
        IntStream.rangeClosed(1, PAGE_SIZE)
            .mapToObj(sequence -> new PendingRun(run(sequence), 1L, 1L))
            .toList();
    final PendingRun lastRun = new PendingRun(run(PAGE_SIZE + 1), 1L, 1L);
    final String lastIdOfFirstPage = firstPage.get(PAGE_SIZE - 1).run().getAgentInstanceId();
    when(reader.getPendingRuns(isNull(), anyInt())).thenReturn(firstPage);
    when(reader.getPendingRuns(eq(lastIdOfFirstPage), anyInt())).thenReturn(List.of(lastRun));
    when(reader.getProcessInstances(anyMap()))
        .thenThrow(
            new OptimizeRuntimeException(
                "Could not read", new SocketTimeoutException("Read timed out")))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, endedProcessInstance()));

    // when
    service.enrichPendingRuns();

    // then the timeout fails only the first page: the second page is read and enriched
    verify(reader).getPendingRuns(eq(lastIdOfFirstPage), anyInt());
    assertThat(allWrittenUpdates())
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.agentInstanceId()).isEqualTo(lastRun.run().getAgentInstanceId()));
    assertThat(logs.getEvents())
        .anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.ERROR));
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  void shouldNotHoldUpStopWhileAScanIsRunning() throws Exception {
    // given a scan that is blocked reading the database
    final CountDownLatch scanStarted = new CountDownLatch(1);
    final CountDownLatch releaseScan = new CountDownLatch(1);
    when(reader.getPendingRuns(any(), anyInt()))
        .thenAnswer(
            invocation -> {
              scanStarted.countDown();
              releaseScan.await(10, TimeUnit.SECONDS);
              return List.of();
            });
    service.init();
    final Thread scan = new Thread(service::enrichPendingRuns);
    scan.start();
    assertThat(scanStarted.await(10, TimeUnit.SECONDS)).isTrue();

    try {
      // when / then
      assertThat(CompletableFuture.runAsync(service::stop)).succeedsWithin(Duration.ofSeconds(5));
      assertThat(service.isScheduledToRun()).isFalse();
    } finally {
      releaseScan.countDown();
      scan.join(10_000);
    }
  }

  @Test
  void shouldWaitForATopLevelProcessInstanceThatIsNotFoundYet() {
    // given a run reached through a call activity, whose top-level process instance is found only
    // at the second interval
    final AgentRunDto run = run(1);
    run.setRootProcessInstanceId("100");
    pending(new PendingRun(run, 1L, 1L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getProcessDefinitionKeys(any()))
        .thenReturn(Map.of())
        .thenReturn(Map.of("100", "orderIntake"));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plusSeconds(10));
    service.enrichPendingRuns();

    // then
    final List<List<RunUpdate>> writes = allWrites();
    assertThat(writes.get(0)).isEmpty();
    assertThat(writes.get(1))
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, "orderIntake"));
  }

  @Test
  void shouldEnrichWithoutTheTopLevelProcessOnceTheWaitForItIsOver() {
    // given a run whose top-level process instance is never found
    final AgentRunDto run = run(1);
    run.setRootProcessInstanceId("100");
    pending(new PendingRun(run, 1L, 1L));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getProcessDefinitionKeys(any())).thenReturn(Map.of());
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plus(ROOT_WAIT).minusSeconds(1));
    service.enrichPendingRuns();

    // when
    LocalDateUtil.setCurrentTime(NOW.plus(ROOT_WAIT));
    service.enrichPendingRuns();

    // then
    final List<List<RunUpdate>> writes = allWrites();
    assertThat(writes.get(0)).isEmpty();
    assertThat(writes.get(1)).isEmpty();
    assertThat(writes.get(2))
        .singleElement()
        .satisfies(
            update ->
                assertThat(update.fields())
                    .containsEntry(AgentRunIndex.ROOT_PROCESS_DEFINITION_KEY, null)
                    .containsEntry(AgentRunIndex.ENRICHED_AT, NOW.plus(ROOT_WAIT)));
  }

  @Test
  void shouldNotCountTheWaitForTheProcessInstanceTowardsTheWaitForTheTopLevelOne() {
    // given a run that waited an hour for its process instance
    final AgentRunDto run = run(1);
    run.setRootProcessInstanceId("100");
    pending(new PendingRun(run, 1L, 1L));
    when(reader.getProcessInstances(anyMap())).thenReturn(Map.of());
    service.enrichPendingRuns();
    LocalDateUtil.setCurrentTime(NOW.plusHours(1));
    processInstance(ProcessInstanceConstants.COMPLETED_STATE);
    when(reader.getProcessDefinitionKeys(any())).thenReturn(Map.of());

    // when the process instance has ended, but the top-level one is not found yet
    service.enrichPendingRuns();

    // then the run waits for it
    assertThat(allWrittenUpdates()).isEmpty();
  }

  @Test
  void shouldNotScheduleTheJobWithAnIntervalBelowOneSecond() {
    // given
    configurationService.getAgenticPhase2Configuration().setEnrichmentIntervalInSeconds(0);

    // when / then
    assertThatThrownBy(service::init)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("agentic.phase2.enrichmentIntervalInSeconds");
    assertThat(service.isScheduledToRun()).isFalse();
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
    when(reader.getProcessInstances(anyMap()))
        .thenReturn(Map.of(PROCESS_INSTANCE_ID, processInstanceWithState(state, flowNodes)));
  }

  private static ProcessInstanceDto endedProcessInstance() {
    return processInstanceWithState(ProcessInstanceConstants.COMPLETED_STATE);
  }

  private static ProcessInstanceDto processInstanceWithState(
      final String state, final FlowNodeInstanceDto... flowNodes) {
    final ProcessInstanceDto processInstance = new ProcessInstanceDto();
    processInstance.setProcessInstanceId(PROCESS_INSTANCE_ID);
    processInstance.setProcessDefinitionKey(PROCESS);
    processInstance.setState(state);
    processInstance.setFlowNodeInstances(new ArrayList<>(List.of(flowNodes)));
    processInstance.setIncidents(new ArrayList<>());
    return processInstance;
  }

  private void processImportedUntil(final OffsetDateTime timestamp) {
    when(importIndexReader.getImportIndex(any(), any()))
        .thenReturn(Optional.of(importIndex(timestamp)));
  }

  private static PositionBasedImportIndexDto importIndex(final OffsetDateTime timestamp) {
    final PositionBasedImportIndexDto importIndex = new PositionBasedImportIndexDto();
    importIndex.setTimestampOfLastEntity(timestamp);
    return importIndex;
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

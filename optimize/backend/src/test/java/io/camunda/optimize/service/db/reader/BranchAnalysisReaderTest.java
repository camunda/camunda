/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.DefinitionType;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.query.analysis.BranchAnalysisOutcomeDto;
import io.camunda.optimize.dto.optimize.query.analysis.BranchAnalysisRequestDto;
import io.camunda.optimize.dto.optimize.query.analysis.BranchAnalysisResponseDto;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BranchAnalysisReaderTest {

  private static final String PROCESS_KEY = "branchAnalysisProcess";

  private DefinitionService definitionService;
  private RecordingBranchAnalysisReader reader;

  @BeforeEach
  void setUp() {
    definitionService = mock(DefinitionService.class);
    reader = new RecordingBranchAnalysisReader(definitionService);
  }

  @Test
  void shouldExcludeTheOtherBranchesWhenAnalysingEachGatewayOutcome() {
    // given
    givenProcess(
        Bpmn.createExecutableProcess(PROCESS_KEY)
            .startEvent("start")
            .exclusiveGateway("split")
            .manualTask("taskA")
            .exclusiveGateway("merge")
            .endEvent("end")
            .moveToNode("split")
            .manualTask("taskB")
            .connectTo("merge")
            .done());
    reader.withFlowNodeCounts(Map.of("taskA", 12L, "taskB", 7L, "end", 20L));
    reader.withReachedEndCounts(Map.of("taskA", 5L, "taskB", 3L));

    // when
    final BranchAnalysisResponseDto response = analyse("split", "end");

    // then
    assertThat(response.getEndEvent()).isEqualTo("end");
    assertThat(response.getTotal()).isEqualTo(20L);
    assertThat(response.getFollowingNodes()).containsOnlyKeys("taskA", "taskB");
    assertThat(response.getFollowingNodes().get("taskA"))
        .returns("taskA", BranchAnalysisOutcomeDto::getActivityId)
        .returns(12L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(5L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(response.getFollowingNodes().get("taskB"))
        .returns("taskB", BranchAnalysisOutcomeDto::getActivityId)
        .returns(7L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(3L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(reader.excludedActivitiesByFlowNode)
        .containsOnly(
            Map.entry("taskA", Set.of("taskB")),
            Map.entry("taskB", Set.of("taskA")),
            Map.entry("end", Set.of()));
    assertThat(reader.reachedEndQueries).containsOnly("taskA", "taskB");
  }

  @Test
  void shouldNotExcludeAGatewayOutcomeThatOtherFlowsAlsoLeadTo() {
    // given
    givenProcess(
        Bpmn.createExecutableProcess(PROCESS_KEY)
            .startEvent("start")
            .manualTask("retry")
            .exclusiveGateway("split")
            .manualTask("taskB")
            .endEvent("end")
            .moveToNode("split")
            .connectTo("retry")
            .done());
    reader.withFlowNodeCounts(Map.of("retry", 14L, "taskB", 6L, "end", 18L));
    reader.withReachedEndCounts(Map.of("retry", 9L, "taskB", 2L));

    // when
    final BranchAnalysisResponseDto response = analyse("split", "end");

    // then
    assertThat(response.getEndEvent()).isEqualTo("end");
    assertThat(response.getTotal()).isEqualTo(18L);
    assertThat(response.getFollowingNodes()).containsOnlyKeys("retry", "taskB");
    assertThat(response.getFollowingNodes().get("retry"))
        .returns("retry", BranchAnalysisOutcomeDto::getActivityId)
        .returns(14L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(9L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(response.getFollowingNodes().get("taskB"))
        .returns("taskB", BranchAnalysisOutcomeDto::getActivityId)
        .returns(6L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(2L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(reader.excludedActivitiesByFlowNode)
        .containsOnly(
            Map.entry("retry", Set.of("taskB")),
            Map.entry("taskB", Set.of()),
            Map.entry("end", Set.of()));
  }

  @Test
  void shouldReportNoReachedEndWhenTheEndCannotBeReachedFromTheGateway() {
    // given
    givenProcess(
        Bpmn.createExecutableProcess(PROCESS_KEY)
            .startEvent("start")
            .manualTask("beforeSplit")
            .exclusiveGateway("split")
            .manualTask("taskA")
            .endEvent("endA")
            .moveToNode("split")
            .manualTask("taskB")
            .endEvent("endB")
            .done());
    reader.withFlowNodeCounts(Map.of("taskA", 11L, "taskB", 8L, "beforeSplit", 19L));

    // when
    final BranchAnalysisResponseDto response = analyse("split", "beforeSplit");

    // then
    assertThat(response.getEndEvent()).isEqualTo("beforeSplit");
    assertThat(response.getTotal()).isEqualTo(19L);
    assertThat(response.getFollowingNodes()).containsOnlyKeys("taskA", "taskB");
    assertThat(response.getFollowingNodes().get("taskA"))
        .returns("taskA", BranchAnalysisOutcomeDto::getActivityId)
        .returns(11L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(0L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(response.getFollowingNodes().get("taskB"))
        .returns("taskB", BranchAnalysisOutcomeDto::getActivityId)
        .returns(8L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(0L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(reader.reachedEndQueries).isEmpty();
  }

  @Test
  void shouldAnalyseProcessExportedFromModeler() throws IOException {
    // given
    final String xml;
    try (final InputStream stream =
        getClass().getResourceAsStream("/bpmn/branch-analysis-modeler-process.bpmn")) {
      assertThat(stream).isNotNull();
      xml = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    givenProcessXml(xml);
    reader.withFlowNodeCounts(
        Map.of(
            "ServiceTask_AutoApprove", 15L,
            "UserTask_ManualReview", 9L,
            "EndEvent_Completed", 14L));
    reader.withReachedEndCounts(
        Map.of(
            "ServiceTask_AutoApprove", 10L,
            "UserTask_ManualReview", 4L));

    // when
    final BranchAnalysisResponseDto response = analyse("Gateway_Decision", "EndEvent_Completed");

    // then
    assertThat(response.getEndEvent()).isEqualTo("EndEvent_Completed");
    assertThat(response.getTotal()).isEqualTo(14L);
    assertThat(response.getFollowingNodes())
        .containsOnlyKeys("ServiceTask_AutoApprove", "UserTask_ManualReview");
    assertThat(response.getFollowingNodes().get("ServiceTask_AutoApprove"))
        .returns("ServiceTask_AutoApprove", BranchAnalysisOutcomeDto::getActivityId)
        .returns(15L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(10L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(response.getFollowingNodes().get("UserTask_ManualReview"))
        .returns("UserTask_ManualReview", BranchAnalysisOutcomeDto::getActivityId)
        .returns(9L, BranchAnalysisOutcomeDto::getActivityCount)
        .returns(4L, BranchAnalysisOutcomeDto::getActivitiesReached);
    assertThat(reader.excludedActivitiesByFlowNode)
        .containsOnly(
            Map.entry("ServiceTask_AutoApprove", Set.of("UserTask_ManualReview")),
            Map.entry("UserTask_ManualReview", Set.of("ServiceTask_AutoApprove")),
            Map.entry("EndEvent_Completed", Set.of()));
    assertThat(reader.reachedEndQueries)
        .containsOnly("ServiceTask_AutoApprove", "UserTask_ManualReview");
  }

  @Test
  void shouldReturnNoOutcomesWhenTheDefinitionIsNotFound() {
    // given
    when(definitionService.<ProcessDefinitionOptimizeDto>getDefinitionWithXmlAsService(
            eq(DefinitionType.PROCESS), eq(PROCESS_KEY), any(), any()))
        .thenReturn(Optional.empty());

    // when
    final BranchAnalysisResponseDto response = analyse("split", "end");

    // then
    assertThat(response.getFollowingNodes()).isEmpty();
    assertThat(reader.excludedActivitiesByFlowNode).isEmpty();
  }

  private void givenProcess(final BpmnModelInstance process) {
    givenProcessXml(Bpmn.convertToString(process));
  }

  private void givenProcessXml(final String bpmn20Xml) {
    final ProcessDefinitionOptimizeDto definition =
        ProcessDefinitionOptimizeDto.builder().key(PROCESS_KEY).bpmn20Xml(bpmn20Xml).build();
    when(definitionService.<ProcessDefinitionOptimizeDto>getDefinitionWithXmlAsService(
            eq(DefinitionType.PROCESS), eq(PROCESS_KEY), any(), any()))
        .thenReturn(Optional.of(definition));
  }

  private BranchAnalysisResponseDto analyse(final String gateway, final String end) {
    final BranchAnalysisRequestDto request = new BranchAnalysisRequestDto();
    request.setProcessDefinitionKey(PROCESS_KEY);
    request.setProcessDefinitionVersion("1");
    request.setGateway(gateway);
    request.setEnd(end);
    return reader.branchAnalysis(request, ZoneId.of("UTC"));
  }

  /** Records what the reader asks the database for, instead of querying one. */
  private static final class RecordingBranchAnalysisReader extends BranchAnalysisReader {

    private final Map<String, Set<String>> excludedActivitiesByFlowNode = new HashMap<>();
    private final Set<String> reachedEndQueries = new HashSet<>();
    private Map<String, Long> flowNodeCounts = Map.of();
    private Map<String, Long> reachedEndCounts = Map.of();

    private RecordingBranchAnalysisReader(final DefinitionService definitionService) {
      super(definitionService);
    }

    private void withFlowNodeCounts(final Map<String, Long> counts) {
      flowNodeCounts = counts;
    }

    private void withReachedEndCounts(final Map<String, Long> counts) {
      reachedEndCounts = counts;
    }

    @Override
    protected long calculateFlowNodeCount(
        final String flowNodeId,
        final BranchAnalysisRequestDto request,
        final Set<String> activitiesToExclude,
        final ZoneId timezone) {
      excludedActivitiesByFlowNode.put(flowNodeId, Set.copyOf(activitiesToExclude));
      if (!flowNodeCounts.containsKey(flowNodeId)) {
        throw new IllegalStateException("Unexpected flow node count query for " + flowNodeId);
      }
      return flowNodeCounts.get(flowNodeId);
    }

    @Override
    protected long calculateReachedEndEventFlowNodeCount(
        final String flowNodeId,
        final BranchAnalysisRequestDto request,
        final Set<String> activitiesToExclude,
        final ZoneId timezone) {
      reachedEndQueries.add(flowNodeId);
      if (!reachedEndCounts.containsKey(flowNodeId)) {
        throw new IllegalStateException("Unexpected reached end count query for " + flowNodeId);
      }
      return reachedEndCounts.get(flowNodeId);
    }
  }
}

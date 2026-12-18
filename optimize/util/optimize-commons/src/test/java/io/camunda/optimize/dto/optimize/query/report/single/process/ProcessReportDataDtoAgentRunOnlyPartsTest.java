/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.query.report.single.process;

import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.FREQUENCY;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.NoneGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import org.junit.jupiter.api.Test;

/**
 * Report saving and report evaluation both decide from this list whether a report uses parts that
 * only the seeded agent insights reports may use, so it has to name each part and nothing else.
 */
class ProcessReportDataDtoAgentRunOnlyPartsTest {

  @Test
  void shouldReturnNoPartsForAProcessInstanceReport() {
    // given
    final ProcessReportDataDto data = processInstanceReport();

    // when / then
    assertThat(data.getAgentRunOnlyParts()).isEmpty();
  }

  @Test
  void shouldReturnNoPartsWhenViewGroupByAndSplitAreMissing() {
    // given
    final ProcessReportDataDto data = new ProcessReportDataDto();
    data.setView(null);
    data.setGroupBy(null);
    data.setDistributedBy(null);

    // when / then
    assertThat(data.getAgentRunOnlyParts()).isEmpty();
  }

  @Test
  void shouldNameTheAgentRunView() {
    // given
    final ProcessReportDataDto data = processInstanceReport();
    data.setView(new ProcessViewDto(ProcessViewEntity.AGENT_RUN, FREQUENCY));

    // when / then
    assertThat(data.getAgentRunOnlyParts()).containsExactly("the agentRun view");
  }

  @Test
  void shouldNameTheAgentModelGroupBy() {
    // given
    final ProcessReportDataDto data = processInstanceReport();
    data.setGroupBy(new AgentModelGroupByDto());

    // when / then
    assertThat(data.getAgentRunOnlyParts()).containsExactly("the agentModel group-by");
  }

  @Test
  void shouldNameTheAgentModelSplit() {
    // given
    final ProcessReportDataDto data = processInstanceReport();
    data.setDistributedBy(new AgentModelDistributedByDto());

    // when / then
    assertThat(data.getAgentRunOnlyParts()).containsExactly("the agentModel split");
  }

  @Test
  void shouldNameEveryPartAReportUses() {
    // given
    final ProcessReportDataDto data = processInstanceReport();
    data.setView(new ProcessViewDto(ProcessViewEntity.AGENT_RUN, FREQUENCY));
    data.setGroupBy(new AgentModelGroupByDto());
    data.setDistributedBy(new AgentModelDistributedByDto());

    // when / then
    assertThat(data.getAgentRunOnlyParts())
        .containsExactly("the agentRun view", "the agentModel group-by", "the agentModel split");
  }

  private static ProcessReportDataDto processInstanceReport() {
    final ProcessReportDataDto data = new ProcessReportDataDto();
    data.setView(new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, FREQUENCY));
    data.setGroupBy(new NoneGroupByDto());
    return data;
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.groupby.process.date;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.query.report.single.configuration.DistributedByType;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

// Date grouping adds a range-wide split aggregation only for the splits that backfill their keys
// into every date bucket. Process reports must keep doing it for variables only.
class ProcessGroupByInstanceDateSiblingAggregationTest {

  @Test
  void shouldNeedAllSplitKeysOnlyForVariablesWhenGroupingProcessInstancesByDate() {
    // given
    final ProcessGroupByProcessInstanceEndDateInterpreterES processInstances =
        new ProcessGroupByProcessInstanceEndDateInterpreterES(null, null, null, null, null, null);

    // then
    assertThat(Arrays.stream(DistributedByType.values()))
        .filteredOn(processInstances::needsAllDistributedByKeys)
        .containsExactly(DistributedByType.VARIABLE);
  }

  @Test
  void shouldNeedAllSplitKeysOnlyForModelsWhenGroupingAgentRunsByDate() {
    // given
    final ProcessGroupByAgentRunEndDateInterpreterES agentRuns =
        new ProcessGroupByAgentRunEndDateInterpreterES(null, null, null, null, null, null);

    // then
    assertThat(Arrays.stream(DistributedByType.values()))
        .filteredOn(agentRuns::needsAllDistributedByKeys)
        .containsExactly(DistributedByType.AGENT_MODEL);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.interpreter.plan.process;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.service.db.os.report.filter.AgentRunQueryFilterEnhancerOS;
import io.camunda.optimize.service.db.os.util.DefinitionQueryUtilOS;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.reader.ProcessDefinitionReader;
import io.camunda.optimize.service.db.schema.index.AbstractInstanceIndex;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class AgentRunExecutionPlanInterpreterOSTest {

  // The agent run and process instance indices share these field names today, so the generated
  // query cannot tell them apart. Asserting on the overload keeps a future rename of an agent run
  // field from silently scoping on process instance fields.
  @Test
  void shouldScopeDefinitionOnAgentRunFieldsRatherThanProcessInstanceIndex() {
    // given
    final AgentRunExecutionPlanInterpreterOS underTest =
        new AgentRunExecutionPlanInterpreterOS(
            mock(ProcessDefinitionReader.class),
            null,
            mock(AgentRunQueryFilterEnhancerOS.class),
            null,
            null,
            mock(AgentDefinitionReader.class));
    final ReportDataDefinitionDto definition =
        new ReportDataDefinitionDto("invoice-process", List.of("tenant-a"));

    try (final MockedStatic<DefinitionQueryUtilOS> util =
        mockStatic(DefinitionQueryUtilOS.class, CALLS_REAL_METHODS)) {
      // when
      underTest.createDefinitionQuery(definition);

      // then
      util.verify(
          () ->
              DefinitionQueryUtilOS.createDefinitionQuery(
                  eq("invoice-process"),
                  anyList(),
                  eq(List.of("tenant-a")),
                  eq(AgentRunIndex.PROCESS_DEFINITION_KEY),
                  eq(AgentRunIndex.PROCESS_DEFINITION_VERSION),
                  eq(AgentRunIndex.TENANT_ID),
                  any()));
      util.verify(
          () ->
              DefinitionQueryUtilOS.createDefinitionQuery(
                  anyString(), anyList(), anyList(), any(AbstractInstanceIndex.class), any()),
          never());
    }
  }
}

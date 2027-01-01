/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.engine.service.zeebe;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.reader.ProcessDefinitionReader;
import io.camunda.optimize.service.db.writer.AgentRunEnrichmentWriter;
import io.camunda.optimize.service.db.writer.ProcessInstanceWriter;
import io.camunda.optimize.service.util.configuration.AgenticPhase2Configuration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ZeebeIncidentImportServiceAgentRunTest {

  private final AgentRunEnrichmentWriter enrichmentWriter = mock(AgentRunEnrichmentWriter.class);
  private ConfigurationService configurationService;
  private ZeebeIncidentImportService service;

  @BeforeEach
  void setUp() {
    configurationService = ConfigurationServiceBuilder.createDefaultConfiguration();
    service =
        new ZeebeIncidentImportService(
            configurationService,
            mock(ProcessInstanceWriter.class),
            1,
            mock(ProcessDefinitionReader.class),
            mock(DatabaseClient.class),
            enrichmentWriter);
  }

  @Test
  void shouldMarkTheRunsOfStoredProcessInstancesForEnrichmentAgain() {
    // given
    setPhase2Enabled(true);

    // when
    service.afterPersist(List.of(processInstance("500"), processInstance("501")));

    // then
    verify(enrichmentWriter).removeEnrichment(List.of("500", "501"));
  }

  @Test
  void shouldNotTouchAgentRunsWhenPhase2IsDisabled() {
    // given
    setPhase2Enabled(false);

    // when
    service.afterPersist(List.of(processInstance("500")));

    // then
    verify(enrichmentWriter, never()).removeEnrichment(any());
  }

  @Test
  void shouldNotFailTheIncidentImportWhenTheRunsCannotBeMarked() {
    // given
    setPhase2Enabled(true);
    doThrow(new IllegalStateException("down")).when(enrichmentWriter).removeEnrichment(any());

    // when / then
    assertThatNoException().isThrownBy(() -> service.afterPersist(List.of(processInstance("500"))));
  }

  private void setPhase2Enabled(final boolean enabled) {
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();
    phase2.setEnabled(enabled);
    configurationService.setAgenticPhase2Configuration(phase2);
  }

  private static ProcessInstanceDto processInstance(final String processInstanceId) {
    final ProcessInstanceDto processInstance = new ProcessInstanceDto();
    processInstance.setProcessInstanceId(processInstanceId);
    return processInstance;
  }
}

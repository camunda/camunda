/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
final class ProcessDeployerTest {

  private static final String BUILT_IN_MODEL = "bpmn/one_task.bpmn";

  private final CamundaClient client = mock(CamundaClient.class);
  private final DeployResourceCommandStep1 firstStep = mock(DeployResourceCommandStep1.class);
  private final DeployResourceCommandStep2 nextStep =
      mock(DeployResourceCommandStep2.class, RETURNS_DEEP_STUBS);
  private final LoadTesterProperties properties = new LoadTesterProperties();

  @BeforeEach
  void setUp() {
    when(client.newDeployResourceCommand()).thenReturn(firstStep);
    when(firstStep.addResourceFromClasspath(anyString())).thenReturn(nextStep);
    when(firstStep.addResourceFile(anyString())).thenReturn(nextStep);
    when(nextStep.send().join().getProcesses()).thenReturn(List.of());
  }

  @Test
  void shouldDeployModelFromClasspath() {
    // given
    properties.getStarter().setBpmnXmlPath(BUILT_IN_MODEL);

    // when
    deploy();

    // then
    verify(firstStep).addResourceFromClasspath(BUILT_IN_MODEL);
    verify(firstStep, never()).addResourceFile(anyString());
  }

  @Test
  void shouldDeployModelFromFileIfNotOnClasspath(@TempDir final Path folder) throws Exception {
    // given
    final var model = Files.writeString(folder.resolve("my-process.bpmn"), "<bpmn/>").toString();
    properties.getStarter().setBpmnXmlPath(model);

    // when
    deploy();

    // then
    verify(firstStep).addResourceFile(model);
    verify(firstStep, never()).addResourceFromClasspath(anyString());
  }

  @Test
  void shouldDeployExtraModelsFromClasspathAndFile(@TempDir final Path folder) throws Exception {
    // given
    final var extraModel = Files.writeString(folder.resolve("extra.bpmn"), "<bpmn/>").toString();
    properties.getStarter().setBpmnXmlPath(BUILT_IN_MODEL);
    properties.getStarter().setExtraBpmnModels(List.of(BUILT_IN_MODEL, extraModel));

    // when
    deploy();

    // then
    verify(firstStep).addResourceFromClasspath(BUILT_IN_MODEL);
    verify(nextStep).addResourceFromClasspath(BUILT_IN_MODEL);
    verify(nextStep).addResourceFile(extraModel);
  }

  private void deploy() {
    new ProcessDeployer(
            client, properties, mock(ConnectionMonitor.class), mock(StarterLivenessIndicator.class))
        .deployProcess();
  }
}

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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
final class ProcessDeployerTest {

  private final CamundaClient client = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
  private final LoadTesterProperties properties = new LoadTesterProperties();

  @Test
  void shouldDeployModelFromClasspath() {
    // given
    properties.getStarter().setBpmnXmlPath("bpmn/one_task.bpmn");
    returnNoProcesses(
        client.newDeployResourceCommand().addResourceFromClasspath("bpmn/one_task.bpmn"));

    // when
    deploy();

    // then
    verify(client.newDeployResourceCommand()).addResourceFromClasspath("bpmn/one_task.bpmn");
    verify(client.newDeployResourceCommand(), never()).addResourceFile(anyString());
  }

  @Test
  void shouldDeployModelFromFileIfNotOnClasspath(@TempDir final Path folder) throws Exception {
    // given
    final var model = Files.writeString(folder.resolve("my-process.bpmn"), "<bpmn/>").toString();
    properties.getStarter().setBpmnXmlPath(model);
    returnNoProcesses(client.newDeployResourceCommand().addResourceFile(model));

    // when
    deploy();

    // then
    verify(client.newDeployResourceCommand()).addResourceFile(model);
    verify(client.newDeployResourceCommand(), never()).addResourceFromClasspath(anyString());
  }

  @Test
  void shouldDeployExtraModelsFromClasspathAndFile(@TempDir final Path folder) throws Exception {
    // given
    final var extraModel = Files.writeString(folder.resolve("extra.bpmn"), "<bpmn/>").toString();
    properties.getStarter().setBpmnXmlPath("bpmn/one_task.bpmn");
    properties.getStarter().setExtraBpmnModels(List.of("bpmn/one_task.bpmn", extraModel));
    final var mainStep =
        client.newDeployResourceCommand().addResourceFromClasspath("bpmn/one_task.bpmn");
    returnNoProcesses(mainStep);

    // when
    deploy();

    // then
    verify(mainStep).addResourceFromClasspath("bpmn/one_task.bpmn");
    verify(mainStep).addResourceFile(extraModel);
  }

  /** Clears the invocations of the stubbing, so that the test verifies only its own calls. */
  private void returnNoProcesses(final DeployResourceCommandStep2 command) {
    when(command.send().join().getProcesses()).thenReturn(List.of());
    clearInvocations(client.newDeployResourceCommand(), command);
  }

  private void deploy() {
    new ProcessDeployer(
            client, properties, mock(ConnectionMonitor.class), mock(StarterLivenessIndicator.class))
        .deployProcess();
  }
}

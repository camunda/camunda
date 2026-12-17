/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.client.api.response.Process;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.StarterProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Waits for the cluster topology and deploys the benchmark process in a {@code @PostConstruct}
 * method. The context therefore finishes starting only after the deployment succeeded, and
 * components that start on {@code ApplicationReadyEvent} can rely on the process existing. The web
 * server and its health endpoints are not available until the deployment succeeded.
 */
@Component
@Profile("starter")
// The wait below can last forever, so the configuration has to be logged before it starts.
@DependsOn("starterConfigLogger")
public class ProcessDeployer {

  private static final Logger THROTTLED_LOGGER =
      new ThrottledLogger(LoggerFactory.getLogger(ProcessDeployer.class), Duration.ofSeconds(5));
  private static final Logger LOG = LoggerFactory.getLogger(ProcessDeployer.class);

  private final CamundaClient loaderClient;
  private final StarterProperties starterCfg;
  private final ConnectionMonitor connectionMonitor;
  private final StarterLivenessIndicator livenessIndicator;
  private long processDefinitionKey;

  public ProcessDeployer(
      final CamundaClient loaderClient,
      final LoadTesterProperties properties,
      final ConnectionMonitor connectionMonitor,
      final StarterLivenessIndicator livenessIndicator) {
    this.loaderClient = loaderClient;
    starterCfg = properties.getStarter();
    this.connectionMonitor = connectionMonitor;
    this.livenessIndicator = livenessIndicator;
  }

  @PostConstruct
  void deployProcess() {
    connectionMonitor.awaitAndPrintTopology();
    livenessIndicator.recordStarted();
    processDefinitionKey = deploy();
  }

  public long processDefinitionKey() {
    return processDefinitionKey;
  }

  private long deploy() {
    final var deployCmd = constructDeploymentCommand();

    while (true) {
      try {
        final var result = deployCmd.send().join();
        return result.getProcesses().stream()
            .filter(p -> p.getBpmnProcessId().equals(starterCfg.getProcessId()))
            .findFirst()
            .map(Process::getProcessDefinitionKey)
            .orElse(0L);
      } catch (final Exception e) {
        THROTTLED_LOGGER.warn("Failed to deploy process, retrying", e);
        try {
          Thread.sleep(200);
        } catch (final InterruptedException ex) {
          // ignore
        }
      }
    }
  }

  private DeployResourceCommandStep2 constructDeploymentCommand() {
    LOG.info(
        "Deploying main resource: {}, extra resources: {}",
        starterCfg.getBpmnXmlPath(),
        starterCfg.getExtraBpmnModels());
    final var deployCmd =
        addResource(loaderClient.newDeployResourceCommand(), starterCfg.getBpmnXmlPath());

    final var extraBpmnModels = starterCfg.getExtraBpmnModels();
    if (extraBpmnModels != null) {
      for (final var model : extraBpmnModels) {
        addResource(deployCmd, model);
      }
    }
    return deployCmd;
  }

  /**
   * Falls back to the file system, so that the generic image can deploy custom models from a
   * mounted folder. A custom image is then not necessary. The classpath comes first, so that the
   * built-in models do not change.
   */
  private static DeployResourceCommandStep2 addResource(
      final DeployResourceCommandStep1 command, final String path) {
    if (ProcessDeployer.class.getClassLoader().getResource(path) != null) {
      return command.addResourceFromClasspath(path);
    }
    return command.addResourceFile(path);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.suspender;

import io.camunda.client.CamundaClient;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deploys a new version of a small process every {@code deploy-probe-interval} and times until it
 * is usable on every partition, while the meter suspends and resumes its target.
 *
 * <p>Definition suspend and resume are distributed in the same queue as deployments, so a
 * deployment sent while a suspend or resume waits for every partition to acknowledge reaches the
 * other partitions only after it. The deploy command answers before the distribution, so the probe
 * keeps creating instances of the new version until each partition has started one: a partition the
 * deployment hasn't reached yet rejects the creation. Each measurement is tagged with the meter's
 * phase when the deployment was sent.
 */
final class DeploymentProbe implements AutoCloseable {

  static final String PROCESS_ID = "definitionSuspendDeployProbe";
  private static final String BPMN_PATH = "bpmn/definition_suspend_deploy_probe.bpmn";
  private static final Duration RETRY_PAUSE = Duration.ofMillis(50);

  private static final Logger LOG = LoggerFactory.getLogger(DeploymentProbe.class);
  private static final Logger THROTTLED_LOGGER = new ThrottledLogger(LOG, Duration.ofSeconds(5));

  private final MeterRegistry registry;
  private final CamundaClient client;
  private final Duration interval;
  private final Duration timeout;
  private final Supplier<String> phase;
  private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
  private final String model = readModel();
  private int partitionCount;
  private long deployments;

  DeploymentProbe(
      final MeterRegistry registry,
      final CamundaClient client,
      final Duration interval,
      final Duration timeout,
      final Supplier<String> phase) {
    this.registry = registry;
    this.client = client;
    this.interval = interval;
    this.timeout = timeout;
    this.phase = phase;
  }

  void start() {
    executor.scheduleWithFixedDelay(
        this::probe, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    LOG.info("Starting deployment probe: a new version of '{}' every {}", PROCESS_ID, interval);
  }

  /**
   * The probe model as a new version: the name differs per deployment and per starter run, since
   * deploying an unchanged resource returns the existing version, which is usable at once.
   */
  static String probeModel(final String model, final String name) {
    final String processStart = "<bpmn:process id=\"" + PROCESS_ID + "\"";
    return model.replace(processStart, processStart + " name=\"" + name + "\"");
  }

  private void probe() {
    try {
      if (partitionCount == 0) {
        partitionCount = client.newTopologyRequest().send().join().getPartitionsCount();
      }
      final String sentInPhase = phase.get();
      final long startNanos = System.nanoTime();
      final long key =
          client
              .newDeployResourceCommand()
              .addResourceStringUtf8(
                  probeModel(model, "p" + System.currentTimeMillis() + "-" + deployments++),
                  PROCESS_ID + ".bpmn")
              .send()
              .join()
              .getProcesses()
              .getFirst()
              .getProcessDefinitionKey();
      timer(
              "definition_suspender_deploy_probe_command_duration",
              "Latency of the deploy command",
              sentInPhase)
          .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
      awaitUsable(key, startNanos, sentInPhase);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (final Exception e) {
      counter("definition_suspender_deploy_probe_errors_total").increment();
      THROTTLED_LOGGER.warn("Deployment probe failed", e);
    }
  }

  private void awaitUsable(final long key, final long startNanos, final String sentInPhase)
      throws InterruptedException {
    final Set<Integer> usable = new HashSet<>();
    final long deadline = startNanos + timeout.toNanos();
    while (usable.size() < partitionCount) {
      if (System.nanoTime() > deadline) {
        counter("definition_suspender_deploy_probe_timeouts_total").increment();
        LOG.warn(
            "Probe deployment {} usable on {} of {} partitions after {}",
            key,
            usable.size(),
            partitionCount,
            timeout);
        return;
      }
      try {
        final long instanceKey =
            client
                .newCreateInstanceCommand()
                .processDefinitionKey(key)
                .send()
                .join()
                .getProcessInstanceKey();
        usable.add(Protocol.decodePartitionId(instanceKey));
      } catch (final Exception e) {
        // the deployment hasn't reached that partition yet
        counter("definition_suspender_deploy_probe_rejections_total").increment();
        TimeUnit.MILLISECONDS.sleep(RETRY_PAUSE.toMillis());
      }
    }
    timer(
            "definition_suspender_deploy_probe_usable_duration",
            "Time from sending the deployment until every partition started an instance of it",
            sentInPhase)
        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
  }

  private Timer timer(final String name, final String description, final String sentInPhase) {
    return Timer.builder(name)
        .description(description)
        .tag("phase", sentInPhase)
        .register(registry);
  }

  private Counter counter(final String name) {
    return Counter.builder(name).register(registry);
  }

  private static String readModel() {
    try (final InputStream in =
        DeploymentProbe.class.getClassLoader().getResourceAsStream(BPMN_PATH)) {
      if (in == null) {
        throw new IllegalStateException("No model at " + BPMN_PATH);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }
}

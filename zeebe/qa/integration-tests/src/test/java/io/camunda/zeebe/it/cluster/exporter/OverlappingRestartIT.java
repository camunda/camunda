/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.exporter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

@Timeout(2 * 60)
@ZeebeIntegration
@Execution(ExecutionMode.SAME_THREAD)
final class OverlappingRestartIT {
  @TestZeebe(autoStart = false)
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(1)
          .withPartitionsCount(1)
          .withReplicationFactor(1)
          .withBrokerConfig(
              broker ->
                  broker
                      .withExporter("alpha", c -> c.setClassName(BatchExporter.class.getName()))
                      .withExporter("beta", c -> c.setClassName(BatchExporter.class.getName())))
          .build();

  private final String processId = "process-" + UUID.randomUUID();
  @AutoClose private CamundaClient client;

  @BeforeEach
  void setUp() {
    BatchExporter.ALPHA_ORIGINAL.clear();
    BatchExporter.ALPHA_REPLAYED.clear();
    BatchExporter.BETA_REPLAYED.clear();
    BatchExporter.BETA_ORIGINAL.clear();
    BatchExporter.invalidReplay = null;
    BatchExporter.backwardReplay = null;
    BatchExporter.failedReopen = null;
    BatchExporter.retrying = false;
    BatchExporter.available = false;
    cluster.start().awaitCompleteTopology();
    client = cluster.newClientBuilder().build();
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId).startEvent().endEvent().done(), "process.bpmn")
        .send()
        .join();
    for (int i = 0; i < 3; i++) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }

    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                BatchExporter.ALPHA_ORIGINAL.size() >= 10
                    && BatchExporter.BETA_ORIGINAL.size() >= 10);
  }

  @Test
  void shouldNotSkipUnflushedRecordsWhenAnotherExporterRestarts() {
    // given
    final var expected = List.copyOf(BatchExporter.ALPHA_ORIGINAL).subList(1, 10);
    final var expectedBeta = List.copyOf(BatchExporter.BETA_ORIGINAL).subList(6, 10);

    // when
    restart("alpha");
    Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> BatchExporter.retrying);
    restart("beta");
    BatchExporter.available = true;

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                BatchExporter.ALPHA_REPLAYED.contains(expected.getLast())
                    && BatchExporter.BETA_REPLAYED.contains(expectedBeta.getLast()));
    assertThat(BatchExporter.ALPHA_REPLAYED).startsWith(expected.toArray(Long[]::new));
    assertThat(BatchExporter.BETA_REPLAYED).startsWith(expectedBeta.toArray(Long[]::new));
  }

  @Test
  void shouldRejectAnInvalidReplayPositionWhileAnotherExporterIsCatchingUp() {
    // given
    final var expected = List.copyOf(BatchExporter.ALPHA_ORIGINAL).subList(1, 10);
    restart("alpha");
    Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> BatchExporter.retrying);

    // when
    final var accepted = new CompletableFuture<Boolean>();
    BatchExporter.invalidReplay = accepted;
    restart("beta");

    // then
    assertThat(accepted).succeedsWithin(Duration.ofSeconds(30)).isEqualTo(false);
    BatchExporter.available = true;
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> BatchExporter.ALPHA_REPLAYED.contains(expected.getLast()));
    assertThat(BatchExporter.ALPHA_REPLAYED).startsWith(expected.toArray(Long[]::new));
  }

  @Test
  void shouldReplayTheEntireBatchAfterARejectedBackwardReplay() {
    // given - beta asks for a missing position and fails to export the next record
    final var accepted = new CompletableFuture<Boolean>();
    BatchExporter.backwardReplay = accepted;
    client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    assertThat(accepted).succeedsWithin(Duration.ofSeconds(30)).isEqualTo(false);
    final var buffered = List.copyOf(BatchExporter.BETA_ORIGINAL);

    // when
    restart("beta");

    // then - the replacement must get the unacknowledged batch before the retried record
    final var expected = buffered.subList(6, buffered.size());
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> BatchExporter.BETA_REPLAYED.stream().anyMatch(p -> p > buffered.getLast()));
    assertThat(BatchExporter.BETA_REPLAYED).startsWith(expected.toArray(Long[]::new));
  }

  @Test
  void shouldKeepDeliveringTheCurrentRecordWhenAReopenDoesNotRewindTheReader() throws Exception {
    // given - whichever exporter goes first fails to reopen until the other one restarts
    final var failed = new CompletableFuture<String>();
    BatchExporter.failedReopen = failed;
    client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    final var alphaFirst = "alpha".equals(failed.get(30, TimeUnit.SECONDS));
    final var expected =
        List.copyOf(alphaFirst ? BatchExporter.BETA_ORIGINAL : BatchExporter.ALPHA_ORIGINAL);
    final var replayed = alphaFirst ? BatchExporter.BETA_REPLAYED : BatchExporter.ALPHA_REPLAYED;

    // when - the first exporter reopens at the ninth record while the other is still catching up
    restart(alphaFirst ? "beta" : "alpha");

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> replayed.stream().anyMatch(p -> p > expected.getLast()));
    assertThat(replayed).startsWith(expected.toArray(Long[]::new));
  }

  @Test
  void shouldNotRedeliverBufferedRecordsToAnExporterThatDidNotRestart() {
    // given
    final var lastBuffered = BatchExporter.BETA_ORIGINAL.get(9);
    BatchExporter.available = true;

    // when
    restart("alpha");
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> BatchExporter.ALPHA_REPLAYED.contains(lastBuffered));

    // then
    assertThat(BatchExporter.BETA_ORIGINAL).doesNotHaveDuplicates();
  }

  private void restart(final String id) {
    cluster
        .brokers()
        .values()
        .iterator()
        .next()
        .bean(Broker.class)
        .getBrokerContext()
        .getPartitionManager()
        .restartExporter(id, Map.of("replacement", true))
        .join();
  }

  /** Alpha acknowledges only the first record, beta the first six. Neither flushes on close. */
  public static final class BatchExporter implements Exporter {
    static final List<Long> ALPHA_ORIGINAL = new CopyOnWriteArrayList<>();
    static final List<Long> ALPHA_REPLAYED = new CopyOnWriteArrayList<>();
    static final List<Long> BETA_ORIGINAL = new CopyOnWriteArrayList<>();
    static final List<Long> BETA_REPLAYED = new CopyOnWriteArrayList<>();
    static volatile CompletableFuture<Boolean> invalidReplay;
    static volatile CompletableFuture<Boolean> backwardReplay;
    static volatile CompletableFuture<String> failedReopen;
    static volatile boolean retrying;
    static volatile boolean available;
    private boolean alpha;
    private boolean replacement;
    private boolean reopening;
    private Controller controller;

    @Override
    public void configure(final Context context) {
      alpha = "alpha".equals(context.getConfiguration().getId());
      final var args = context.getConfiguration().getArguments();
      replacement = args != null && args.containsKey("replacement");
    }

    @Override
    public void open(final Controller controller) {
      this.controller = controller;
      if (failedReopen != null && replacement) {
        controller.requestReplay(-1);
        available = true;
      } else if (reopening) {
        if (!available) {
          failedReopen.complete(alpha ? "alpha" : "beta");
          throw new IllegalStateException("Reopen once the other exporter restarts");
        }
        controller.requestReplay(controller.getLastExportedRecordPosition());
      }
      if (!alpha && replacement && invalidReplay != null) {
        invalidReplay.complete(controller.requestReplay(Long.MAX_VALUE));
      }
    }

    @Override
    public void export(final Record<?> record) {
      final long position = record.getPosition();
      if (failedReopen != null && !failedReopen.isDone()) {
        controller.updateLastExportedRecordPosition(ALPHA_ORIGINAL.get(8));
        reopening = true;
        throw new ExporterException("Reopen", ExporterException.Compensation.REOPEN);
      }
      if (!replacement && !alpha && backwardReplay != null) {
        if (!backwardReplay.isDone()) {
          backwardReplay.complete(controller.requestReplay(0L));
        }
        throw new IllegalStateException("Retry until restarted");
      }
      if (!replacement) {
        if (alpha) {
          ALPHA_ORIGINAL.add(position);
          if (ALPHA_ORIGINAL.size() == 1) {
            controller.updateLastExportedRecordPosition(position);
          }
        } else {
          BETA_ORIGINAL.add(position);
          if (BETA_ORIGINAL.size() == 6) {
            controller.updateLastExportedRecordPosition(position);
          }
        }
        return;
      }
      if (alpha) {
        if (!available && position == ALPHA_ORIGINAL.get(2)) {
          retrying = true;
          throw new IllegalStateException("Temporary sink outage");
        }
        ALPHA_REPLAYED.add(position);
      } else {
        BETA_REPLAYED.add(position);
      }
      controller.updateLastExportedRecordPosition(position);
    }
  }
}

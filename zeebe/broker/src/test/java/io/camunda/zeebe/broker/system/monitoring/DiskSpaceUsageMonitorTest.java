/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

public class DiskSpaceUsageMonitorTest {

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  @TempDir private Path dataDirectory;

  @Test
  public void shouldThrowUncheckedIOExceptionIfFolderDoesNotExist() {
    // given
    final var dataCfg = new DataCfg();
    dataCfg.setDirectory("something-that-does-not-exist");

    // when + then
    assertThatThrownBy(() -> new DiskSpaceUsageMonitorActor(dataCfg, new SimpleMeterRegistry()))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessage("java.io.IOException: Folder 'something-that-does-not-exist' does not exist.");
  }

  @Test
  public void shouldProbeDiskHealthOnStart() {
    // given
    final var dataCfg = new DataCfg();
    dataCfg.setDirectory(dataDirectory.toString());
    final var meterRegistry = new SimpleMeterRegistry();
    final var monitor = new DiskSpaceUsageMonitorActor(dataCfg, meterRegistry);

    // when
    scheduler.submitActor(monitor);
    scheduler.workUntilDone();

    // then
    try {
      await()
          .untilAsserted(
              () ->
                  assertThat(
                          meterRegistry
                              .get(DiskHealthProbeMetricsDoc.FSYNC_LATENCY.getName())
                              .timer()
                              .count())
                      .isOne());
    } finally {
      monitor.closeAsync();
      scheduler.workUntilDone();
    }
  }
}

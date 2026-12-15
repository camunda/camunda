/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SystemPartitionHealthStepTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);

  private @TempDir Path dataDirectory;
  private final BrokerHealthCheckService healthCheckService = mock(BrokerHealthCheckService.class);
  private final MockBrokerStartupContext context = new MockBrokerStartupContext();
  private final SystemPartitionHealthStep sut = new SystemPartitionHealthStep();

  @BeforeEach
  void setUp() {
    context.setConcurrencyControl(new TestConcurrencyControl());
    when(healthCheckService.componentName()).thenReturn("Broker-0");
  }

  @Test
  void shouldAddTheSystemPartitionToTheBrokerHealth() {
    // given a system partition whose replica has no role yet
    final var systemPartition = createSystemPartition();
    context.setSystemPartition(systemPartition);

    // when
    final var startup = sut.startup(context);

    // then the broker waits for the replica to get a role
    assertThat(startup).succeedsWithin(TIME_OUT);
    verify(healthCheckService).registerSystemPartition(SystemPartition.PARTITION_ID);
    verify(healthCheckService)
        .registerMonitoredPartition(SystemPartition.PARTITION_ID.number(), systemPartition);
    verify(healthCheckService, never()).onSystemPartitionInstalled(any());
  }

  @Test
  void shouldRemoveTheSystemPartitionFromTheBrokerHealth() {
    // given
    final var systemPartition = createSystemPartition();
    context.setSystemPartition(systemPartition);
    assertThat(sut.startup(context)).succeedsWithin(TIME_OUT);

    // when
    final var shutdown = sut.shutdown(context);

    // then
    assertThat(shutdown).succeedsWithin(TIME_OUT);
    verify(healthCheckService).removeMonitoredPartition(systemPartition);
    verify(healthCheckService).unregisterSystemPartition(SystemPartition.PARTITION_ID);
  }

  @Test
  void shouldDoNothingWithoutSystemPartition() {
    // when
    final var startup = sut.startup(context);
    final var shutdown = sut.shutdown(context);

    // then
    assertThat(startup).succeedsWithin(TIME_OUT);
    assertThat(shutdown).succeedsWithin(TIME_OUT);
    verify(healthCheckService, never()).registerSystemPartition(any());
    verify(healthCheckService, never()).unregisterSystemPartition(any());
  }

  private SystemPartition createSystemPartition() {
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getData().setDirectory(dataDirectory.toString());
    brokerCfg.getCluster().setClusterSize(1);
    brokerCfg.getCluster().setNodeId(0);
    return SystemPartition.create(
        brokerCfg, new SimpleMeterRegistry(), healthCheckService, mock(TopologyManagerImpl.class));
  }
}

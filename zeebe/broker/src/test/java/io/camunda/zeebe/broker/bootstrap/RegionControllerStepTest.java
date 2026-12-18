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

import io.atomix.raft.partition.RaftPartition;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.regioncontroller.RegionController;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class RegionControllerStepTest {

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final MockBrokerStartupContext context = new MockBrokerStartupContext();
  private final RaftPartition raftPartition = mock(RaftPartition.class);
  private final RegionControllerStep sut = new RegionControllerStep();

  @BeforeEach
  void setUp() {
    context.setConcurrencyControl(new TestConcurrencyControl());
    context.setActorSchedulingService(scheduler.getActorScheduler());
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().getFailover().setEnabled(true);
    context.setBrokerConfiguration(brokerCfg);
  }

  @Test
  void shouldFollowTheRoleOfTheSystemPartitionAndTheClusterConfiguration() {
    // given
    givenSystemPartition();

    // when
    final var startup = sut.startup(context);
    scheduler.workUntilDone();

    // then
    assertThat(startup).isDone();
    verify(raftPartition).addRoleChangeListener(any(RegionController.class));
    verify(context.getClusterConfigurationService()).addUpdateListener(any(RegionController.class));
  }

  @Test
  void shouldStopFollowingTheRoleWhenItShutsDown() {
    // given
    givenSystemPartition();
    sut.startup(context);
    scheduler.workUntilDone();

    // when
    final var shutdown = sut.shutdown(context);
    scheduler.workUntilDone();

    // then
    assertThat(shutdown).isDone();
    verify(raftPartition).removeRoleChangeListener(any(RegionController.class));
    verify(context.getClusterConfigurationService())
        .removeUpdateListener(any(RegionController.class));
  }

  @Test
  void shouldDoNothingWhenDisabled() {
    // given
    givenSystemPartition();
    context.getBrokerConfiguration().getCluster().getFailover().setEnabled(false);

    // when
    final var startup = sut.startup(context);
    scheduler.workUntilDone();

    // then
    assertThat(startup).isDone();
    verify(raftPartition, never()).addRoleChangeListener(any());
  }

  private void givenSystemPartition() {
    final var systemPartition = mock(SystemPartition.class);
    when(systemPartition.raftPartition()).thenReturn(raftPartition);
    context.setSystemPartition(systemPartition);
  }
}

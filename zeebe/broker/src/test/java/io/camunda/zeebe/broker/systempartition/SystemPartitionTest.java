/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SystemPartitionTest {

  @Test
  void shouldRejectBrokerThatIsNotAMember(@TempDir final Path dataDirectory) {
    // given a node id outside of the cluster size
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getData().setDirectory(dataDirectory.toString());
    brokerCfg.getCluster().setClusterSize(3);
    brokerCfg.getCluster().setNodeId(3);

    // when - then
    assertThatCode(
            () ->
                SystemPartition.create(
                    brokerCfg,
                    new SimpleMeterRegistry(),
                    mock(BrokerHealthCheckService.class),
                    mock(TopologyManagerImpl.class)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("member of the system partition");
  }
}

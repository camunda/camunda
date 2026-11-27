/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.zeebe.broker.system.configuration.SystemPartitionCfg;
import java.time.Duration;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.util.unit.DataSize;

@SpringJUnitConfig({
  UnifiedConfiguration.class,
  BrokerBasedPropertiesOverride.class,
  UnifiedConfigurationHelper.class
})
@ActiveProfiles("broker")
class ClusterSystemPartitionTest {

  @Nested
  class WithDefaults {
    final BrokerBasedProperties brokerCfg;

    WithDefaults(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldBeDisabledWithDefaults() {
      assertThat(brokerCfg.getCluster().getSystemPartition())
          .returns(false, SystemPartitionCfg::isEnabled)
          .returns(DataSize.ofMegabytes(32), SystemPartitionCfg::getLogSegmentSize)
          .returns(Duration.ofMillis(2500), SystemPartitionCfg::getElectionTimeout)
          .returns(Duration.ofMillis(250), SystemPartitionCfg::getHeartbeatInterval)
          .returns(true, SystemPartitionCfg::isPriorityElectionEnabled);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.cluster.system-partition.enabled=true",
        "camunda.cluster.system-partition.log-segment-size=16MB",
        "camunda.cluster.system-partition.election-timeout=5s",
        "camunda.cluster.system-partition.heartbeat-interval=500ms",
        "camunda.cluster.system-partition.priority-election-enabled=false"
      })
  class WithUnifiedConfigSet {
    final BrokerBasedProperties brokerCfg;

    WithUnifiedConfigSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetSystemPartition() {
      assertThat(brokerCfg.getCluster().getSystemPartition())
          .returns(true, SystemPartitionCfg::isEnabled)
          .returns(DataSize.ofMegabytes(16), SystemPartitionCfg::getLogSegmentSize)
          .returns(Duration.ofSeconds(5), SystemPartitionCfg::getElectionTimeout)
          .returns(Duration.ofMillis(500), SystemPartitionCfg::getHeartbeatInterval)
          .returns(false, SystemPartitionCfg::isPriorityElectionEnabled);
    }
  }
}

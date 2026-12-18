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
import io.camunda.zeebe.broker.system.configuration.FailoverCfg;
import java.time.Duration;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig({
  UnifiedConfiguration.class,
  BrokerBasedPropertiesOverride.class,
  UnifiedConfigurationHelper.class
})
@ActiveProfiles("broker")
class ClusterFailoverTest {

  @Nested
  class WithDefaults {
    final BrokerBasedProperties brokerCfg;

    WithDefaults(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldUseTheDefaults() {
      assertThat(brokerCfg.getCluster().getFailover())
          .returns(false, FailoverCfg::isEnabled)
          .returns(true, FailoverCfg::isAutomaticFailoverEnabled)
          .returns(true, FailoverCfg::isAutomaticFailbackEnabled)
          .returns(Duration.ofMinutes(1), FailoverCfg::getDetectionWindow)
          .returns(Duration.ofMinutes(1), FailoverCfg::getRecoveryTimeWindow)
          .returns(Duration.ofMinutes(5), FailoverCfg::getCooldown);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.cluster.failover.enabled=true",
        "camunda.cluster.failover.automatic-failover-enabled=false",
        "camunda.cluster.failover.automatic-failback-enabled=true",
        "camunda.cluster.failover.detection-window=45s",
        "camunda.cluster.failover.recovery-time-window=0s",
        "camunda.cluster.failover.cooldown=1h"
      })
  class WithUnifiedConfigSet {
    final BrokerBasedProperties brokerCfg;

    WithUnifiedConfigSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetTheToggles() {
      // the toggles are independent of each other
      assertThat(brokerCfg.getCluster().getFailover())
          .returns(true, FailoverCfg::isEnabled)
          .returns(false, FailoverCfg::isAutomaticFailoverEnabled)
          .returns(true, FailoverCfg::isAutomaticFailbackEnabled);
    }

    @Test
    void shouldSetTheWindowsAndTheCooldown() {
      assertThat(brokerCfg.getCluster().getFailover())
          .returns(Duration.ofSeconds(45), FailoverCfg::getDetectionWindow)
          .returns(Duration.ZERO, FailoverCfg::getRecoveryTimeWindow)
          .returns(Duration.ofHours(1), FailoverCfg::getCooldown);
    }
  }
}

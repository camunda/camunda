/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SystemPartitionStepTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);

  private @TempDir Path dataDirectory;
  private final BrokerCfg brokerCfg = new BrokerCfg();
  private final MockBrokerStartupContext context = new MockBrokerStartupContext();
  private final SystemPartitionStep sut = new SystemPartitionStep();

  @BeforeEach
  void setUp() {
    brokerCfg.getData().setDirectory(dataDirectory.toString());
    context.setBrokerConfiguration(brokerCfg);
    context.setConcurrencyControl(new TestConcurrencyControl());
  }

  @Test
  void shouldNotStartSystemPartitionWhenDisabled() {
    // when
    final var startup = sut.startup(context);

    // then
    assertThat(startup).succeedsWithin(TIME_OUT);
    assertThat(context.getSystemPartition()).isNull();
    assertThat(context.getMetaStore()).isNull();
    assertThat(dataDirectory).isEmptyDirectory();
  }

  @Test
  void shouldShutDownWithoutSystemPartition() {
    // when
    final var shutdown = sut.shutdown(context);

    // then
    assertThat(shutdown).succeedsWithin(TIME_OUT);
  }
}

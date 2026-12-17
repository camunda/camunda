/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.spring.properties.MultiCamundaClientPropertiesResolver;
import io.camunda.zeebe.config.LoadTesterProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

/**
 * Describes the configuration bound from the real {@code application.yaml} with the {@code starter}
 * profile, as the starter sees it, without creating any bean that needs a broker.
 */
@SpringJUnitConfig
@ContextConfiguration(
    classes = StarterConfigLoggerApplicationYamlTest.class,
    initializers = ConfigDataApplicationContextInitializer.class)
@EnableConfigurationProperties(LoadTesterProperties.class)
@ActiveProfiles("starter")
@TestPropertySource(
    properties = {
      "camunda.client.auth.client-secret=" + StarterConfigLoggerApplicationYamlTest.SECRET,
      "camunda.client.auth.password=" + StarterConfigLoggerApplicationYamlTest.SECRET
    })
class StarterConfigLoggerApplicationYamlTest {

  static final String SECRET = "s3cr3t-sentinel";

  @Autowired private Environment environment;
  @Autowired private LoadTesterProperties properties;

  @Test
  void shouldDescribeTheDefaultsOfBothClientsWithoutTheirSecrets() {
    // given
    final var clients = MultiCamundaClientPropertiesResolver.resolve(environment);
    final var logger = new StarterConfigLogger(properties, clients);

    // when
    final var line = logger.describe();

    // then — the values that explained the REST investigation
    assertThat(line)
        .contains("threads=2", "maxInFlightRequests=3000", "availabilityCheckInterval=PT0.25S")
        .contains("main{preferRestOverGrpc=true", "query{preferRestOverGrpc=true")
        .contains("restAddress=http://localhost:8080", "grpcAddress=http://localhost:26500")
        .contains("maxHttpConnections=100", "executionThreads=0", "streamEnabled=true")
        .doesNotContain(SECRET);
  }

  @Test
  void shouldPinTheLoggerToInfoSoTheLineShowsAtTheDefaultLogLevel() {
    // given / when
    final var level =
        environment.getProperty("logging.level.io.camunda.zeebe.config.ConfigSummary");

    // then
    assertThat(level).isEqualTo("INFO");
  }
}

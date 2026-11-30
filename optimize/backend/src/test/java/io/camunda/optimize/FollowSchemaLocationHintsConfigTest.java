/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.service.util.BundledSchemaBpmnParser;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class FollowSchemaLocationHintsConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(FollowSchemaLocationHintsConfig.class);

  @AfterEach
  void resetSwitch() {
    System.clearProperty(BundledSchemaBpmnParser.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  void shouldNotFollowSchemaLocationHintsByDefault() {
    // when
    runner
        .withBean(ConfigurationService.class, ConfigurationService::createDefault)
        .run(context -> {});

    // then
    assertThat(System.getProperty(BundledSchemaBpmnParser.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY))
        .isNull();
  }

  @Test
  void shouldFollowSchemaLocationHintsWhenConfigured() {
    // when
    runner
        .withBean(ConfigurationService.class, ConfigurationService::createDefault)
        .withPropertyValues("camunda.security.bpmn.follow-schema-location-hints=true")
        .run(context -> {});

    // then
    assertThat(System.getProperty(BundledSchemaBpmnParser.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY))
        .isEqualTo("true");
  }

  @Test
  void shouldFollowSchemaLocationHintsWhenConfiguredWithLegacyKey() {
    // given
    final ConfigurationService configurationService = ConfigurationService.createDefault();
    configurationService.getConfiguredZeebe().setFollowSchemaLocationHints(true);

    // when
    runner.withBean(ConfigurationService.class, () -> configurationService).run(context -> {});

    // then
    assertThat(System.getProperty(BundledSchemaBpmnParser.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY))
        .isEqualTo("true");
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.beanoverrides;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

class BpmnParserPropertiesOverrideTest {

  @AfterEach
  void clearProperty() {
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Nested
  @SpringJUnitConfig({
    UnifiedConfiguration.class,
    UnifiedConfigurationHelper.class,
    BpmnParserPropertiesOverride.class
  })
  class WithDefaults {

    @Test
    void shouldNotFollowSchemaLocationHints() {
      // then
      assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isNull();
    }
  }

  @Nested
  @SpringJUnitConfig({
    UnifiedConfiguration.class,
    UnifiedConfigurationHelper.class,
    BpmnParserPropertiesOverride.class
  })
  @TestPropertySource(properties = "camunda.security.bpmn.follow-schema-location-hints=true")
  class WithFollowSchemaLocationHintsEnabled {

    @Test
    void shouldFollowSchemaLocationHints() {
      // then
      assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isEqualTo("true");
    }
  }

  @Nested
  @SpringJUnitConfig({
    UnifiedConfiguration.class,
    UnifiedConfigurationHelper.class,
    BpmnParserPropertiesOverride.class
  })
  @TestPropertySource(
      properties = "zeebe.broker.experimental.engine.bpmn.followSchemaLocationHints=true")
  class WithLegacyFollowSchemaLocationHintsEnabled {

    @Test
    void shouldFollowSchemaLocationHints() {
      // then
      assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isEqualTo("true");
    }
  }
}

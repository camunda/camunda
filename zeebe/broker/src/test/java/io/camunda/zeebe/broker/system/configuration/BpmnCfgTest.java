/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class BpmnCfgTest {

  public final Map<String, String> environment = new HashMap<>();

  @BeforeEach
  @AfterEach
  void clearProperty() {
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  void shouldNotFollowSchemaLocationHintsByDefault() {
    // when
    final BrokerCfg cfg = TestConfigReader.readConfig("empty", environment);

    // then
    assertThat(cfg.getExperimental().getEngine().getBpmn().isFollowSchemaLocationHints()).isFalse();
    assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isNull();
  }

  @Test
  void shouldFollowSchemaLocationHintsFromConfig() {
    // when
    final BrokerCfg cfg = TestConfigReader.readConfig("bpmn-cfg", environment);

    // then
    assertThat(cfg.getExperimental().getEngine().getBpmn().isFollowSchemaLocationHints()).isTrue();
    assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isEqualTo("true");
  }

  @Test
  void shouldFollowSchemaLocationHintsFromEnv() {
    // given
    environment.put("zeebe.broker.experimental.engine.bpmn.followSchemaLocationHints", "true");

    // when
    final BrokerCfg cfg = TestConfigReader.readConfig("empty", environment);

    // then
    assertThat(cfg.getExperimental().getEngine().getBpmn().isFollowSchemaLocationHints()).isTrue();
    assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isEqualTo("true");
  }

  @Test
  void shouldNotClearPropertyWhenDisabled() {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");

    // when
    final BrokerCfg cfg = TestConfigReader.readConfig("empty", environment);

    // then
    assertThat(cfg.getExperimental().getEngine().getBpmn().isFollowSchemaLocationHints()).isFalse();
    assertThat(System.getProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY)).isEqualTo("true");
  }
}

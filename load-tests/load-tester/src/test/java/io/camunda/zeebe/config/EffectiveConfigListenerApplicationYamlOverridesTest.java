/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig
@ContextConfiguration(
    classes = EffectiveConfigListenerApplicationYamlOverridesTest.class,
    initializers = ConfigDataApplicationContextInitializer.class)
@ActiveProfiles("starter")
@TestPropertySource(
    properties = {
      "load-tester.starter.extra-bpmn-models[0]=bpmn/custom.bpmn",
      "load-tester.starter.extra-bpmn-models[1]=bpmn/other.bpmn"
    })
class EffectiveConfigListenerApplicationYamlOverridesTest {

  @Autowired private ConfigurableEnvironment environment;

  @Test
  void shouldDescribeIndexedExtraBpmnModelsOverridingTheEmptyDefaultOfTheApplicationYaml() {
    // given
    final var deployed =
        Binder.get(environment).bind("load-tester.starter", StarterProperties.class).get();

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(deployed.getExtraBpmnModels())
        .containsExactly("bpmn/custom.bpmn", "bpmn/other.bpmn");
    assertThat(description.split(", "))
        .contains("load-tester.starter.extra-bpmn-models=bpmn/custom.bpmn,bpmn/other.bpmn");
  }
}

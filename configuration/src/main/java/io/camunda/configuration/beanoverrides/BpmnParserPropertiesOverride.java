/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.beanoverrides;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.zeebe.model.bpmn.Bpmn;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * Hands the BPMN parsing settings to the BPMN model, which is static and reads them as system
 * properties each time it parses. It only turns a setting on, so it never undoes the same setting
 * made through a system property or by another component in the same JVM.
 */
@Configuration
@DependsOn("unifiedConfigurationHelper")
public class BpmnParserPropertiesOverride {

  private final UnifiedConfiguration unifiedConfiguration;

  public BpmnParserPropertiesOverride(final UnifiedConfiguration unifiedConfiguration) {
    this.unifiedConfiguration = unifiedConfiguration;
  }

  @PostConstruct
  void applyFollowSchemaLocationHints() {
    final var bpmn = unifiedConfiguration.getCamunda().getSecurity().getBpmn();
    if (bpmn.isFollowSchemaLocationHints()) {
      System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    }
  }
}

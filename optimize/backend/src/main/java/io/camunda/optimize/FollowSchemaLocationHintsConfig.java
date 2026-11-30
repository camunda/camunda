/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize;

import io.camunda.optimize.service.util.BundledSchemaBpmnParser;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * Hands {@code camunda.security.bpmn.follow-schema-location-hints} to {@link
 * BundledSchemaBpmnParser}, which is static and reads it as a system property each time it parses.
 * It also accepts {@code zeebe.followSchemaLocationHints} from the Optimize configuration, which
 * 8.6 and 8.7 use. It only turns the setting on, so it never undoes the same setting made through a
 * system property or by another component in the same JVM.
 */
@Configuration
public class FollowSchemaLocationHintsConfig {

  private final boolean followSchemaLocationHints;

  public FollowSchemaLocationHintsConfig(
      @Value("${camunda.security.bpmn.follow-schema-location-hints:false}")
          final boolean followSchemaLocationHints,
      final ConfigurationService configurationService) {
    this.followSchemaLocationHints =
        followSchemaLocationHints
            || configurationService.getConfiguredZeebe().isFollowSchemaLocationHints();
  }

  @PostConstruct
  void apply() {
    if (followSchemaLocationHints) {
      System.setProperty(BundledSchemaBpmnParser.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    }
  }
}

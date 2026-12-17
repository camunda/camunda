/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.OptimizeProfile;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when a Self-Managed Optimize looks its users up in Management Identity, which is whenever
 * {@link CslAccessStoreCondition} does not match. Exactly one of the two holds on Self-Managed.
 */
public class ManagementIdentityUserLookupCondition implements Condition {

  @Override
  public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
    final var environment = context.getEnvironment();
    return ConfigurationService.getOptimizeProfile(environment) == OptimizeProfile.CCSM
        && !CslAccessStoreCondition.isActive(environment);
  }
}

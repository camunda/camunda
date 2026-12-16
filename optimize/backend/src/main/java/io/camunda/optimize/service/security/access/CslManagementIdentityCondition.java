/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.security.access.CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED;

import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.OptimizeProfile;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when Management Identity decides access: Self-Managed, with {@value
 * CslAccessStoreCondition#MANAGEMENT_IDENTITY_ENABLED} on. The switch defaults to {@code true}, so
 * an install that does not set it keeps Management Identity, and this is where that default is.
 *
 * <p>It is the other side of {@link CslAccessStoreCondition} in Self-Managed, which also needs CSL
 * enabled.
 */
public class CslManagementIdentityCondition implements Condition {

  @Override
  public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
    final var environment = context.getEnvironment();
    return ConfigurationService.getOptimizeProfile(environment) == OptimizeProfile.CCSM
        && isManagementIdentityEnabled(environment);
  }

  static boolean isManagementIdentityEnabled(final Environment environment) {
    return environment.getProperty(MANAGEMENT_IDENTITY_ENABLED, Boolean.class, true);
  }
}

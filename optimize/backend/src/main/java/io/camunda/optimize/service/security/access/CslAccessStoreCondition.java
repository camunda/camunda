/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when Optimize's own access store decides access: Self-Managed or SaaS, with CSL enabled
 * and {@value #MANAGEMENT_IDENTITY_ENABLED} switched off. In SaaS the switch keeps the org-role
 * checks in code instead of Management Identity, which SaaS never had.
 *
 * <p>The switch is internal and defaults to {@code true}, so existing installs keep their current
 * access decisions until the migration exists. It is removed once the store becomes the default.
 */
public class CslAccessStoreCondition implements Condition {

  public static final String MANAGEMENT_IDENTITY_ENABLED =
      "optimize.security.management-identity.enabled";
  static final String CSL_ENABLED = "optimize.security.csl.enabled";

  @Override
  public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
    return isAccessStoreEnabled(context.getEnvironment());
  }

  public static boolean isAccessStoreEnabled(final Environment environment) {
    return isCslEnabled(environment)
        && !CslManagementIdentityCondition.isManagementIdentityEnabled(environment);
  }

  private static boolean isCslEnabled(final Environment environment) {
    return environment.getProperty(CSL_ENABLED, Boolean.class, true);
  }

  /** Matches when CSL is enabled but the switch keeps the access store off. */
  public static final class Absent implements Condition {

    @Override
    public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
      final var environment = context.getEnvironment();
      return isCslEnabled(environment)
          && CslManagementIdentityCondition.isManagementIdentityEnabled(environment);
    }
  }
}

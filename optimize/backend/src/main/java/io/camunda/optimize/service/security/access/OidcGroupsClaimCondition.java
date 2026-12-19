/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches when the groups come from an OIDC groups claim, with the same rule as CSL's {@code
 * isGroupsClaimConfigured()}: the claim is set and not blank. The groups API and the filter that
 * answers for it when it is disabled both use this class, so they cannot drift apart.
 */
public class OidcGroupsClaimCondition implements Condition {

  static final String GROUPS_CLAIM = "camunda.security.authentication.oidc.groups-claim";

  @Override
  public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
    return isGroupsClaimConfigured(context.getEnvironment());
  }

  private static boolean isGroupsClaimConfigured(final Environment environment) {
    return Binder.get(environment)
        .bind(GROUPS_CLAIM, String.class)
        .map(claim -> !claim.isBlank())
        .orElse(false);
  }

  /** Matches when no groups claim is configured, so the groups live in Optimize's store. */
  public static final class Absent implements Condition {

    @Override
    public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
      return !isGroupsClaimConfigured(context.getEnvironment());
    }
  }
}

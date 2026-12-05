/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mock.env.MockEnvironment;

class CslManagementIdentityConditionTest {

  @Test
  void shouldKeepManagementIdentityWhenTheSwitchIsNotSet() {
    // when / then
    assertThat(matches(new CslManagementIdentityCondition(), environment("ccsm"))).isTrue();
  }

  @Test
  void shouldMatchWhenTheSwitchIsOn() {
    // when / then
    assertThat(
            matches(
                new CslManagementIdentityCondition(),
                environment("ccsm")
                    .withProperty(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED, "true")))
        .isTrue();
  }

  @Test
  void shouldNotMatchWhenTheSwitchIsOff() {
    // when / then
    assertThat(
            matches(
                new CslManagementIdentityCondition(),
                environment("ccsm")
                    .withProperty(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED, "false")))
        .isFalse();
  }

  @Test
  void shouldNeverMatchInSaas() {
    // when / then
    assertThat(matches(new CslManagementIdentityCondition(), environment("cloud"))).isFalse();
  }

  @Test
  void shouldBeTheOtherSideOfTheStoreInSelfManaged() {
    for (final String switchValue : new String[] {null, "true", "false"}) {
      // given
      final var environment = environment("ccsm");
      if (switchValue != null) {
        environment.setProperty(CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED, switchValue);
      }

      // when / then exactly one of them decides access
      assertThat(matches(new CslManagementIdentityCondition(), environment))
          .isNotEqualTo(matches(new CslAccessStoreCondition(), environment));
    }
  }

  private static MockEnvironment environment(final String profile) {
    final var environment = new MockEnvironment();
    environment.setActiveProfiles(profile);
    return environment;
  }

  private static boolean matches(final Condition condition, final MockEnvironment environment) {
    final ConditionContext context = mock(ConditionContext.class);
    when(context.getEnvironment()).thenReturn(environment);
    return condition.matches(context, mock(AnnotatedTypeMetadata.class));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.optimize.service.security.CCSMTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Management Identity decides access only while its switch is on. */
class OptimizeCcsmComponentAccessPolicySwitchTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(OptimizeCcsmComponentAccessPolicy.class)
          .withBean(CCSMTokenService.class, () -> mock(CCSMTokenService.class));

  @Test
  void shouldDecideWithManagementIdentityByDefault() {
    runner.run(context -> assertThat(context).hasSingleBean(OptimizeComponentAccessPolicy.class));
  }

  @Test
  void shouldStepAsideWhenManagementIdentityIsOff() {
    runner
        .withPropertyValues("optimize.security.management-identity.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(OptimizeComponentAccessPolicy.class));
  }
}

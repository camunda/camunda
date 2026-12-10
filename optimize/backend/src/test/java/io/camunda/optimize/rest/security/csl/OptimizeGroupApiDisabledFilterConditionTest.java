/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OptimizeGroupApiDisabledFilterConditionTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(OptimizeGroupApiDisabledFilter.class)
          .withPropertyValues(
              "spring.profiles.active=ccsm", "optimize.security.management-identity.enabled=false");

  @Test
  void shouldBlockTheGroupsApiWhenGroupsComeFromAClaim() {
    runner
        .withPropertyValues("camunda.security.authentication.oidc.groups-claim=groups")
        .run(context -> assertThat(context).hasBean("optimizeGroupApiDisabledFilter"));
  }

  @Test
  void shouldNotBlockTheGroupsApiWithoutAGroupsClaim() {
    runner.run(context -> assertThat(context).doesNotHaveBean("optimizeGroupApiDisabledFilter"));
  }

  @Test
  void shouldNotBlockTheGroupsApiWithABlankGroupsClaim() {
    runner
        .withPropertyValues("camunda.security.authentication.oidc.groups-claim= ")
        .run(context -> assertThat(context).doesNotHaveBean("optimizeGroupApiDisabledFilter"));
  }

  @Test
  void shouldNotBlockTheGroupsApiWhenManagementIdentityDecidesAccess() {
    new ApplicationContextRunner()
        .withUserConfiguration(OptimizeGroupApiDisabledFilter.class)
        .withPropertyValues(
            "spring.profiles.active=ccsm",
            "camunda.security.authentication.oidc.groups-claim=groups")
        .run(context -> assertThat(context).doesNotHaveBean("optimizeGroupApiDisabledFilter"));
  }
}

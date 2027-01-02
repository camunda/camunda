/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.util.List;
import java.util.Map;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

/** What the tests of the effective configuration have in common. */
final class ConfigTestSupport {

  static final String SECRET = "s3cr3t-sentinel";
  static final String MASKED = "****";

  private ConfigTestSupport() {}

  /** The entries of the line that the listener describes. */
  static List<String> entriesOf(final String description) {
    return List.of(description.split(", "));
  }

  static List<String> entriesStartingWith(final String description, final String prefix) {
    return entriesOf(description).stream().filter(entry -> entry.startsWith(prefix)).toList();
  }

  static MockEnvironment withProfile(final MockEnvironment environment, final String profile) {
    environment.setActiveProfiles(profile);
    return environment;
  }

  static MockEnvironment withVariables(
      final MockEnvironment environment, final Map<String, Object> variables) {
    environment
        .getPropertySources()
        .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", variables));
    return environment;
  }
}

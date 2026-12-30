/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test data that drift recipes refer to by name, as in {@code {userTask.key}}. Each seed runs as
 * the admin, once per test run (or once per case for {@code fresh.}), and returns the fields
 * placeholders can use. Each area keeps its seeds in its own {@code *Seeds} class, merged here.
 */
public final class Seeds {

  public static final Map<String, Seed> ALL =
      merge(
          IdentitySeeds.seeds(),
          ResourceSeeds.seeds(),
          TenantSeeds.seeds(),
          ProcessSeeds.seeds(),
          ExecutionSeeds.seeds(),
          BatchAgentCaseSeeds.seeds());

  private Seeds() {}

  /** Fails on a duplicate name, so two areas can't silently shadow each other's seed. */
  @SafeVarargs
  private static Map<String, Seed> merge(final Map<String, Seed>... areas) {
    final Map<String, Seed> seeds = new LinkedHashMap<>();
    for (final var area : areas) {
      area.forEach(
          (name, seed) -> {
            if (seeds.putIfAbsent(name, seed) != null) {
              throw new IllegalStateException("two seeds are named '" + name + "'");
            }
          });
    }
    return Collections.unmodifiableMap(seeds);
  }
}

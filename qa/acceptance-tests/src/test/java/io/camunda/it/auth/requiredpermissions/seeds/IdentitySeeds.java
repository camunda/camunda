/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import java.util.Map;

/** Seeds for the identity recipes. */
final class IdentitySeeds {

  private IdentitySeeds() {}

  static Map<String, Seed> seeds() {
    return Map.of("admin", ctx -> Map.of("username", ctx.adminUsername()));
  }
}

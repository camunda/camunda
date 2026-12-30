/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import io.camunda.client.CamundaClient;
import java.util.function.Supplier;

/** What a seed or recipe can use while it prepares a call: the admin client and the seed cache. */
public interface DriftContext {
  CamundaClient admin();

  String adminUsername();

  /** Runs {@code creator} once per name and test run, then returns the cached value. */
  <T> T seed(String name, Supplier<T> creator);
}

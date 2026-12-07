/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration.engine;

import io.camunda.zeebe.broker.system.configuration.ConfigurationEntry;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Whether Hub manages the identity data of the physical tenant. Not part of the unified
 * configuration override: the broker fills it from the Hub config of the physical tenant, {@code
 * camunda.hub.*} with its physical tenant overrides.
 */
@NullMarked
public class HubCfg implements ConfigurationEntry {

  private boolean managed = false;
  private @Nullable String target;

  public boolean isManaged() {
    return managed;
  }

  public void setManaged(final boolean managed) {
    this.managed = managed;
  }

  /** The name of the physical tenant in the feed of Hub; the physical tenant ID if not set. */
  public @Nullable String getTarget() {
    return target;
  }

  public void setTarget(final @Nullable String target) {
    this.target = target;
  }

  @Override
  public String toString() {
    return "HubCfg{managed=" + managed + ", target=" + target + '}';
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import io.camunda.configuration.hub.HubFanout;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

/** Central hub configuration. */
@NullMarked
public class Hub {

  /**
   * The base URL of Hub, for example {@code https://hub.camunda.io}. Required as soon as one
   * physical tenant is hub-managed. Cluster-wide: it must not be set per physical tenant.
   */
  private @Nullable String baseUrl;

  /** How the fan-out client polls the feed of Hub. Cluster-wide: not set per physical tenant. */
  @NestedConfigurationProperty private HubFanout fanout = new HubFanout();

  /**
   * Whether Hub manages the identity data of the physical tenant. Set at the root, it applies to
   * every physical tenant that does not set its own value. A feature flag for development: nothing
   * about it is stored, so it may change on any restart.
   */
  private boolean managed = false;

  /**
   * The name of the physical tenant in the feed of Hub. If not set, the physical tenant ID. Every
   * hub-managed physical tenant needs its own target.
   */
  private @Nullable String target;

  public @Nullable String getBaseUrl() {
    return baseUrl;
  }

  public void setBaseUrl(final @Nullable String baseUrl) {
    this.baseUrl = baseUrl;
  }

  public HubFanout getFanout() {
    return fanout;
  }

  public void setFanout(final HubFanout fanout) {
    this.fanout = fanout;
  }

  public boolean isManaged() {
    return managed;
  }

  public void setManaged(final boolean managed) {
    this.managed = managed;
  }

  public @Nullable String getTarget() {
    return target;
  }

  public void setTarget(final @Nullable String target) {
    this.target = target;
  }

  /** The target of the given physical tenant: the configured one, or else its ID. */
  public String targetOf(final String physicalTenantId) {
    return target == null || target.isBlank() ? physicalTenantId : target;
  }

  @Override
  public String toString() {
    return "Hub{baseUrl="
        + baseUrl
        + ", fanout="
        + fanout
        + ", managed="
        + managed
        + ", target="
        + target
        + '}';
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Tells code that runs in every mode whether Optimize's own access store decides access (CSL on,
 * Management Identity off), so it can switch behavior without repeating the condition.
 */
@Component
public class AccessStoreMode {

  private final boolean enabled;

  public AccessStoreMode(final ObjectProvider<StoreTenantResolver> storeTenantResolver) {
    // the resolver only exists under CslAccessStoreCondition
    enabled = storeTenantResolver.getIfAvailable() != null;
  }

  public boolean isEnabled() {
    return enabled;
  }
}

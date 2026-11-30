/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.security;

import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode;
import java.util.Set;

/** Configuration for how BPMN models are parsed. */
public class Bpmn {

  private static final String PREFIX = "camunda.security.bpmn";

  private static final Set<String> LEGACY_FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTIES =
      Set.of("zeebe.broker.experimental.engine.bpmn.followSchemaLocationHints");

  /**
   * Whether parsing a BPMN model follows the {@code xsi:schemaLocation} hints in it. By default,
   * models are validated only against the bundled schemas. Enable this to parse models the way
   * earlier versions did, for example to recover models that only parsed because a hinted schema
   * defaulted an attribute. Enabling it lets a model make the parser fetch the schemas its hints
   * point at, including remote ones. To limit the protocols used, set the {@code
   * javax.xml.accessExternalSchema} system property to a value that still allows the bundled
   * schemas, for example {@code file}. Disable it again once the affected models are redeployed.
   */
  private boolean followSchemaLocationHints = false;

  public boolean isFollowSchemaLocationHints() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".follow-schema-location-hints",
        followSchemaLocationHints,
        Boolean.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTIES);
  }

  public void setFollowSchemaLocationHints(final boolean followSchemaLocationHints) {
    this.followSchemaLocationHints = followSchemaLocationHints;
  }
}

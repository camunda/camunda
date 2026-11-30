/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration.engine;

import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ConfigurationEntry;
import io.camunda.zeebe.model.bpmn.Bpmn;

/** Configuration for how BPMN models are parsed. */
public final class BpmnCfg implements ConfigurationEntry {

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

  /**
   * Hands the setting to the BPMN model, which is static and reads it as a system property each
   * time it parses. The broker initializes its configuration before it starts, so the property is
   * set before any partition replays or processes a deployment. It only turns the setting on, so it
   * never undoes the same setting made through a system property or by another component in the
   * same JVM.
   */
  @Override
  public void init(final BrokerCfg globalConfig, final String brokerBase) {
    if (followSchemaLocationHints) {
      System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    }
  }

  public boolean isFollowSchemaLocationHints() {
    return followSchemaLocationHints;
  }

  public void setFollowSchemaLocationHints(final boolean followSchemaLocationHints) {
    this.followSchemaLocationHints = followSchemaLocationHints;
  }

  @Override
  public String toString() {
    return "BpmnCfg{" + "followSchemaLocationHints=" + followSchemaLocationHints + '}';
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.security;

import org.springframework.boot.context.properties.NestedConfigurationProperty;

/**
 * The {@code camunda.security} section of the unified configuration. Only holds the settings that
 * are part of the unified configuration; the other {@code camunda.security} settings are still
 * bound by {@code CamundaSecurityProperties}.
 */
public class CamundaSecurity {

  /** BPMN parsing configuration. */
  @NestedConfigurationProperty private Bpmn bpmn = new Bpmn();

  public Bpmn getBpmn() {
    return bpmn;
  }

  public void setBpmn(final Bpmn bpmn) {
    this.bpmn = bpmn == null ? new Bpmn() : bpmn;
  }
}

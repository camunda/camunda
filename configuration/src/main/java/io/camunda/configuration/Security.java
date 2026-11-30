/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import io.camunda.configuration.security.Bpmn;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

public class Security {

  /** TLS configuration. */
  @NestedConfigurationProperty private Tls transportLayerSecurity = new Tls();

  /** BPMN parsing configuration. */
  @NestedConfigurationProperty private Bpmn bpmn = new Bpmn();

  public Bpmn getBpmn() {
    return bpmn;
  }

  public void setBpmn(final Bpmn bpmn) {
    this.bpmn = bpmn == null ? new Bpmn() : bpmn;
  }

  public Tls getTransportLayerSecurity() {
    return transportLayerSecurity;
  }

  public void setTransportLayerSecurity(final Tls transportLayerSecurity) {
    this.transportLayerSecurity = transportLayerSecurity;
  }
}

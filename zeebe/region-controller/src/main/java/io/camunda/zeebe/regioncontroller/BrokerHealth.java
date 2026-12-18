/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

/** The state of an expected broker in the SWIM view of the detector. */
public enum BrokerHealth {
  /** In the member list and reachable. */
  ALIVE,
  /** In the member list and active, but not reachable: SWIM suspects it and has not decided. */
  SUSPECT,
  /** Gone from the member list, which is how SWIM shows a member it declared dead. */
  DEAD
}

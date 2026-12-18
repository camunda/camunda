/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.cluster;

/** Local lifecycle, independent of partition health and storage readiness. */
public enum PhysicalTenantLifecycleState {
  STARTING,
  /** Local startup or restart has finished, independently of current command readiness. */
  RUNNING,
  RESTARTING,
  RESTART_FAILED,
  FAILED,
  REMOVED
}

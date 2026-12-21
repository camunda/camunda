/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration.partitioning;

/** What a zone is for in a cluster that spans regions. */
public enum ZoneRole {
  /** A zone that holds data partitions. */
  DATA,
  /**
   * A zone that holds no data, so it has no replicas, but whose brokers vote in the system
   * partition. It breaks the tie between data zones when one of them is lost. A cluster has at most
   * one.
   */
  CONTROL
}

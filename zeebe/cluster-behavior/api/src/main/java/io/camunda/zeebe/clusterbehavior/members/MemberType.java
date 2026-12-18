/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.members;

/** What a member of the cluster says it is. See {@link ClusterMembers} for how each type counts. */
public enum MemberType {

  /** A broker. */
  BROKER,

  /**
   * Any member that is not a broker: a standalone gateway, or any other process that joins the
   * cluster without being a broker. Each of them runs the gateway code, so each counts as a
   * gateway.
   */
  GATEWAY,

  /**
   * A member whose type this binary doesn't know. Either it doesn't give its type, because it runs
   * a version older than 8.11; or it gives a type that a newer version added; or it gives a value
   * that this binary can't read.
   */
  UNKNOWN
}

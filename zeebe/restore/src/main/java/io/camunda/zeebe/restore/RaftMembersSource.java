/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

/**
 * The Raft members must agree with the topology that the brokers start from. Else a member with
 * data can stay inactive, and the partition can lose its leader.
 */
public enum RaftMembersSource {
  /** Use it when the topology keeps the members of the backed up cluster. */
  BACKED_UP_LOG,
  /** Use it when the restore places the partitions again. */
  TARGET_TOPOLOGY
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import io.atomix.cluster.MemberId;

/**
 * What the leader knows of the replication to one member: how far the member has caught up and when
 * it last answered. It belongs to one incarnation of the member, and a new incarnation starts again
 * with no match and no answer.
 *
 * @param memberId the id of the member
 * @param incarnation the incarnation of the member that the leader replicates to
 * @param matchIndex the highest index that the member is known to have; 0 if none
 * @param lastResponseTime the time of the last answer of the member to an append, in milliseconds
 *     since the epoch; 0 if it did not answer. It does not move while the member does not answer.
 */
public record MemberReplicationState(
    MemberId memberId, long incarnation, long matchIndex, long lastResponseTime) {}

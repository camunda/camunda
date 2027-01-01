/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import io.atomix.cluster.MemberId;
import org.jspecify.annotations.NullMarked;

/**
 * What the leader knows of the replication to one member: how far the member has caught up and when
 * it last answered. It belongs to one incarnation of the member, and a new incarnation starts again
 * with no match and no answer. A change of the member's type or a new leadership also restarts the
 * values, until the member answers again.
 *
 * @param memberId the id of the member
 * @param incarnation the incarnation of the member that the leader replicates to
 * @param matchIndex the highest index that the member is known to have; 0 if none
 * @param lastResponseTime the time, in milliseconds since the epoch, at which the leader recorded
 *     the last answer of the member, after it handled it; 0 if it did not answer. Any answer
 *     counts, errors included. A listener told of a commit while an answer is handled still reads
 *     the time of the answer before, which can be up to one heartbeat old. It does not move while
 *     the member does not answer.
 */
@NullMarked
public record MemberReplicationState(
    MemberId memberId, long incarnation, long matchIndex, long lastResponseTime) {}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import java.util.Collection;
import java.util.List;

/**
 * A snapshot of a Raft configuration, for a reader that is not on the Raft thread. It does not
 * change after it was made.
 *
 * @param index the index of the configuration entry; 0 for the initial configuration
 * @param term the term that is stored with the configuration. It is the term of the entry on the
 *     member that appended it, and the term of the leadership that sent the configuration on a
 *     member that received it, so two members can differ.
 * @param committed whether the configuration is committed in the view of this member. A forced
 *     configuration is committed at once.
 * @param forced whether the configuration skipped the joint phase, without a quorum
 * @param members the members of the configuration, each with its type and incarnation. During a
 *     joint phase these are the new members.
 * @param oldMembers the members of the previous configuration while a joint change is in progress,
 *     else empty
 * @param fenced the members that the configuration keeps out for good
 * @param membershipVersion the version of the membership; Raft stores it and does not interpret it
 */
public record RaftConfigurationView(
    long index,
    long term,
    boolean committed,
    boolean forced,
    Collection<RaftMember> members,
    Collection<RaftMember> oldMembers,
    Collection<FencedMember> fenced,
    long membershipVersion) {

  public RaftConfigurationView {
    members = List.copyOf(members);
    oldMembers = List.copyOf(oldMembers);
    fenced = List.copyOf(fenced);
  }

  /** Returns true while a joint change is in progress: there are old and new members. */
  public boolean joint() {
    return !oldMembers.isEmpty();
  }
}

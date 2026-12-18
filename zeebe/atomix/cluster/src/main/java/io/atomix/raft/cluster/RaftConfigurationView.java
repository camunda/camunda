/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A snapshot of a Raft configuration, for a reader that is not on the Raft thread. It does not
 * change after it was made.
 *
 * @param index the index of the configuration entry; 0 for the initial configuration
 * @param term the term of the configuration entry, or zero for the initial configuration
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
    members = copyMembers(members);
    oldMembers = copyMembers(oldMembers);
    fenced = List.copyOf(fenced);
  }

  // A RaftMember is mutable. Neither the original member nor a listener's copy can be allowed
  // to change the snapshot that other listeners read or the keys used for equality.
  private static List<RaftMember> copyMembers(final Collection<RaftMember> source) {
    return source.stream()
        .<RaftMember>map(
            member ->
                new DefaultRaftMember(
                    member.memberId(),
                    member.getType(),
                    member.getLastUpdated(),
                    member.incarnation()))
        .toList();
  }

  @Override
  public Collection<RaftMember> members() {
    return copyMembers(members);
  }

  @Override
  public Collection<RaftMember> oldMembers() {
    return copyMembers(oldMembers);
  }

  // RaftMember is equal by id only, so a replacement or a demotion would not make views differ.
  @Override
  public boolean equals(final Object other) {
    return other instanceof final RaftConfigurationView that
        && index == that.index
        && term == that.term
        && committed == that.committed
        && forced == that.forced
        && membershipVersion == that.membershipVersion
        && keys(members).equals(keys(that.members))
        && keys(oldMembers).equals(keys(that.oldMembers))
        && fenced.equals(that.fenced);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        index, term, committed, forced, membershipVersion, keys(members), keys(oldMembers), fenced);
  }

  private static Set<MemberKey> keys(final Collection<RaftMember> members) {
    return members.stream()
        .map(member -> new MemberKey(member.memberId(), member.getType(), member.incarnation()))
        .collect(Collectors.toSet());
  }

  /** Returns true while a joint change is in progress: there are old and new members. */
  public boolean joint() {
    return !oldMembers.isEmpty();
  }

  private record MemberKey(MemberId id, RaftMember.Type type, long incarnation) {}
}

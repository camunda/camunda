/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.protocol;

import io.atomix.raft.RaftError;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The configuration of the leader, as it reads it: the data of {@link RaftConfigurationView}. The
 * collections are {@link ArrayList}s and the members are {@link DefaultRaftMember}s, as they are
 * what Kryo can read; it cannot set the final fields of a record.
 */
public final class ReadConfigurationResponse extends AbstractRaftResponse {
  private final long index;
  private final long term;
  private final boolean committed;
  private final boolean forced;
  private final ArrayList<DefaultRaftMember> members;
  private final ArrayList<DefaultRaftMember> oldMembers;
  private final ArrayList<FencedMember> fenced;
  private final long membershipVersion;

  private ReadConfigurationResponse(
      final Status status, final RaftError error, final RaftConfigurationView view) {
    super(status, error);
    index = view == null ? 0 : view.index();
    term = view == null ? 0 : view.term();
    committed = view != null && view.committed();
    forced = view != null && view.forced();
    members = view == null ? null : toWire(view.members());
    oldMembers = view == null ? null : toWire(view.oldMembers());
    fenced = view == null ? null : new ArrayList<>(view.fenced());
    membershipVersion = view == null ? 0 : view.membershipVersion();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Returns the configuration of the leader, or null if the response is an error. */
  public RaftConfigurationView configuration() {
    if (members == null) {
      return null;
    }
    return new RaftConfigurationView(
        index,
        term,
        committed,
        forced,
        fromWire(members),
        fromWire(oldMembers),
        fenced,
        membershipVersion);
  }

  private static ArrayList<DefaultRaftMember> toWire(
      final List<RaftConfigurationView.Member> view) {
    final var wire = new ArrayList<DefaultRaftMember>(view.size());
    for (final var member : view) {
      wire.add(
          new DefaultRaftMember(member.id(), member.type(), Instant.EPOCH, member.incarnation()));
    }
    return wire;
  }

  private static List<RaftConfigurationView.Member> fromWire(final List<DefaultRaftMember> wire) {
    return wire.stream()
        .map(
            member ->
                new RaftConfigurationView.Member(
                    member.memberId(), member.getType(), member.incarnation()))
        .toList();
  }

  public static final class Builder
      extends AbstractRaftResponse.Builder<Builder, ReadConfigurationResponse> {
    private RaftConfigurationView configuration;

    private Builder() {}

    public Builder withConfiguration(final RaftConfigurationView configuration) {
      this.configuration = configuration;
      return this;
    }

    @Override
    public ReadConfigurationResponse build() {
      validate();
      return new ReadConfigurationResponse(status, error, configuration);
    }

    @Override
    protected void validate() {
      super.validate();
      if (status == Status.OK && configuration == null) {
        throw new IllegalStateException("configuration cannot be null for an OK response");
      }
    }
  }
}

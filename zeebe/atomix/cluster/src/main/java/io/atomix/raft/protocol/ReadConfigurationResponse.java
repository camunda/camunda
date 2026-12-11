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
import io.atomix.raft.cluster.RaftMember;
import java.util.ArrayList;

/**
 * The configuration of the leader, as it reads it: the data of {@link RaftConfigurationView}. The
 * collections are {@link ArrayList}s, as they are what Kryo can read.
 */
public final class ReadConfigurationResponse extends AbstractRaftResponse {
  private final long index;
  private final long term;
  private final boolean committed;
  private final boolean forced;
  private final ArrayList<RaftMember> members;
  private final ArrayList<RaftMember> oldMembers;
  private final ArrayList<FencedMember> fenced;
  private final long membershipVersion;

  private ReadConfigurationResponse(
      final Status status, final RaftError error, final RaftConfigurationView view) {
    super(status, error);
    index = view == null ? 0 : view.index();
    term = view == null ? 0 : view.term();
    committed = view != null && view.committed();
    forced = view != null && view.forced();
    members = view == null ? null : new ArrayList<>(view.members());
    oldMembers = view == null ? null : new ArrayList<>(view.oldMembers());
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
        index, term, committed, forced, members, oldMembers, fenced, membershipVersion);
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

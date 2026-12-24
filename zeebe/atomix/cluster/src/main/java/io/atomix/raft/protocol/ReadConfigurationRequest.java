/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.protocol;

import static java.util.Objects.requireNonNull;

import io.atomix.cluster.MemberId;
import java.util.Objects;

/**
 * Asks a member for the configuration of the leader. A member that is not the leader forwards the
 * request to the leader that it knows, or answers {@code NO_LEADER} when it knows none. Any member
 * can be asked, also a passive one. A sender whose incarnation is on the committed fence list is
 * rejected as {@code FENCED}: for a member that left or was replaced, this tells it that its
 * removal has committed.
 */
public final class ReadConfigurationRequest extends AbstractRaftRequest {
  private final MemberId from;

  private ReadConfigurationRequest(final MemberId from) {
    this.from = requireNonNull(from);
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Returns the member that sent the request. */
  @Override
  public MemberId from() {
    return from;
  }

  @Override
  public int hashCode() {
    return Objects.hashCode(from);
  }

  @Override
  public boolean equals(final Object o) {
    return o instanceof final ReadConfigurationRequest that && from.equals(that.from);
  }

  @Override
  public String toString() {
    return "ReadConfigurationRequest{from=" + from + '}';
  }

  public static final class Builder
      extends AbstractRaftRequest.Builder<Builder, ReadConfigurationRequest> {
    private MemberId from;

    private Builder() {}

    public Builder withFrom(final MemberId from) {
      this.from = from;
      return this;
    }

    @Override
    public ReadConfigurationRequest build() {
      validate();
      return new ReadConfigurationRequest(from);
    }

    @Override
    protected void validate() {
      requireNonNull(from, "from cannot be null");
    }
  }
}

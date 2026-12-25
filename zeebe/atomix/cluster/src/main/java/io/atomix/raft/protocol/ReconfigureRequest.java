/*
 * Copyright 2016-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */
package io.atomix.raft.protocol;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Request a change of members. Members can change type, be removed or added. */
public class ReconfigureRequest extends AbstractRaftRequest {

  private final long index;
  private final long term;
  private final Collection<RaftMember> members;

  // The sender for this request
  private final String from;

  // Absent (null and 0) from requests built by members that predate them, which read as no fenced
  // members and membership version 0, as in a version 4 configuration.
  private final Collection<FencedMember> fenced;
  private final long membershipVersion;

  public ReconfigureRequest(
      final Collection<RaftMember> members, final long index, final long term, final String from) {
    this(members, index, term, from, Collections.emptyList(), 0L);
  }

  public ReconfigureRequest(
      final Collection<RaftMember> members,
      final long index,
      final long term,
      final String from,
      final Collection<FencedMember> fenced,
      final long membershipVersion) {
    // Kryo knows ArrayList, not the collections of List.of
    this.fenced = fenced == null ? null : new ArrayList<>(fenced);
    this.membershipVersion = membershipVersion;
    this.members = members;
    this.index = index;
    this.term = term;
    this.from = from;
  }

  /**
   * Returns a new reconfigure request builder.
   *
   * @return A new reconfigure request builder.
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Returns the request members.
   *
   * @return The request members.
   */
  public Collection<RaftMember> members() {
    return members;
  }

  /**
   * Returns the configuration index.
   *
   * @return The configuration index.
   */
  public long index() {
    return index;
  }

  /**
   * Returns the configuration term.
   *
   * @return The configuration term.
   */
  public long term() {
    return term;
  }

  /**
   * Returns the members that the requested configuration fences.
   *
   * @return The fenced members, empty if the sender did not send any.
   */
  public Collection<FencedMember> fenced() {
    return fenced == null ? List.of() : fenced;
  }

  /**
   * Returns the membership version of the requested configuration.
   *
   * @return The membership version, 0 if the sender did not send one.
   */
  public long membershipVersion() {
    return membershipVersion;
  }

  @Override
  public int hashCode() {
    return Objects.hash(getClass(), index, members, fenced(), membershipVersion);
  }

  @Override
  public boolean equals(final Object object) {
    if (object instanceof final ReconfigureRequest request) {
      return request.index == index
          && request.term == term
          && request.members.equals(members)
          && request.membershipVersion == membershipVersion
          && Objects.equals(request.fenced(), fenced());
    }
    return false;
  }

  @Override
  public String toString() {
    return toStringHelper(this)
        .add("index", index)
        .add("term", term)
        .add("members", members)
        .add("fenced", fenced())
        .add("membershipVersion", membershipVersion)
        .toString();
  }

  @Override
  public MemberId from() {
    return MemberId.from(from);
  }

  /** Reconfigure request builder. */
  public static class Builder extends AbstractRaftRequest.Builder<Builder, ReconfigureRequest> {

    private Set<RaftMember> members;
    private long index = -1;
    private long term = -1;

    private String from;
    private Collection<FencedMember> fenced = Collections.emptyList();
    private long membershipVersion;

    /**
     * Sets the members that the requested configuration fences.
     *
     * @param fenced The fenced members.
     * @return The request builder.
     */
    public Builder withFenced(final Collection<FencedMember> fenced) {
      // Kryo knows ArrayList, not the collections of List.of
      this.fenced = new ArrayList<>(checkNotNull(fenced, "fenced cannot be null"));
      return this;
    }

    /**
     * Sets the membership version of the requested configuration.
     *
     * @param membershipVersion The membership version.
     * @return The request builder.
     */
    public Builder withMembershipVersion(final long membershipVersion) {
      this.membershipVersion = membershipVersion;
      return this;
    }

    /**
     * Sets the request members.
     *
     * @param members The request members.
     * @return The request builder.
     * @throws NullPointerException if {@code members} is null
     */
    public Builder withMembers(final Collection<RaftMember> members) {
      checkNotNull(members, "members cannot be null");
      this.members = new HashSet<>(members);
      return this;
    }

    /**
     * Updates a single member.
     *
     * @param member The member to update.
     * @return The request builder.
     * @throws NullPointerException if {@code members} is null
     */
    public Builder withMember(final RaftMember member) {
      checkNotNull(member, "member cannot be null");
      members.remove(member);
      members.add(member);
      return this;
    }

    /**
     * Sets the request index.
     *
     * @param index The request index.
     * @return The request builder.
     */
    public Builder withIndex(final long index) {
      checkArgument(index >= 0, "index must be positive");
      this.index = index;
      return this;
    }

    /**
     * Sets the request term.
     *
     * @param term The request term.
     * @return The request builder.
     */
    public Builder withTerm(final long term) {
      checkArgument(term >= 0, "term must be positive");
      this.term = term;
      return this;
    }

    /**
     * Sets the sender for this request.
     *
     * @param from Member id of the sender
     * @return The request builder.
     */
    public Builder from(final String from) {
      this.from = from;
      return this;
    }

    @Override
    public ReconfigureRequest build() {
      validate();
      return new ReconfigureRequest(members, index, term, from, fenced, membershipVersion);
    }

    @Override
    protected void validate() {
      super.validate();
      checkNotNull(members, "members cannot be null");
      checkArgument(index >= 0, "index must be positive");
      checkArgument(term >= 0, "term must be positive");
      checkNotNull(from, "from cannot be null");
    }
  }
}

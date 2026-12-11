/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import static com.google.common.base.Preconditions.checkNotNull;

import io.atomix.cluster.MemberId;
import java.util.Objects;

/**
 * A member that a configuration keeps out of the partition for good: the member with this id and
 * this incarnation. Another incarnation of the same member id is not fenced. Raft only stores and
 * replicates the fence list; the rules that use it come with the system partition.
 *
 * <p>This is a class and not a record, as Kryo cannot set the final fields of a record when it
 * reads a request.
 */
public final class FencedMember {

  private final MemberId memberId;
  private final long incarnation;

  public FencedMember(final MemberId memberId, final long incarnation) {
    this.memberId = checkNotNull(memberId, "memberId cannot be null");
    this.incarnation = incarnation;
  }

  public MemberId memberId() {
    return memberId;
  }

  public long incarnation() {
    return incarnation;
  }

  @Override
  public boolean equals(final Object o) {
    return o instanceof final FencedMember that
        && incarnation == that.incarnation
        && memberId.equals(that.memberId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(memberId, incarnation);
  }

  @Override
  public String toString() {
    return "FencedMember{memberId=" + memberId + ", incarnation=" + incarnation + '}';
  }
}

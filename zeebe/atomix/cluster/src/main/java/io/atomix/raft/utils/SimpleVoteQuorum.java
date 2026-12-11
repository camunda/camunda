/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.utils;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SimpleVoteQuorum implements VoteQuorum {

  private static final Logger LOG = LoggerFactory.getLogger(SimpleVoteQuorum.class);
  private Consumer<Boolean> callback;
  private boolean complete;
  // the members that did not answer yet, with the incarnation that the quorum is for
  private final Map<MemberId, Long> members;
  private int succeeded;
  private int failed;
  private final int quorum;
  private final Map<MemberId, VoteErrorStatus> failedStatuses;

  /**
   * @param callback will be called with the result of the vote, either true or false.
   * @param members All members participating, including the local member.
   */
  public SimpleVoteQuorum(final Consumer<Boolean> callback, final Collection<MemberId> members) {
    this(
        callback,
        members.stream().collect(Collectors.toMap(Function.identity(), id -> 0L, (a, b) -> a)));
  }

  private SimpleVoteQuorum(final Consumer<Boolean> callback, final Map<MemberId, Long> members) {
    this.callback = callback;
    this.members = new HashMap<>(members);
    failedStatuses = new HashMap<>();
    quorum = members.size() / 2 + 1;
  }

  /**
   * @param members All members participating, including the local member. A vote counts for the
   *     member only if it is a vote of the incarnation that the member has here.
   */
  public static SimpleVoteQuorum ofMembers(
      final Consumer<Boolean> callback, final Collection<RaftMember> members) {
    return new SimpleVoteQuorum(
        callback,
        members.stream()
            .collect(
                Collectors.toMap(
                    RaftMember::memberId, RaftMember::incarnation, (first, second) -> first)));
  }

  @Override
  public void succeed(final MemberId member) {
    if (members.remove(member) != null) {
      succeeded++;
      checkComplete();
    }
  }

  @Override
  public void succeed(final MemberId member, final long incarnation) {
    final var expected = members.get(member);
    if (expected != null && expected != incarnation) {
      // the member of this quorum is another life of the member than the one that voted, and that
      // one does not have what the voter of this quorum had
      fail(member, VoteErrorStatus.REJECTED);
      return;
    }
    succeed(member);
  }

  @Override
  public void fail(final MemberId member, final VoteErrorStatus status) {
    if (members.remove(member) != null) {
      failed++;
      failedStatuses.put(member, status);
      checkComplete();
    }
  }

  /**
   * Cancels the quorum. Once this method has been called, the quorum will be marked complete and
   * the handler will never be called.
   */
  @Override
  public void cancel() {
    callback = null;
    complete = true;
  }

  private void checkComplete() {
    if (!complete && callback != null) {
      if (succeeded >= quorum) {
        complete = true;
        callback.accept(true);
      } else if (failed >= quorum) {
        complete = true;
        final int memberCount = succeeded + failed + members.size();
        LOG.warn(
            "Quorum failed with {}/{} failed members: {}", failed, memberCount, failedStatuses);
        callback.accept(false);
      }
    }
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.RaftServer.Role;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

/**
 * Regression test for https://github.com/camunda/camunda/issues/69499: a leader whose committed
 * entries read back as zeros must not keep leading as if the lagging follower was caught up.
 */
public class RaftLeaderMissingCommittedEntryTest {

  @Rule public RaftRule raftRule = RaftRule.withBootstrappedNodes(3);

  @Test
  public void shouldStepAsideWhenACommittedEntryIsMissingFromTheLeadersLog() throws Exception {
    // given - a follower that misses committed entries, which then read back as zeros on the leader
    raftRule.appendEntries(3);
    final var leader = raftRule.getLeader().orElseThrow();
    final var laggingFollower = raftRule.getFollower().orElseThrow();
    raftRule.partition(laggingFollower);

    Path segment;
    long zeroFrom;
    do {
      segment = activeSegment(leader);
      zeroFrom = endOfData(segment);
      raftRule.appendEntry();
    } while (endOfData(segment) == zeroFrom); // the entry went to a new segment
    final var commitIndex = raftRule.appendEntries(2);
    zeroUntilEndOfFile(segment, zeroFrom);

    // when - the leader has to read the zeroed entries for the follower
    raftRule.reconnect(laggingFollower);

    // then - the leader gives up, and the follower gets the entries from the new leader
    Awaitility.await("leader with the corrupted log becomes inactive")
        .until(leader::getRole, role -> role == Role.INACTIVE);
    Awaitility.await("another member leads and replicates the entries to the follower")
        .untilAsserted(
            () -> {
              assertThat(raftRule.getLeader()).isPresent().get().isNotSameAs(leader);
              assertThat(laggingFollower.getContext().getCommitIndex())
                  .isGreaterThanOrEqualTo(commitIndex);
            });
  }

  @Test
  public void shouldLetAnotherMemberLeadWhenAnUncommittedEntryIsMissingFromTheLeadersLog()
      throws Exception {
    // given - a fresh segment, so that the entries appended next stay in it
    raftRule.appendEntries(3);
    final var leader = raftRule.getLeader().orElseThrow();
    final var segmentBefore = activeSegment(leader);
    while (activeSegment(leader).equals(segmentBefore)) {
      raftRule.appendEntry();
    }
    final var segment = activeSegment(leader);

    // entries that no follower gets, and that read back as zeros on the leader
    final var followers =
        raftRule.getServers().stream().filter(server -> server != leader).toList();
    followers.forEach(raftRule::partition);
    final long zeroFrom = endOfData(segment);
    final long lastIndex = leader.getContext().getLog().getLastIndex() + 2;
    raftRule.appendEntryAsync();
    raftRule.appendEntryAsync();
    Awaitility.await("leader writes the uncommitted entries")
        .until(() -> leader.getContext().getLog().getLastIndex() == lastIndex);
    assertThat(activeSegment(leader)).isEqualTo(segment);
    zeroUntilEndOfFile(segment, zeroFrom);

    // when - the followers come back, and the leader has to read the zeroed entries for them,
    // either for its heartbeat or once it is elected again with its longer log
    followers.forEach(raftRule::reconnect);

    // then - the leader does not keep leading without progress
    Awaitility.await("another member leads")
        .untilAsserted(
            () -> assertThat(raftRule.getLeader()).isPresent().get().isNotSameAs(leader));
    assertThat(raftRule.appendEntry()).isPositive();
  }

  @Test
  public void shouldStepAsideWhenElectedWithACommittedEntryMissingFromItsLog() throws Exception {
    // given - committed entries that read back as zeros on a follower, in its last segment, which
    // a seek to the end of its log walks
    raftRule.appendEntries(3);
    final var leader = raftRule.getLeader().orElseThrow();
    final var follower = raftRule.getFollower().orElseThrow();

    Path segment;
    long zeroFrom;
    do {
      segment = activeSegment(follower);
      zeroFrom = endOfData(segment);
      awaitWritten(follower, raftRule.appendEntry());
    } while (endOfData(segment) == zeroFrom); // the entry went to a new segment
    awaitWritten(follower, raftRule.appendEntries(2));
    assertThat(activeSegment(follower)).isEqualTo(segment);
    zeroUntilEndOfFile(segment, zeroFrom);

    // when - the follower is elected, and opens the replication to the others at the end of its log
    leader
        .handOffLeadershipTo(follower.cluster().getLocalMember().memberId())
        .get(30, TimeUnit.SECONDS);

    // then - it fails instead of leading without a heartbeat, and another member leads
    Awaitility.await("elected member with the corrupted log becomes inactive")
        .until(follower::getRole, role -> role == Role.INACTIVE);
    Awaitility.await("another member leads")
        .untilAsserted(
            () -> assertThat(raftRule.getLeader()).isPresent().get().isNotSameAs(follower));
    assertThat(raftRule.appendEntry()).isPositive();
  }

  private static void awaitWritten(final RaftServer server, final long index) {
    Awaitility.await("member writes the entry at index " + index)
        .until(() -> server.getContext().getLog().getLastIndex() >= index);
  }

  private static Path activeSegment(final RaftServer server) {
    final var log = server.getContext().getLog();
    return log.getTailSegments(log.getLastIndex()).segmentPaths().stream()
        .reduce((first, second) -> second)
        .orElseThrow();
  }

  private static long endOfData(final Path segment) throws IOException {
    final byte[] bytes = Files.readAllBytes(segment);
    int end = bytes.length;
    while (end > 0 && bytes[end - 1] == 0) {
      end--;
    }
    return end;
  }

  /** Writes through the file, so the journal that has the segment mapped sees the zeros. */
  private static void zeroUntilEndOfFile(final Path segment, final long from) throws IOException {
    try (final var channel = FileChannel.open(segment, StandardOpenOption.WRITE)) {
      final var zeros = ByteBuffer.allocate(Math.toIntExact(channel.size() - from));
      while (zeros.hasRemaining()) {
        channel.write(zeros, from + zeros.position());
      }
    }
  }
}

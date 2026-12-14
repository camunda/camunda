/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.impl.RaftContext;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

public class RaftSnapshotReservationCompactionTest {

  @Rule public final RaftRule raftRule = RaftRule.withBootstrappedNodes(1);

  @Test
  public void shouldCompactWhenSupersededSnapshotReservationIsReleased() throws Exception {
    // given - a reserved snapshot keeps the log from being compacted past it after a newer one
    raftRule.appendEntries(428);
    raftRule.takeCompactingSnapshot(200);
    final var reservation = raftRule.getSnapshotFromLeader().reserve().join();
    final var leader = raftRule.getLeader().orElseThrow();
    final var context = leader.getContext();
    raftRule.takeSnapshot(leader, 400, 1);
    Awaitility.await("until the newer snapshot is the current one")
        .until(context::getCurrentSnapshotIndex, index -> index == 400);
    awaitCompactionFromLatestSnapshot(context);
    final long firstIndexWhileReserved = context.getLog().getFirstIndex();

    // when - the last reservation is released without another snapshot being taken
    reservation.release().join();

    // then
    Awaitility.await("until the log is compacted up to the newer snapshot")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(context.getLog().getFirstIndex())
                    .isGreaterThan(firstIndexWhileReserved));
  }

  /**
   * Taking a snapshot queues a compaction on the Raft thread, which runs one task later; waiting
   * for two tasks ensures it cannot be what compacts the log after the reservation is released.
   */
  private static void awaitCompactionFromLatestSnapshot(final RaftContext context) {
    for (int i = 0; i < 2; i++) {
      final var barrier = new CompletableFuture<Void>();
      context.getThreadContext().execute(() -> barrier.complete(null));
      barrier.join();
    }
  }
}

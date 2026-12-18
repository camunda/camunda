/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftFirstConfigurationEntryAfterForceTest {
  private static final MemberId M0 = MemberId.from("0");
  private static final MemberId M1 = MemberId.from("1");
  private static final MemberId M2 = MemberId.from("2");

  @TempDir private Path directory;
  private ControllableRaftContexts raft;

  @BeforeEach
  void setUp() throws Exception {
    raft = new ControllableRaftContexts(3, cfg -> cfg.setSystemPartition(true));
    raft.setup(directory, new Random(1));
  }

  @AfterEach
  void tearDown() throws IOException {
    raft.shutdown();
  }

  @Test
  void shouldNotAcceptAReconfigurationBeforeTheLeaderLeftTheForcedConfiguration() {
    // given leader 0 with the first configuration entry committed
    for (int i = 0; i < 20; i++) {
      stepAll(List.of(M0, M1, M2));
    }
    assertThat(context(M0).getRaftRole()).isInstanceOf(LeaderRole.class);
    assertThat(context(M0).getCluster().getConfiguration().index()).isPositive();

    // and a forced configuration of 0 and 1 without 2, after which 0 is elected again
    final var term = context(M0).getTerm();
    final var remaining =
        context(M0).getCluster().getConfiguration().newMembers().stream()
            .filter(m -> !m.memberId().equals(M2))
            .collect(Collectors.toCollection(HashSet::new));
    final var forceIndex = context(M0).getCluster().getConfiguration().index() + 1;
    for (final var member : List.of(M0, M1)) {
      context(member)
          .getRaftRole()
          .onForceConfigure(
              ForceConfigureRequest.builder()
                  .withTerm(term)
                  .withIndex(forceIndex)
                  .withTime(Instant.now().toEpochMilli())
                  .withNewMembers(remaining)
                  .from(M0)
                  .build());
      raft.runUntilDone(member);
    }
    assertThat(context(M0).getCluster().getConfiguration().force()).isTrue();
    raft.getServerProtocol(M2).dropAllMessages();
    raft.tickElectionTimeout(M0);
    raft.runUntilDone(M0);
    for (int i = 0; i < 20 && !(context(M0).getRaftRole() instanceof LeaderRole); i++) {
      raft.getServerProtocol(M2).dropAllMessages();
      stepAll(List.of(M0, M1));
      raft.tickElectionTimeout(M0);
      raft.runUntilDone(M0);
    }
    assertThat(context(M0).getRaftRole()).isInstanceOf(LeaderRole.class);
    final var leader = (LeaderRole) context(M0).getRaftRole();

    // when the leader runs one task at a time until its first non-forced configuration commits,
    // and a reconfiguration request is handled right then
    CompletableFuture<ReconfigureResponse> response = null;
    for (int i = 0; i < 200 && response == null; i++) {
      raft.getServerProtocol(M2).dropAllMessages();
      raft.getServerProtocol(M1).receiveAll();
      raft.runUntilDone(M1);
      raft.getServerProtocol(M0).receiveAll();
      while (response == null && !raft.getDeterministicScheduler(M0).isIdle()) {
        raft.runNextTask(M0);
        final var configuration = context(M0).getCluster().getConfiguration();
        if (!configuration.force()
            && configuration.index() > forceIndex
            && context(M0).getCommitIndex() >= configuration.index()
            && configuring(leader) == 0) {
          final var members = new ArrayList<RaftMember>(configuration.newMembers());
          members.add(new DefaultRaftMember(M2, RaftMember.Type.PASSIVE, Instant.now()));
          response =
              leader.onReconfigure(
                  ReconfigureRequest.builder()
                      .withIndex(configuration.index())
                      .withTerm(configuration.term())
                      .withMembers(members)
                      .from(M0.id())
                      .build());
        }
      }
      if (response == null) {
        raft.tickHeartbeatTimeout(M0);
      }
    }
    assertThat(response).isNotNull();
    final var jointIndex = context(M0).getLog().getLastIndex();
    // the tasks already queued on the leader run, no message is delivered
    raft.runUntilDone(M0);

    // then either the request was rejected as retriable, or, if it was accepted, nothing is
    // appended on top of its joint configuration until that commits, and the request completes
    if (response.isDone()) {
      assertThat(response.join().status()).isEqualTo(RaftResponse.Status.ERROR);
      return;
    }
    assertThat(context(M0).getCommitIndex()).isLessThan(jointIndex);
    assertThat(configurationEntriesAfter(context(M0), jointIndex))
        .describedAs(
            "configuration entries appended while the joint one at %d is not committed", jointIndex)
        .isEmpty();
    for (int i = 0; i < 30; i++) {
      raft.getServerProtocol(M2).dropAllMessages();
      stepAll(List.of(M0, M1));
    }
    assertThat(response).isCompleted();
    assertThat(response.join().status()).isEqualTo(RaftResponse.Status.OK);
  }

  private List<Long> configurationEntriesAfter(final RaftContext context, final long index) {
    final var result = new ArrayList<Long>();
    try (final var reader = context.getLog().openUncommittedReader()) {
      while (reader.hasNext()) {
        final var entry = reader.next();
        if (entry.index() > index && entry.entry() instanceof ConfigurationEntry) {
          result.add(entry.index());
        }
      }
    }
    return result;
  }

  private static long configuring(final LeaderRole leader) {
    try {
      final var field = LeaderRole.class.getDeclaredField("configuring");
      field.setAccessible(true);
      return field.getLong(leader);
    } catch (final ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private void stepAll(final List<MemberId> members) {
    for (final var member : members) {
      raft.getServerProtocol(member).receiveAll();
      raft.runUntilDone(member);
      raft.tickHeartbeatTimeout(member);
      raft.runUntilDone(member);
    }
  }

  private RaftContext context(final MemberId member) {
    return raft.getRaftContext(member);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftError;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.cluster.impl.RaftClusterContext;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.storage.system.Configuration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

final class DelayedForcedChangeTest {

  private static final long VERSION = 3L;
  private static final List<RaftMember> BEFORE =
      List.of(member("1", Type.ACTIVE), member("2", Type.ACTIVE), member("3", Type.ACTIVE));
  private static final List<RaftMember> DEMOTED =
      List.of(member("1", Type.ACTIVE), member("2", Type.ACTIVE), member("3", Type.PASSIVE));

  @Test
  void shouldNotAcknowledgeADelayedForcedChangeInAJointPhase() {
    // given a committed joint phase of a change with the same version, whose members of both sides
    // match the target of the delayed change
    final var joint = new Configuration(7, 2, 1, DEMOTED, BEFORE, false, List.of(), VERSION);
    final var raft = systemPartitionWith(joint);

    // when a delayed forced change to the members before the change is answered
    final var answer =
        ReconfigurationHelper.answerToDelayedForcedChange(raft, BEFORE, List.of(), VERSION, 5);

    // then it is to be retried once the joint phase ends, not acknowledged
    assertThat(answer.status()).isEqualTo(Status.ERROR);
    assertThat(answer.error().type()).isEqualTo(RaftError.Type.UNAVAILABLE);
  }

  @Test
  void shouldAcknowledgeADelayedForcedChangeOnceTheJointPhaseEnded() {
    // given the committed configuration that ends the joint phase
    final var raft =
        systemPartitionWith(
            new Configuration(8, 2, 1, BEFORE, List.of(), false, List.of(), VERSION));

    // when a delayed forced change to the same members is answered
    final var answer =
        ReconfigurationHelper.answerToDelayedForcedChange(raft, BEFORE, List.of(), VERSION, 5);

    // then it is acknowledged
    assertThat(answer.status()).isEqualTo(Status.OK);
  }

  private static RaftContext systemPartitionWith(final Configuration configuration) {
    final var raft = mock(RaftContext.class);
    final var cluster = mock(RaftClusterContext.class);
    when(raft.isSystemPartition()).thenReturn(true);
    when(raft.getCluster()).thenReturn(cluster);
    when(raft.getTerm()).thenReturn(2L);
    when(cluster.getConfiguration()).thenReturn(configuration);
    when(cluster.isConfigurationCommitted()).thenReturn(true);
    return raft;
  }

  private static RaftMember member(final String id, final Type type) {
    return new DefaultRaftMember(MemberId.from(id), type, Instant.EPOCH, 0L);
  }
}

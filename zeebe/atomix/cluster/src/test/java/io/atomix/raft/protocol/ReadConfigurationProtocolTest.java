/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftError;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.impl.RaftNamespaces;
import io.atomix.raft.protocol.RaftResponse.Status;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The messages that read the configuration of the leader survive the wire format of the protocol.
 */
final class ReadConfigurationProtocolTest {

  @Test
  void shouldCarryTheSenderAndItsIncarnation() {
    // given
    final var request = ReadConfigurationRequest.builder().withFrom(MemberId.from("7")).build();
    request.stampIncarnation(3L);

    // when
    final ReadConfigurationRequest read = roundTrip(request);

    // then
    assertThat(read.from()).isEqualTo(MemberId.from("7"));
    assertThat(read.incarnation()).isEqualTo(3L);
  }

  @Test
  void shouldCarryTheWholeConfiguration() {
    // given a joint configuration with incarnations, a fence list and a membership version
    final var view =
        new RaftConfigurationView(
            12L,
            4L,
            false,
            false,
            List.of(
                new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(5), 0L),
                new DefaultRaftMember(
                    MemberId.from("2"), Type.PASSIVE, Instant.ofEpochMilli(6), 3L)),
            List.of(
                new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(5), 0L),
                new DefaultRaftMember(
                    MemberId.from("2"), Type.ACTIVE, Instant.ofEpochMilli(4), 2L)),
            List.of(new FencedMember(MemberId.from("2"), 2L)),
            9L);
    final var response =
        ReadConfigurationResponse.builder().withStatus(Status.OK).withConfiguration(view).build();
    response.stampIncarnation(1L);

    // when
    final ReadConfigurationResponse read = roundTrip(response);

    // then
    final var configuration = read.configuration();
    assertThat(read.status()).isEqualTo(Status.OK);
    assertThat(read.incarnation()).isEqualTo(1L);
    assertThat(configuration.index()).isEqualTo(12L);
    assertThat(configuration.term()).isEqualTo(4L);
    assertThat(configuration.committed()).isFalse();
    assertThat(configuration.forced()).isFalse();
    assertThat(configuration.joint()).isTrue();
    assertThat(configuration.members())
        .extracting(RaftMember::memberId, RaftMember::getType, RaftMember::incarnation)
        .containsExactly(
            tuple(MemberId.from("1"), Type.ACTIVE, 0L),
            tuple(MemberId.from("2"), Type.PASSIVE, 3L));
    assertThat(configuration.oldMembers())
        .extracting(RaftMember::memberId, RaftMember::getType, RaftMember::incarnation)
        .containsExactly(
            tuple(MemberId.from("1"), Type.ACTIVE, 0L), tuple(MemberId.from("2"), Type.ACTIVE, 2L));
    assertThat(configuration.fenced()).containsExactly(new FencedMember(MemberId.from("2"), 2L));
    assertThat(configuration.membershipVersion()).isEqualTo(9L);
  }

  @Test
  void shouldCarryAnErrorWithoutAConfiguration() {
    // given
    final var response =
        ReadConfigurationResponse.builder()
            .withStatus(Status.ERROR)
            .withError(RaftError.Type.NO_LEADER)
            .build();

    // when
    final ReadConfigurationResponse read = roundTrip(response);

    // then
    assertThat(read.status()).isEqualTo(Status.ERROR);
    assertThat(read.error().type()).isEqualTo(RaftError.Type.NO_LEADER);
    assertThat(read.configuration()).isNull();
  }

  @Test
  void shouldNotBuildARequestWithoutASender() {
    // when - then
    assertThatThrownBy(() -> ReadConfigurationRequest.builder().build())
        .isInstanceOf(NullPointerException.class)
        .hasMessage("from cannot be null");
  }

  @Test
  void shouldNotBuildAnOkResponseWithoutAConfiguration() {
    // when - then: a reader takes the configuration of an OK response without a null check
    assertThatThrownBy(() -> ReadConfigurationResponse.builder().withStatus(Status.OK).build())
        .isInstanceOf(IllegalStateException.class);
  }

  private static <T> T roundTrip(final T message) {
    return RaftNamespaces.RAFT_PROTOCOL.deserialize(
        RaftNamespaces.RAFT_PROTOCOL.serialize(message));
  }
}

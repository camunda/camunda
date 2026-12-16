/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import org.junit.jupiter.api.Test;

final class FencedMemberTest {

  @Test
  void shouldNotFenceAnotherIncarnationOfTheSameMember() {
    // given
    final var fenced = new FencedMember(MemberId.from("1"), 1L);

    // when
    final var otherIncarnation = new FencedMember(MemberId.from("1"), 2L);

    // then
    assertThat(fenced).isNotEqualTo(otherIncarnation);
  }

  @Test
  void shouldNotFenceAnotherMemberOfTheSameIncarnation() {
    // given
    final var fenced = new FencedMember(MemberId.from("1"), 1L);

    // when
    final var otherMember = new FencedMember(MemberId.from("2"), 1L);

    // then
    assertThat(fenced).isNotEqualTo(otherMember);
  }

  @Test
  void shouldFenceTheSameIncarnationOfTheSameMember() {
    // given
    final var fenced = new FencedMember(MemberId.from("1"), 1L);

    // when
    final var same = new FencedMember(MemberId.from("1"), 1L);

    // then
    assertThat(fenced).isEqualTo(same).hasSameHashCodeAs(same);
  }
}

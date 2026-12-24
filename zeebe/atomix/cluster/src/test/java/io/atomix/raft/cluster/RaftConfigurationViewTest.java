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
import io.atomix.raft.cluster.RaftConfigurationView.Member;
import io.atomix.raft.cluster.RaftMember.Type;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class RaftConfigurationViewTest {

  private static final MemberId ID1 = MemberId.from("1");

  @Test
  void shouldNotChangeWhenTheListsItWasMadeFromChange() {
    // given a view made from lists that its maker keeps
    final var members = new ArrayList<>(List.of(new Member(ID1, Type.ACTIVE, 7)));
    final var fenced = new ArrayList<FencedMember>();
    final var view = new RaftConfigurationView(2, 1, false, false, members, members, fenced, 1);
    final var before = new RaftConfigurationView(2, 1, false, false, members, members, fenced, 1);

    // when the maker changes them
    members.set(0, new Member(ID1, Type.PASSIVE, 7));
    fenced.add(new FencedMember(ID1, 6));

    // then the view is as it was made
    assertThat(view).isEqualTo(before);
    assertThat(view.members()).containsExactly(new Member(ID1, Type.ACTIVE, 7));
    assertThat(view.oldMembers()).containsExactly(new Member(ID1, Type.ACTIVE, 7));
    assertThat(view.fenced()).isEmpty();
  }

  @Test
  void shouldTellApartViewsWhoseMembersDifferInTypeOrIncarnation() {
    // given the view of a configuration
    final var before = viewOf(new Member(ID1, Type.ACTIVE, 0L));

    // when the member is replaced by its next incarnation, or demoted
    final var replaced = viewOf(new Member(ID1, Type.ACTIVE, 1L));
    final var demoted = viewOf(new Member(ID1, Type.PASSIVE, 0L));

    // then a reader that compares the views sees the change
    assertThat(replaced).isNotEqualTo(before);
    assertThat(demoted).isNotEqualTo(before);
    assertThat(viewOf(new Member(ID1, Type.ACTIVE, 0L)))
        .isEqualTo(before)
        .hasSameHashCodeAs(before);
  }

  private static RaftConfigurationView viewOf(final Member member) {
    return new RaftConfigurationView(
        5L, 2L, true, false, List.of(member), List.of(), List.of(), 1L);
  }
}

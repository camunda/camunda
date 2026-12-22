/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class GroupRepositoryIT extends AbstractBrokerlessZeebeCCSMIT {

  private GroupRepository groupRepository;

  @BeforeEach
  void setup() {
    groupRepository = embeddedOptimizeExtension.getBean(GroupRepository.class);
  }

  @Test
  void shouldUpdateAnExistingGroupAndKeepItsMembers() {
    // given
    final String groupId = uniqueId("group");
    final GroupMemberDto member = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    groupRepository.insertIfAbsent(new GroupDto(groupId, "Analysts", "Can open Optimize"));
    groupRepository.addMember(groupId, member);

    // when
    final boolean updated = groupRepository.update(new GroupDto(groupId, "Report analysts", null));

    // then
    assertThat(updated).isTrue();
    assertThat(groupRepository.get(groupId))
        .contains(new GroupDto(groupId, "Report analysts", null));
    assertThat(groupRepository.getMembers(groupId)).containsExactly(member);
  }

  @Test
  void shouldNotCreateAGroupOnUpdate() {
    // given
    final String groupId = uniqueId("group");

    // when
    final boolean updated = groupRepository.update(new GroupDto(groupId, "Analysts", null));

    // then
    assertThat(updated).isFalse();
    assertThat(groupRepository.get(groupId)).isEmpty();
  }

  @Test
  void shouldReplaceGroupOnUpsert() {
    // given
    final String groupId = uniqueId("group");
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));

    // when
    groupRepository.upsert(new GroupDto(groupId, "Report analysts", "Can open Optimize"));

    // then
    assertThat(groupRepository.get(groupId))
        .contains(new GroupDto(groupId, "Report analysts", "Can open Optimize"));
    assertThat(groupRepository.getAll())
        .containsExactly(new GroupDto(groupId, "Report analysts", "Can open Optimize"));
  }

  @Test
  void shouldKeepMembersWhenReplacingGroup() {
    // given
    final String groupId = uniqueId("group");
    final GroupMemberDto member = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));
    groupRepository.addMember(groupId, member);

    // when
    groupRepository.upsert(new GroupDto(groupId, "Report analysts", null));

    // then
    assertThat(groupRepository.getMembers(groupId)).containsExactly(member);
  }

  @Test
  void shouldReadMembersOnlyOfAnExistingGroup() {
    // given one group with a member, and a member left without its group
    final String existing = uniqueId("group");
    final String missing = uniqueId("group");
    final GroupMemberDto member = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    groupRepository.upsert(new GroupDto(existing, "Analysts", null));
    groupRepository.addMember(existing, member);
    groupRepository.addMember(missing, new GroupMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(groupRepository.getMembersIfExists(existing)).containsExactly(member);
    assertThat(groupRepository.getMembersIfExists(missing)).isEmpty();
  }

  @Test
  void shouldNotLetANewGroupInheritMembersLeftBehindByADeletedGroup() {
    // given a member left without its group, as an addMember racing a delete leaves it
    final String groupId = uniqueId("group");
    final String user = uniqueId("user");
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, user));

    // when the group id is reused
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));

    // then
    assertThat(groupRepository.getMembers(groupId)).isEmpty();
    assertThat(groupRepository.getGroupIdsOfMembers(EntityType.USER, List.of(user))).isEmpty();
  }

  @Test
  void shouldInsertOnlyWhenNoGroupWithTheIdExists() {
    // given
    final GroupDto first = new GroupDto(uniqueId("group"), "Analysts", null);

    // when
    final boolean firstInserted = groupRepository.insertIfAbsent(first);
    final boolean secondInserted =
        groupRepository.insertIfAbsent(new GroupDto(first.groupId(), "Report analysts", null));

    // then the second insert leaves the first untouched
    assertThat(firstInserted).isTrue();
    assertThat(secondInserted).isFalse();
    assertThat(groupRepository.get(first.groupId())).contains(first);
  }

  @Test
  void shouldNotLetAnInsertedGroupInheritMembersLeftBehindByADeletedGroup() {
    // given a member left without its group, as an addMember racing a delete leaves it
    final String groupId = uniqueId("group");
    final String user = uniqueId("user");
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, user));

    // when the group id is reused
    groupRepository.insertIfAbsent(new GroupDto(groupId, "Analysts", null));

    // then
    assertThat(groupRepository.getMembers(groupId)).isEmpty();
    assertThat(groupRepository.getGroupIdsOfMembers(EntityType.USER, List.of(user))).isEmpty();
  }

  @Test
  void shouldReturnEmptyForUnknownGroup() {
    // when / then
    assertThat(groupRepository.get(uniqueId("group"))).isEmpty();
  }

  @Test
  void shouldNotListMembersAsGroups() {
    // given
    final String groupId = uniqueId("group");
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(groupRepository.getAll()).extracting(GroupDto::groupId).containsExactly(groupId);
  }

  @Test
  void shouldReturnOnePageOfGroupsOrderedByGroupId() {
    // given
    final String prefix = uniqueId("group");
    groupRepository.upsert(new GroupDto(prefix + "-c", "C", null));
    groupRepository.upsert(new GroupDto(prefix + "-a", "A", null));
    groupRepository.upsert(new GroupDto(prefix + "-b", "B", null));

    // when
    final var all = groupRepository.search(new SearchQueryPage(0, 1000));
    final var first = groupRepository.search(new SearchQueryPage(0, 1));

    // then
    assertThat(all.items())
        .extracting(GroupDto::groupId)
        .filteredOn(id -> id.startsWith(prefix))
        .containsExactly(prefix + "-a", prefix + "-b", prefix + "-c");
    assertThat(all.page().totalItems()).isGreaterThanOrEqualTo(3);
    assertThat(first.items()).hasSize(1);
    assertThat(first.page().totalItems()).isEqualTo(all.page().totalItems());
  }

  @Test
  void shouldReturnOnePageOfTheMembersOfOneTypeOrderedByMemberId() {
    // given
    final String groupId = uniqueId("group");
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, "carol"));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, "alice"));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, "bob"));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.CLIENT, "alice"));

    // when
    final var page =
        groupRepository.searchMembers(groupId, EntityType.USER, new SearchQueryPage(1, 1));

    // then
    assertThat(page.items()).extracting(GroupMemberDto::memberId).containsExactly("bob");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldAddMembersOnce() {
    // given
    final String groupId = uniqueId("group");
    final GroupMemberDto user = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    final GroupMemberDto mappingRule =
        new GroupMemberDto(EntityType.MAPPING_RULE, uniqueId("mapping-rule"));
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));

    // when
    final boolean first = groupRepository.addMember(groupId, user);
    groupRepository.addMember(groupId, mappingRule);
    final boolean again = groupRepository.addMember(groupId, user);

    // then
    assertThat(first).isTrue();
    assertThat(again).isFalse();
    assertThat(groupRepository.getMembers(groupId)).containsExactlyInAnyOrder(user, mappingRule);
  }

  @Test
  void shouldRemoveOnlyTheGivenMember() {
    // given
    final String groupId = uniqueId("group");
    final GroupMemberDto removed = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    final GroupMemberDto kept = new GroupMemberDto(EntityType.CLIENT, uniqueId("client"));
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));
    groupRepository.addMember(groupId, removed);
    groupRepository.addMember(groupId, kept);

    // when
    final boolean removedOne = groupRepository.removeMember(groupId, removed);
    final boolean removedStranger =
        groupRepository.removeMember(
            groupId, new GroupMemberDto(EntityType.USER, uniqueId("user")));

    // then
    assertThat(removedOne).isTrue();
    assertThat(removedStranger).isFalse();
    assertThat(groupRepository.getMembers(groupId)).containsExactly(kept);
  }

  @Test
  void shouldRemoveAMemberFromEveryGroupButOnlyThatMember() {
    // given
    final String firstGroupId = uniqueId("group");
    final String secondGroupId = uniqueId("group");
    final String clientGroupId = uniqueId("group");
    final String mappingRule = uniqueId("mapping-rule");
    final GroupMemberDto other = new GroupMemberDto(EntityType.USER, uniqueId("user"));
    // same id, other member type: must not be removed with the mapping rule
    final GroupMemberDto client = new GroupMemberDto(EntityType.CLIENT, mappingRule);
    groupRepository.upsert(new GroupDto(firstGroupId, "Analysts", null));
    groupRepository.upsert(new GroupDto(secondGroupId, "Admins", null));
    groupRepository.upsert(new GroupDto(clientGroupId, "Viewers", null));
    groupRepository.addMember(
        firstGroupId, new GroupMemberDto(EntityType.MAPPING_RULE, mappingRule));
    groupRepository.addMember(firstGroupId, other);
    groupRepository.addMember(
        secondGroupId, new GroupMemberDto(EntityType.MAPPING_RULE, mappingRule));
    groupRepository.addMember(clientGroupId, client);

    // when
    groupRepository.removeMemberFromAllGroups(EntityType.MAPPING_RULE, mappingRule);

    // then
    assertThat(groupRepository.getMembers(firstGroupId)).containsExactly(other);
    assertThat(groupRepository.getMembers(secondGroupId)).isEmpty();
    assertThat(groupRepository.getMembers(clientGroupId)).containsExactly(client);
  }

  @Test
  void shouldKeepMembershipsApartWhoseIdsConcatenateAlike() {
    // given group "<p>" with user "x-user-y" and group "<p>-user-x" with user "y"
    final String groupId = uniqueId("group");
    final String otherGroupId = groupId + "-user-x";
    final GroupMemberDto member = new GroupMemberDto(EntityType.USER, "x-user-y");
    final GroupMemberDto otherMember = new GroupMemberDto(EntityType.USER, "y");
    groupRepository.upsert(new GroupDto(groupId, "Analysts", null));
    groupRepository.upsert(new GroupDto(otherGroupId, "Admins", null));
    groupRepository.addMember(groupId, member);
    groupRepository.addMember(otherGroupId, otherMember);

    // when
    groupRepository.removeMember(groupId, member);

    // then
    assertThat(groupRepository.getMembers(groupId)).isEmpty();
    assertThat(groupRepository.getMembers(otherGroupId)).containsExactly(otherMember);
  }

  @Test
  void shouldFindGroupsOfMembersOfTheGivenType() {
    // given
    final String firstGroupId = uniqueId("group");
    final String secondGroupId = uniqueId("group");
    final String unrelatedGroupId = uniqueId("group");
    final String firstUser = uniqueId("user");
    final String secondUser = uniqueId("user");
    groupRepository.upsert(new GroupDto(firstGroupId, "Analysts", null));
    groupRepository.upsert(new GroupDto(secondGroupId, "Admins", null));
    groupRepository.upsert(new GroupDto(unrelatedGroupId, "Viewers", null));
    groupRepository.addMember(firstGroupId, new GroupMemberDto(EntityType.USER, firstUser));
    groupRepository.addMember(secondGroupId, new GroupMemberDto(EntityType.USER, secondUser));
    // same id, other member type: must not count as the user
    groupRepository.addMember(unrelatedGroupId, new GroupMemberDto(EntityType.CLIENT, firstUser));

    // when / then
    assertThat(
            groupRepository.getGroupIdsOfMembers(EntityType.USER, List.of(firstUser, secondUser)))
        .containsExactlyInAnyOrder(firstGroupId, secondGroupId);
    assertThat(groupRepository.getGroupIdsOfMembers(EntityType.GROUP, List.of(firstUser)))
        .isEmpty();
    assertThat(groupRepository.getGroupIdsOfMembers(EntityType.USER, List.of())).isEmpty();
  }

  @Test
  void shouldDeleteGroupWithItsMembers() {
    // given
    final String deletedGroupId = uniqueId("group");
    final String keptGroupId = uniqueId("group");
    final String user = uniqueId("user");
    groupRepository.upsert(new GroupDto(deletedGroupId, "Analysts", null));
    groupRepository.upsert(new GroupDto(keptGroupId, "Admins", null));
    groupRepository.addMember(deletedGroupId, new GroupMemberDto(EntityType.USER, user));
    groupRepository.addMember(keptGroupId, new GroupMemberDto(EntityType.USER, user));

    // when
    groupRepository.delete(deletedGroupId);
    groupRepository.delete(uniqueId("group"));

    // then
    assertThat(groupRepository.get(deletedGroupId)).isEmpty();
    assertThat(groupRepository.getMembers(deletedGroupId)).isEmpty();
    assertThat(groupRepository.getGroupIdsOfMembers(EntityType.USER, List.of(user)))
        .containsExactly(keptGroupId);
  }

  private static String uniqueId(final String prefix) {
    return prefix + "-" + UUID.randomUUID();
  }

  @Test
  void shouldReturnOnlyTheIdsOfTheMembersOfOneType() {
    // given
    final String groupId = uniqueId("group");
    final String userId = uniqueId("user");
    groupRepository.insertIfAbsent(new GroupDto(groupId, "Analysts", null));
    groupRepository.addMember(groupId, new GroupMemberDto(EntityType.USER, userId));
    groupRepository.addMember(
        groupId, new GroupMemberDto(EntityType.MAPPING_RULE, uniqueId("mapping-rule")));

    // when
    final List<String> userIds = groupRepository.getMemberIds(groupId, EntityType.USER);

    // then
    assertThat(userIds).containsExactly(userId);
  }
}

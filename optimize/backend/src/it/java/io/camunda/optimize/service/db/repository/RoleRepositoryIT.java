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
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class RoleRepositoryIT extends AbstractBrokerlessZeebeCCSMIT {

  private RoleRepository roleRepository;

  @BeforeEach
  void setup() {
    roleRepository = embeddedOptimizeExtension.getBean(RoleRepository.class);
  }

  @Test
  void shouldUpdateAnExistingRoleAndKeepItsMembers() {
    // given
    final String roleId = uniqueId("role");
    final RoleMemberDto member = new RoleMemberDto(EntityType.USER, uniqueId("user"));
    roleRepository.insertIfAbsent(new RoleDto(roleId, "Analysts", "Can open Optimize"));
    roleRepository.addMember(roleId, member);

    // when
    final boolean updated = roleRepository.update(new RoleDto(roleId, "Report analysts", null));

    // then
    assertThat(updated).isTrue();
    assertThat(roleRepository.get(roleId)).contains(new RoleDto(roleId, "Report analysts", null));
    assertThat(roleRepository.getMembers(roleId)).containsExactly(member);
  }

  @Test
  void shouldNotCreateARoleOnUpdate() {
    // given
    final String roleId = uniqueId("role");

    // when
    final boolean updated = roleRepository.update(new RoleDto(roleId, "Analysts", null));

    // then
    assertThat(updated).isFalse();
    assertThat(roleRepository.get(roleId)).isEmpty();
  }

  @Test
  void shouldReplaceRoleOnUpsert() {
    // given
    final String roleId = uniqueId("role");
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));

    // when
    roleRepository.upsert(new RoleDto(roleId, "Report analysts", "Can open Optimize"));

    // then
    assertThat(roleRepository.get(roleId))
        .contains(new RoleDto(roleId, "Report analysts", "Can open Optimize"));
    assertThat(roleRepository.getAll())
        .containsExactly(new RoleDto(roleId, "Report analysts", "Can open Optimize"));
  }

  @Test
  void shouldKeepMembersWhenReplacingRole() {
    // given
    final String roleId = uniqueId("role");
    final RoleMemberDto member = new RoleMemberDto(EntityType.USER, uniqueId("user"));
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));
    roleRepository.addMember(roleId, member);

    // when
    roleRepository.upsert(new RoleDto(roleId, "Report analysts", null));

    // then
    assertThat(roleRepository.getMembers(roleId)).containsExactly(member);
  }

  @Test
  void shouldReadMembersOnlyOfAnExistingRole() {
    // given one role with a member, and a member left without its role
    final String existing = uniqueId("role");
    final String missing = uniqueId("role");
    final RoleMemberDto member = new RoleMemberDto(EntityType.USER, uniqueId("user"));
    roleRepository.upsert(new RoleDto(existing, "Analysts", null));
    roleRepository.addMember(existing, member);
    roleRepository.addMember(missing, new RoleMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(roleRepository.getMembersIfExists(existing)).containsExactly(member);
    assertThat(roleRepository.getMembersIfExists(missing)).isEmpty();
  }

  @Test
  void shouldNotLetANewRoleInheritMembersLeftBehindByADeletedRole() {
    // given a member left without its role, as an addMember racing a delete leaves it
    final String roleId = uniqueId("role");
    final String user = uniqueId("user");
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, user));

    // when the role id is reused
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));

    // then
    assertThat(roleRepository.getMembers(roleId)).isEmpty();
    assertThat(roleRepository.getRoleIdsOfMembers(EntityType.USER, List.of(user))).isEmpty();
  }

  @Test
  void shouldReturnEmptyForUnknownRole() {
    // when / then
    assertThat(roleRepository.get(uniqueId("role"))).isEmpty();
  }

  @Test
  void shouldNotListMembersAsRoles() {
    // given
    final String roleId = uniqueId("role");
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(roleRepository.getAll()).extracting(RoleDto::roleId).containsExactly(roleId);
  }

  @Test
  void shouldAddMembersOnce() {
    // given
    final String roleId = uniqueId("role");
    final RoleMemberDto user = new RoleMemberDto(EntityType.USER, uniqueId("user"));
    final RoleMemberDto group = new RoleMemberDto(EntityType.GROUP, uniqueId("group"));
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));

    // when
    final boolean userAdded = roleRepository.addMember(roleId, user);
    final boolean groupAdded = roleRepository.addMember(roleId, group);
    final boolean userAddedAgain = roleRepository.addMember(roleId, user);

    // then
    assertThat(userAdded).isTrue();
    assertThat(groupAdded).isTrue();
    assertThat(userAddedAgain).isFalse();
    assertThat(roleRepository.getMembers(roleId)).containsExactlyInAnyOrder(user, group);
  }

  @Test
  void shouldRemoveOnlyTheGivenMember() {
    // given
    final String roleId = uniqueId("role");
    final RoleMemberDto removed = new RoleMemberDto(EntityType.USER, uniqueId("user"));
    final RoleMemberDto kept = new RoleMemberDto(EntityType.CLIENT, uniqueId("client"));
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));
    roleRepository.addMember(roleId, removed);
    roleRepository.addMember(roleId, kept);

    // when
    final boolean removedMember = roleRepository.removeMember(roleId, removed);
    final boolean removedStranger =
        roleRepository.removeMember(roleId, new RoleMemberDto(EntityType.USER, uniqueId("user")));

    // then
    assertThat(removedMember).isTrue();
    assertThat(removedStranger).isFalse();
    assertThat(roleRepository.getMembers(roleId)).containsExactly(kept);
  }

  @Test
  void shouldReturnOnePageOfRolesOrderedByRoleId() {
    // given
    final String prefix = uniqueId("role");
    roleRepository.upsert(new RoleDto(prefix + "-c", "C", null));
    roleRepository.upsert(new RoleDto(prefix + "-a", "A", null));
    roleRepository.upsert(new RoleDto(prefix + "-b", "B", null));

    // when
    final var all = roleRepository.search(new SearchQueryPage(0, 1000));
    final var first = roleRepository.search(new SearchQueryPage(0, 1));

    // then
    assertThat(all.items())
        .extracting(RoleDto::roleId)
        .filteredOn(id -> id.startsWith(prefix))
        .containsExactly(prefix + "-a", prefix + "-b", prefix + "-c");
    assertThat(all.page().totalItems()).isGreaterThanOrEqualTo(3);
    assertThat(first.items()).hasSize(1);
    assertThat(first.page().totalItems()).isEqualTo(all.page().totalItems());
  }

  @Test
  void shouldReturnOnePageOfOnlyTheRolesWithTheGivenIds() {
    // given
    final String prefix = uniqueId("role");
    final RoleDto b = new RoleDto(prefix + "-b", "B", null);
    roleRepository.upsert(new RoleDto(prefix + "-a", "A", null));
    roleRepository.upsert(b);
    roleRepository.upsert(new RoleDto(prefix + "-c", "C", null));
    roleRepository.addMember(prefix + "-b", new RoleMemberDto(EntityType.USER, prefix + "-c"));

    // when
    final var page =
        roleRepository.search(
            new SearchQueryPage(0, 1), List.of(prefix + "-c", prefix + "-b", prefix + "-gone"));

    // then
    assertThat(page.items()).containsExactly(b);
    assertThat(page.page().totalItems()).isEqualTo(2);
    assertThat(roleRepository.search(new SearchQueryPage(0, 10), List.of()).items()).isEmpty();
  }

  @Test
  void shouldReturnOnePageOfTheMembersOfOneTypeOrderedByMemberId() {
    // given
    final String roleId = uniqueId("role");
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, "carol"));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, "alice"));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, "bob"));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.CLIENT, "alice"));

    // when
    final var page =
        roleRepository.searchMembers(roleId, EntityType.USER, new SearchQueryPage(1, 1));

    // then
    assertThat(page.items()).extracting(RoleMemberDto::memberId).containsExactly("bob");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldRemoveAMemberFromEveryRoleButOnlyThatMember() {
    // given
    final String firstRoleId = uniqueId("role");
    final String secondRoleId = uniqueId("role");
    final String clientRoleId = uniqueId("role");
    final String group = uniqueId("group");
    final RoleMemberDto other = new RoleMemberDto(EntityType.GROUP, uniqueId("group"));
    // same id, other member type: must not be removed with the group
    final RoleMemberDto client = new RoleMemberDto(EntityType.CLIENT, group);
    roleRepository.upsert(new RoleDto(firstRoleId, "Analysts", null));
    roleRepository.upsert(new RoleDto(secondRoleId, "Admins", null));
    roleRepository.upsert(new RoleDto(clientRoleId, "Viewers", null));
    roleRepository.addMember(firstRoleId, new RoleMemberDto(EntityType.GROUP, group));
    roleRepository.addMember(firstRoleId, other);
    roleRepository.addMember(secondRoleId, new RoleMemberDto(EntityType.GROUP, group));
    roleRepository.addMember(clientRoleId, client);

    // when
    roleRepository.removeMemberFromAllRoles(EntityType.GROUP, group);

    // then
    assertThat(roleRepository.getMembers(firstRoleId)).containsExactly(other);
    assertThat(roleRepository.getMembers(secondRoleId)).isEmpty();
    assertThat(roleRepository.getMembers(clientRoleId)).containsExactly(client);
  }

  @Test
  void shouldKeepMembershipsApartWhoseIdsConcatenateAlike() {
    // given role "<p>" with user "x-user-y" and role "<p>-user-x" with user "y"
    final String roleId = uniqueId("role");
    final String otherRoleId = roleId + "-user-x";
    final RoleMemberDto member = new RoleMemberDto(EntityType.USER, "x-user-y");
    final RoleMemberDto otherMember = new RoleMemberDto(EntityType.USER, "y");
    roleRepository.upsert(new RoleDto(roleId, "Analysts", null));
    roleRepository.upsert(new RoleDto(otherRoleId, "Admins", null));
    roleRepository.addMember(roleId, member);
    roleRepository.addMember(otherRoleId, otherMember);

    // when
    roleRepository.removeMember(roleId, member);

    // then
    assertThat(roleRepository.getMembers(roleId)).isEmpty();
    assertThat(roleRepository.getMembers(otherRoleId)).containsExactly(otherMember);
  }

  @Test
  void shouldFindRolesOfMembersOfTheGivenType() {
    // given
    final String firstRoleId = uniqueId("role");
    final String secondRoleId = uniqueId("role");
    final String unrelatedRoleId = uniqueId("role");
    final String firstUser = uniqueId("user");
    final String secondUser = uniqueId("user");
    roleRepository.upsert(new RoleDto(firstRoleId, "Analysts", null));
    roleRepository.upsert(new RoleDto(secondRoleId, "Admins", null));
    roleRepository.upsert(new RoleDto(unrelatedRoleId, "Viewers", null));
    roleRepository.addMember(firstRoleId, new RoleMemberDto(EntityType.USER, firstUser));
    roleRepository.addMember(secondRoleId, new RoleMemberDto(EntityType.USER, secondUser));
    // same id, other member type: must not count as the user
    roleRepository.addMember(unrelatedRoleId, new RoleMemberDto(EntityType.CLIENT, firstUser));

    // when / then
    assertThat(roleRepository.getRoleIdsOfMembers(EntityType.USER, List.of(firstUser, secondUser)))
        .containsExactlyInAnyOrder(firstRoleId, secondRoleId);
    assertThat(roleRepository.getRoleIdsOfMembers(EntityType.GROUP, List.of(firstUser))).isEmpty();
    assertThat(roleRepository.getRoleIdsOfMembers(EntityType.USER, List.of())).isEmpty();
  }

  @Test
  void shouldDeleteRoleWithItsMembers() {
    // given
    final String deletedRoleId = uniqueId("role");
    final String keptRoleId = uniqueId("role");
    final String user = uniqueId("user");
    roleRepository.upsert(new RoleDto(deletedRoleId, "Analysts", null));
    roleRepository.upsert(new RoleDto(keptRoleId, "Admins", null));
    roleRepository.addMember(deletedRoleId, new RoleMemberDto(EntityType.USER, user));
    roleRepository.addMember(keptRoleId, new RoleMemberDto(EntityType.USER, user));

    // when
    roleRepository.delete(deletedRoleId);
    roleRepository.delete(uniqueId("role"));

    // then
    assertThat(roleRepository.get(deletedRoleId)).isEmpty();
    assertThat(roleRepository.getMembers(deletedRoleId)).isEmpty();
    assertThat(roleRepository.getRoleIdsOfMembers(EntityType.USER, List.of(user)))
        .containsExactly(keptRoleId);
  }

  private static String uniqueId(final String prefix) {
    return prefix + "-" + UUID.randomUUID();
  }

  @Test
  void shouldReturnOnlyTheIdsOfTheMembersOfOneType() {
    // given
    final String roleId = uniqueId("role");
    final String userId = uniqueId("user");
    roleRepository.insertIfAbsent(new RoleDto(roleId, "Analysts", null));
    roleRepository.addMember(roleId, new RoleMemberDto(EntityType.USER, userId));
    roleRepository.addMember(
        roleId, new RoleMemberDto(EntityType.MAPPING_RULE, uniqueId("mapping-rule")));

    // when
    final List<String> userIds = roleRepository.getMemberIds(roleId, EntityType.USER);

    // then
    assertThat(userIds).containsExactly(userId);
  }
}

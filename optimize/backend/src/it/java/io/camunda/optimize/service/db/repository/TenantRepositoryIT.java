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
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class TenantRepositoryIT extends AbstractBrokerlessZeebeCCSMIT {

  private TenantRepository tenantRepository;

  @BeforeEach
  void setup() {
    tenantRepository = embeddedOptimizeExtension.getBean(TenantRepository.class);
  }

  @Test
  void shouldUpdateAnExistingTenantAndKeepItsMembers() {
    // given
    final String tenantId = uniqueId("tenant");
    final TenantMemberDto member = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    tenantRepository.insertIfAbsent(new TenantDto(tenantId, "Analysts", "Can open Optimize"));
    tenantRepository.addMember(tenantId, member);

    // when
    final boolean updated =
        tenantRepository.update(new TenantDto(tenantId, "Report analysts", null));

    // then
    assertThat(updated).isTrue();
    assertThat(tenantRepository.get(tenantId))
        .contains(new TenantDto(tenantId, "Report analysts", null));
    assertThat(tenantRepository.getMembers(tenantId)).containsExactly(member);
  }

  @Test
  void shouldNotCreateATenantOnUpdate() {
    // given
    final String tenantId = uniqueId("tenant");

    // when
    final boolean updated = tenantRepository.update(new TenantDto(tenantId, "Analysts", null));

    // then
    assertThat(updated).isFalse();
    assertThat(tenantRepository.get(tenantId)).isEmpty();
  }

  @Test
  void shouldInsertANewTenantIfAbsent() {
    // given
    final TenantDto tenant = new TenantDto(uniqueId("tenant"), "Analysts", null);

    // when / then
    assertThat(tenantRepository.insertIfAbsent(tenant)).isTrue();
    assertThat(tenantRepository.get(tenant.tenantId())).contains(tenant);
  }

  @Test
  void shouldLeaveAnExistingTenantUntouchedOnInsertIfAbsent() {
    // given
    final String tenantId = uniqueId("tenant");
    final TenantDto existing = new TenantDto(tenantId, "Analysts", "Can open Optimize");
    tenantRepository.upsert(existing);

    // when / then
    assertThat(tenantRepository.insertIfAbsent(new TenantDto(tenantId, "Other", null))).isFalse();
    assertThat(tenantRepository.get(tenantId)).contains(existing);
  }

  @Test
  void shouldReplaceTenantOnUpsert() {
    // given
    final String tenantId = uniqueId("tenant");
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));

    // when
    tenantRepository.upsert(new TenantDto(tenantId, "Report analysts", "Can open Optimize"));

    // then
    assertThat(tenantRepository.get(tenantId))
        .contains(new TenantDto(tenantId, "Report analysts", "Can open Optimize"));
    assertThat(tenantRepository.getAll())
        .containsExactly(new TenantDto(tenantId, "Report analysts", "Can open Optimize"));
  }

  @Test
  void shouldKeepMembersWhenReplacingTenant() {
    // given
    final String tenantId = uniqueId("tenant");
    final TenantMemberDto member = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));
    tenantRepository.addMember(tenantId, member);

    // when
    tenantRepository.upsert(new TenantDto(tenantId, "Report analysts", null));

    // then
    assertThat(tenantRepository.getMembers(tenantId)).containsExactly(member);
  }

  @Test
  void shouldReadMembersOnlyOfAnExistingTenant() {
    // given one tenant with a member, and a member left without its tenant
    final String existing = uniqueId("tenant");
    final String missing = uniqueId("tenant");
    final TenantMemberDto member = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    tenantRepository.upsert(new TenantDto(existing, "Analysts", null));
    tenantRepository.addMember(existing, member);
    tenantRepository.addMember(missing, new TenantMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(tenantRepository.getMembersIfExists(existing)).containsExactly(member);
    assertThat(tenantRepository.getMembersIfExists(missing)).isEmpty();
  }

  @Test
  void shouldNotLetANewTenantInheritMembersLeftBehindByADeletedTenant() {
    // given a member left without its tenant, as an addMember racing a delete leaves it
    final String tenantId = uniqueId("tenant");
    final String user = uniqueId("user");
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, user));

    // when the tenant id is reused
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));

    // then
    assertThat(tenantRepository.getMembers(tenantId)).isEmpty();
  }

  @Test
  void shouldReturnEmptyForUnknownTenant() {
    // when / then
    assertThat(tenantRepository.get(uniqueId("tenant"))).isEmpty();
  }

  @Test
  void shouldNotListMembersAsTenants() {
    // given
    final String tenantId = uniqueId("tenant");
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, uniqueId("user")));

    // when / then
    assertThat(tenantRepository.getAll()).extracting(TenantDto::tenantId).containsExactly(tenantId);
  }

  @Test
  void shouldAddMembersOnce() {
    // given
    final String tenantId = uniqueId("tenant");
    final TenantMemberDto user = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    final TenantMemberDto mappingRule =
        new TenantMemberDto(EntityType.MAPPING_RULE, uniqueId("mapping-rule"));
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));

    // when
    final boolean userAdded = tenantRepository.addMember(tenantId, user);
    final boolean mappingRuleAdded = tenantRepository.addMember(tenantId, mappingRule);
    final boolean userAddedAgain = tenantRepository.addMember(tenantId, user);

    // then
    assertThat(userAdded).isTrue();
    assertThat(mappingRuleAdded).isTrue();
    assertThat(userAddedAgain).isFalse();
    assertThat(tenantRepository.getMembers(tenantId)).containsExactlyInAnyOrder(user, mappingRule);
  }

  @Test
  void shouldRemoveOnlyTheGivenMember() {
    // given
    final String tenantId = uniqueId("tenant");
    final TenantMemberDto removed = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    final TenantMemberDto kept = new TenantMemberDto(EntityType.CLIENT, uniqueId("client"));
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));
    tenantRepository.addMember(tenantId, removed);
    tenantRepository.addMember(tenantId, kept);

    // when
    final boolean removedMember = tenantRepository.removeMember(tenantId, removed);
    final boolean removedStranger =
        tenantRepository.removeMember(
            tenantId, new TenantMemberDto(EntityType.USER, uniqueId("user")));

    // then
    assertThat(removedMember).isTrue();
    assertThat(removedStranger).isFalse();
    assertThat(tenantRepository.getMembers(tenantId)).containsExactly(kept);
  }

  @Test
  void shouldKeepMembershipsApartWhoseIdsConcatenateAlike() {
    // given tenant "<p>" with user "x-user-y" and tenant "<p>-user-x" with user "y"
    final String tenantId = uniqueId("tenant");
    final String otherTenantId = tenantId + "-user-x";
    final TenantMemberDto member = new TenantMemberDto(EntityType.USER, "x-user-y");
    final TenantMemberDto otherMember = new TenantMemberDto(EntityType.USER, "y");
    tenantRepository.upsert(new TenantDto(tenantId, "Analysts", null));
    tenantRepository.upsert(new TenantDto(otherTenantId, "Admins", null));
    tenantRepository.addMember(tenantId, member);
    tenantRepository.addMember(otherTenantId, otherMember);

    // when
    tenantRepository.removeMember(tenantId, member);

    // then
    assertThat(tenantRepository.getMembers(tenantId)).isEmpty();
    assertThat(tenantRepository.getMembers(otherTenantId)).containsExactly(otherMember);
  }

  @Test
  void shouldReadSeveralTenantsByIdAndSkipTheOnesThatDoNotExist() {
    // given
    final TenantDto first = new TenantDto(uniqueId("tenant"), "Analysts", null);
    final TenantDto second = new TenantDto(uniqueId("tenant"), "Admins", "All admins");
    final TenantDto unrelated = new TenantDto(uniqueId("tenant"), "Viewers", null);
    tenantRepository.upsert(first);
    tenantRepository.upsert(second);
    tenantRepository.upsert(unrelated);

    // when
    final var found =
        tenantRepository.getByIds(List.of(first.tenantId(), second.tenantId(), uniqueId("ghost")));

    // then
    assertThat(found).containsExactlyInAnyOrder(first, second);
    assertThat(tenantRepository.getByIds(List.of())).isEmpty();
  }

  @Test
  void shouldFindTenantsOfMembersOfTheGivenType() {
    // given
    final String firstTenantId = uniqueId("tenant");
    final String secondTenantId = uniqueId("tenant");
    final String unrelatedTenantId = uniqueId("tenant");
    final String firstUser = uniqueId("user");
    final String secondUser = uniqueId("user");
    tenantRepository.upsert(new TenantDto(firstTenantId, "Analysts", null));
    tenantRepository.upsert(new TenantDto(secondTenantId, "Admins", null));
    tenantRepository.upsert(new TenantDto(unrelatedTenantId, "Viewers", null));
    tenantRepository.addMember(firstTenantId, new TenantMemberDto(EntityType.USER, firstUser));
    tenantRepository.addMember(secondTenantId, new TenantMemberDto(EntityType.USER, secondUser));
    // same id, other member type: must not count as the user
    tenantRepository.addMember(
        unrelatedTenantId, new TenantMemberDto(EntityType.CLIENT, firstUser));

    // when / then
    assertThat(
            tenantRepository.getTenantIdsOfMembers(EntityType.USER, List.of(firstUser, secondUser)))
        .containsExactlyInAnyOrder(firstTenantId, secondTenantId);
    assertThat(tenantRepository.getTenantIdsOfMembers(EntityType.GROUP, List.of(firstUser)))
        .isEmpty();
    assertThat(tenantRepository.getTenantIdsOfMembers(EntityType.USER, List.of())).isEmpty();
  }

  @Test
  void shouldRemoveAMemberFromEveryTenantButOnlyThatMember() {
    // given
    final String firstTenantId = uniqueId("tenant");
    final String secondTenantId = uniqueId("tenant");
    final String clientTenantId = uniqueId("tenant");
    final String user = uniqueId("user");
    final TenantMemberDto other = new TenantMemberDto(EntityType.USER, uniqueId("user"));
    // same id, other member type: must not be removed with the user
    final TenantMemberDto client = new TenantMemberDto(EntityType.CLIENT, user);
    tenantRepository.upsert(new TenantDto(firstTenantId, "Analysts", null));
    tenantRepository.upsert(new TenantDto(secondTenantId, "Admins", null));
    tenantRepository.upsert(new TenantDto(clientTenantId, "Viewers", null));
    tenantRepository.addMember(firstTenantId, new TenantMemberDto(EntityType.USER, user));
    tenantRepository.addMember(firstTenantId, other);
    tenantRepository.addMember(secondTenantId, new TenantMemberDto(EntityType.USER, user));
    tenantRepository.addMember(clientTenantId, client);

    // when
    tenantRepository.removeMemberFromAllTenants(EntityType.USER, user);

    // then
    assertThat(tenantRepository.getMembers(firstTenantId)).containsExactly(other);
    assertThat(tenantRepository.getMembers(secondTenantId)).isEmpty();
    assertThat(tenantRepository.getMembers(clientTenantId)).containsExactly(client);
  }

  @Test
  void shouldDeleteTenantWithItsMembers() {
    // given
    final String deletedTenantId = uniqueId("tenant");
    final String keptTenantId = uniqueId("tenant");
    final String user = uniqueId("user");
    tenantRepository.upsert(new TenantDto(deletedTenantId, "Analysts", null));
    tenantRepository.upsert(new TenantDto(keptTenantId, "Admins", null));
    tenantRepository.addMember(deletedTenantId, new TenantMemberDto(EntityType.USER, user));
    tenantRepository.addMember(keptTenantId, new TenantMemberDto(EntityType.USER, user));

    // when
    tenantRepository.delete(deletedTenantId);
    tenantRepository.delete(uniqueId("tenant"));

    // then
    assertThat(tenantRepository.get(deletedTenantId)).isEmpty();
    assertThat(tenantRepository.getMembers(deletedTenantId)).isEmpty();
    assertThat(tenantRepository.getMembers(keptTenantId))
        .containsExactly(new TenantMemberDto(EntityType.USER, user));
  }

  @Test
  void shouldReturnOnePageOfTenantsOrderedByTenantId() {
    // given
    final String prefix = uniqueId("tenant");
    tenantRepository.upsert(new TenantDto(prefix + "-c", "C", null));
    tenantRepository.upsert(new TenantDto(prefix + "-a", "A", null));
    tenantRepository.upsert(new TenantDto(prefix + "-b", "B", null));

    // when
    final var all = tenantRepository.search(new SearchQueryPage(0, 1000));
    final var first = tenantRepository.search(new SearchQueryPage(0, 1));

    // then
    assertThat(all.items())
        .extracting(TenantDto::tenantId)
        .filteredOn(id -> id.startsWith(prefix))
        .containsExactly(prefix + "-a", prefix + "-b", prefix + "-c");
    assertThat(all.page().totalItems()).isGreaterThanOrEqualTo(3);
    assertThat(first.items()).hasSize(1);
    assertThat(first.page().totalItems()).isEqualTo(all.page().totalItems());
  }

  @Test
  void shouldReturnOnePageOfTheMembersOfOneTypeOrderedByMemberId() {
    // given
    final String tenantId = uniqueId("tenant");
    tenantRepository.upsert(new TenantDto(tenantId, "Finance", null));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, "carol"));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, "alice"));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, "bob"));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.CLIENT, "alice"));

    // when
    final var page =
        tenantRepository.searchMembers(tenantId, EntityType.USER, new SearchQueryPage(1, 1));

    // then
    assertThat(page.items()).extracting(TenantMemberDto::memberId).containsExactly("bob");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  private static String uniqueId(final String prefix) {
    return prefix + "-" + UUID.randomUUID();
  }

  @Test
  void shouldReturnOnlyTheIdsOfTheMembersOfOneType() {
    // given
    final String tenantId = uniqueId("tenant");
    final String userId = uniqueId("user");
    tenantRepository.insertIfAbsent(new TenantDto(tenantId, "Analysts", "Can open Optimize"));
    tenantRepository.addMember(tenantId, new TenantMemberDto(EntityType.USER, userId));
    tenantRepository.addMember(
        tenantId, new TenantMemberDto(EntityType.MAPPING_RULE, uniqueId("mapping-rule")));

    // when
    final List<String> userIds = tenantRepository.getMemberIds(tenantId, EntityType.USER);

    // then
    assertThat(userIds).containsExactly(userId);
  }
}

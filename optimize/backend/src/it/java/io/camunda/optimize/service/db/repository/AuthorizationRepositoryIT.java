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
import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AuthorizationRepositoryIT extends AbstractBrokerlessZeebeCCSMIT {

  private AuthorizationDto userAliceOptimize;
  private AuthorizationDto userAliceAdmin;
  private AuthorizationDto roleAliceOptimize;
  private AuthorizationDto groupFinanceOptimize;

  private AuthorizationRepository authorizationRepository;

  @BeforeEach
  void setup() {
    authorizationRepository = embeddedOptimizeExtension.getBean(AuthorizationRepository.class);
  }

  @Test
  void shouldReadBackEveryAuthorizationField() {
    // given
    final AuthorizationDto authorization =
        new AuthorizationDto(
            uniqueId(),
            AuthorizationOwnerType.MAPPING_RULE,
            "finance-department",
            AuthorizationResourceType.COMPONENT,
            "optimize",
            Set.of(PermissionType.ACCESS, PermissionType.READ));

    // when
    authorizationRepository.upsert(authorization);

    // then
    assertThat(authorizationRepository.get(authorization.id())).contains(authorization);
    assertThat(
            authorizationRepository
                .search(null, null, List.of(), new SearchQueryPage(0, 100))
                .items())
        .containsExactly(authorization);
  }

  @Test
  void shouldReturnOnePageOrderedByIdWithTheTotalOfAllMatches() {
    // given
    final String prefix = uniqueId();
    final AuthorizationDto first = componentAccess(prefix + "-1", "optimize");
    final AuthorizationDto second = componentAccess(prefix + "-2", "optimize");
    final AuthorizationDto third = componentAccess(prefix + "-3", "optimize");
    authorizationRepository.upsert(third);
    authorizationRepository.upsert(first);
    authorizationRepository.upsert(second);

    // when
    final SearchQueryResult<AuthorizationDto> page =
        authorizationRepository.search(null, null, List.of(), new SearchQueryPage(1, 1));

    // then
    assertThat(page.items()).containsExactly(second);
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldSearchByOwnerIdWhateverTheOwnerType() {
    // given
    givenGrantsToSearch();

    // when
    final List<AuthorizationDto> grants = search(null, "alice", List.of());

    // then
    assertThat(grants)
        .containsExactlyInAnyOrder(userAliceOptimize, userAliceAdmin, roleAliceOptimize);
  }

  @Test
  void shouldSearchByEveryFilterAtOnce() {
    // given
    givenGrantsToSearch();

    // when
    final List<AuthorizationDto> grants =
        search(AuthorizationOwnerType.USER, "alice", List.of("optimize"));

    // then
    assertThat(grants).containsExactly(userAliceOptimize);
  }

  @Test
  void shouldReplaceAuthorizationOnUpsert() {
    // given
    final AuthorizationDto original = componentAccess(uniqueId(), "optimize");
    authorizationRepository.upsert(original);
    final AuthorizationDto changed = componentAccess(original.id(), "optimize-admin");

    // when
    authorizationRepository.upsert(changed);

    // then
    assertThat(
            authorizationRepository
                .search(null, null, List.of(), new SearchQueryPage(0, 100))
                .items())
        .containsExactly(changed);
  }

  @Test
  void shouldInsertOnlyWhenNoAuthorizationWithTheIdExists() {
    // given
    final AuthorizationDto first = componentAccess(uniqueId(), "optimize");

    // when
    final boolean firstInserted = authorizationRepository.insertIfAbsent(first);
    final boolean secondInserted =
        authorizationRepository.insertIfAbsent(componentAccess(first.id(), "optimize-admin"));

    // then the second insert leaves the first untouched
    assertThat(firstInserted).isTrue();
    assertThat(secondInserted).isFalse();
    assertThat(authorizationRepository.get(first.id())).contains(first);
  }

  @Test
  void shouldDeleteOnlyTheGivenAuthorization() {
    // given
    final AuthorizationDto deleted = componentAccess(uniqueId(), "optimize");
    final AuthorizationDto kept = componentAccess(uniqueId(), "optimize-admin");
    authorizationRepository.upsert(deleted);
    authorizationRepository.upsert(kept);

    // when
    authorizationRepository.delete(deleted.id());
    authorizationRepository.delete(uniqueId());

    // then
    assertThat(authorizationRepository.get(deleted.id())).isEmpty();
    assertThat(
            authorizationRepository
                .search(null, null, List.of(), new SearchQueryPage(0, 100))
                .items())
        .containsExactly(kept);
  }

  @Test
  void shouldReadOnlyTheGrantsOfTheGivenOwnersOnTheResourceType() {
    // given
    final AuthorizationDto userGrant = componentAccess(uniqueId(), "optimize");
    final AuthorizationDto roleGrant =
        grant(AuthorizationOwnerType.ROLE, "admin", AuthorizationResourceType.COMPONENT);
    final AuthorizationDto otherUserGrant =
        grant(AuthorizationOwnerType.USER, "other", AuthorizationResourceType.COMPONENT);
    final AuthorizationDto sameIdOtherOwnerType =
        grant(AuthorizationOwnerType.GROUP, "demo", AuthorizationResourceType.COMPONENT);
    final AuthorizationDto otherResourceType =
        grant(AuthorizationOwnerType.USER, "demo", AuthorizationResourceType.TENANT);
    for (final AuthorizationDto authorization :
        Set.of(userGrant, roleGrant, otherUserGrant, sameIdOtherOwnerType, otherResourceType)) {
      authorizationRepository.upsert(authorization);
    }

    // when
    final var grants =
        authorizationRepository.getByOwners(
            AuthorizationResourceType.COMPONENT,
            Map.of(
                AuthorizationOwnerType.USER, Set.of("demo"),
                AuthorizationOwnerType.ROLE, Set.of("admin"),
                AuthorizationOwnerType.MAPPING_RULE, Set.of()));

    // then
    assertThat(grants).containsExactlyInAnyOrder(userGrant, roleGrant);
  }

  @Test
  void shouldReadOnlyTheOwnersGrantsOnTheGivenResourceIds() {
    // given
    final AuthorizationDto optimize = componentAccess(uniqueId(), "optimize");
    final AuthorizationDto wildcard = componentAccess(uniqueId(), "*");
    final AuthorizationDto admin = componentAccess(uniqueId(), "optimize-admin");
    for (final AuthorizationDto authorization : Set.of(optimize, wildcard, admin)) {
      authorizationRepository.upsert(authorization);
    }

    // when
    final var grants =
        authorizationRepository.getByOwnersAndResourceIds(
            AuthorizationResourceType.COMPONENT,
            Map.of(AuthorizationOwnerType.USER, Set.of("demo")),
            List.of("optimize", "*"),
            PermissionType.ACCESS);

    // then
    assertThat(grants).containsExactlyInAnyOrder(optimize, wildcard);
  }

  @Test
  void shouldReadNoGrantsWithoutOwners() {
    // given
    authorizationRepository.upsert(componentAccess(uniqueId(), "optimize"));

    // when / then
    assertThat(authorizationRepository.getByOwners(AuthorizationResourceType.COMPONENT, Map.of()))
        .isEmpty();
  }

  @Test
  void shouldReadOnlyTheGrantsOfTheGivenComponents() {
    // given
    final var access = componentAccess(uniqueId(), "optimize");
    final var admin = componentAccess(uniqueId(), "optimize-admin");
    final var everything = componentAccess(uniqueId(), "*");
    final var other = componentAccess(uniqueId(), "operate");
    final var notAComponent =
        grant(AuthorizationOwnerType.USER, "demo", AuthorizationResourceType.ROLE);
    List.of(access, admin, everything, other, notAComponent)
        .forEach(authorizationRepository::upsert);

    // when
    final var grants =
        authorizationRepository.getByResourceIds(
            AuthorizationResourceType.COMPONENT,
            List.of("optimize-admin", "*"),
            PermissionType.ACCESS);

    // then
    assertThat(grants).containsExactlyInAnyOrder(admin, everything);
  }

  @Test
  void shouldReadNoGrantsWithoutResourceIds() {
    // given
    authorizationRepository.upsert(componentAccess(uniqueId(), "optimize"));

    // when / then
    assertThat(
            authorizationRepository.getByResourceIds(
                AuthorizationResourceType.COMPONENT, List.of(), PermissionType.ACCESS))
        .isEmpty();
  }

  private void givenGrantsToSearch() {
    userAliceOptimize = componentGrant(AuthorizationOwnerType.USER, "alice", "optimize");
    userAliceAdmin = componentGrant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    roleAliceOptimize = componentGrant(AuthorizationOwnerType.ROLE, "alice", "optimize");
    groupFinanceOptimize = componentGrant(AuthorizationOwnerType.GROUP, "finance", "optimize");
    List.of(userAliceOptimize, userAliceAdmin, roleAliceOptimize, groupFinanceOptimize)
        .forEach(authorizationRepository::upsert);
  }

  private List<AuthorizationDto> search(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final List<String> resourceIds) {
    return authorizationRepository
        .search(ownerType, ownerId, resourceIds, new SearchQueryPage(0, 100))
        .items();
  }

  private static AuthorizationDto componentGrant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String resourceId) {
    return new AuthorizationDto(
        uniqueId(),
        ownerType,
        ownerId,
        AuthorizationResourceType.COMPONENT,
        resourceId,
        Set.of(PermissionType.ACCESS));
  }

  private static AuthorizationDto grant(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final AuthorizationResourceType resourceType) {
    return new AuthorizationDto(
        uniqueId(), ownerType, ownerId, resourceType, "optimize", Set.of(PermissionType.ACCESS));
  }

  private static AuthorizationDto componentAccess(final String id, final String resourceId) {
    return new AuthorizationDto(
        id,
        AuthorizationOwnerType.USER,
        "demo",
        AuthorizationResourceType.COMPONENT,
        resourceId,
        Set.of(PermissionType.ACCESS));
  }

  private static String uniqueId() {
    return "authorization-" + UUID.randomUUID();
  }
}

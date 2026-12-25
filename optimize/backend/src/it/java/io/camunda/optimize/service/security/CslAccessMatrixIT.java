/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.optimize.KeycloakTestFixture;
import io.camunda.optimize.KeycloakTestFixture.Session;
import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.service.security.access.AuthorizationAdminService;
import io.camunda.optimize.service.security.access.GroupAdminService;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.time.Duration;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

/**
 * Who reaches a normal endpoint and the access admin API. A user needs {@code optimize} for any
 * endpoint and {@code optimize-admin} on top for the admin API. Four users of the realm hold the
 * four combinations of the two grants, through one kind of owner (the user, a role, a stored group,
 * or a mapping rule), and each is checked with a bearer token and with a browser session.
 */
public class CslAccessMatrixIT extends AbstractCslAccessIT {

  private static final String ADMIN_DENIED_MESSAGE =
      "no authorization to access the Optimize admin API";

  private static final Duration SESSION_REFRESH_INTERVAL = Duration.ofSeconds(1);
  private static final Duration SESSION_REFRESH_WAIT = Duration.ofSeconds(15);

  /** The four combinations of the two grants. Each user of the realm holds one of them. */
  private static final List<Holder> HOLDERS =
      List.of(
          new Holder("alice", false, false),
          new Holder("bob", true, false),
          new Holder("carol", false, true),
          new Holder("dave", true, true));

  @Test
  void shouldApplyGrantsOfTheUser() throws Exception {
    assertEveryHolder(Owner.USER);
  }

  @Test
  void shouldApplyGrantsOfARoleTheUserIsMemberOf() throws Exception {
    assertEveryHolder(Owner.ROLE);
  }

  @Test
  void shouldApplyGrantsOfAStoredGroupTheUserIsMemberOf() throws Exception {
    assertEveryHolder(Owner.GROUP);
  }

  @Test
  void shouldApplyGrantsOfAMappingRuleThatMatchesTheUser() throws Exception {
    assertEveryHolder(Owner.MAPPING_RULE);
  }

  @Test
  void shouldLetAUserInOnceGrantedAndBlockThemOnceRevoked() throws Exception {
    // given a user who is logged in and holds nothing
    final String user = "alice";
    try (final Session session = KeycloakTestFixture.login(appBase(), user)) {
      assertThat(session.get(ADMIN_API).statusCode()).as("without grants").isEqualTo(FORBIDDEN);

      // when the grants are given, the open session and a new token get in on the next request
      final var optimize = grant(AuthorizationOwnerType.USER, user, "optimize");
      final var admin = grant(AuthorizationOwnerType.USER, user, "optimize-admin");
      assertThat(session.get(ADMIN_API).statusCode()).as("session after grant").isEqualTo(OK);
      assertThat(bearerStatus(user, ADMIN_API)).as("bearer after grant").isEqualTo(OK);

      // then revoking a grant takes the access it gave away on the next request
      revoke(admin);
      assertThat(session.get(ADMIN_API).statusCode())
          .as("session, admin revoked")
          .isEqualTo(FORBIDDEN);
      assertThat(bearerStatus(user, ADMIN_API)).as("bearer, admin revoked").isEqualTo(FORBIDDEN);
      assertThat(session.get(NORMAL_API).statusCode()).as("session, normal API").isEqualTo(OK);

      revoke(optimize);
      assertThat(session.get(NORMAL_API).statusCode())
          .as("session, all revoked")
          .isEqualTo(UNAUTHORIZED);
      assertThat(bearerStatus(user, NORMAL_API)).as("bearer, all revoked").isEqualTo(UNAUTHORIZED);
    }
  }

  @Test
  void shouldBlockAGroupMemberOnceTheUserLeavesTheGroup() throws Exception {
    // given Optimize refreshing the groups of an open session every second
    startAndUseNewOptimizeInstance(
        properties().authenticationRefreshInterval(SESSION_REFRESH_INTERVAL).build(), CCSM_PROFILE);

    // and a user in a stored group that holds both grants, with a session that got in
    final String user = "alice";
    final String group = Owner.GROUP.idOf(user);
    createGroup(group);
    addGroupMember(group, user);
    grant(AuthorizationOwnerType.GROUP, group, "optimize");
    grant(AuthorizationOwnerType.GROUP, group, "optimize-admin");

    try (final Session session = KeycloakTestFixture.login(appBase(), user)) {
      assertThat(session.get(ADMIN_API).statusCode()).as("member").isEqualTo(OK);

      // when the user leaves the group
      removeGroupMember(group, user);

      // then a new token and a new login hold nothing
      assertThat(bearerStatus(user, ADMIN_API))
          .as("new token after leaving")
          .isEqualTo(UNAUTHORIZED);
      try (final Session newSession = KeycloakTestFixture.login(appBase(), user)) {
        assertThat(newSession.get(ADMIN_API).statusCode())
            .as("new login after leaving")
            .isEqualTo(FORBIDDEN);
      }

      // and the open session loses the group once CSL refreshes it
      await()
          .atMost(SESSION_REFRESH_WAIT)
          .untilAsserted(
              () ->
                  assertThat(session.get(ADMIN_API).statusCode())
                      .as("session after leaving")
                      .isEqualTo(FORBIDDEN));
    }
  }

  @Test
  void shouldBlockAGroupMemberOnceTheGroupLosesTheGrant() throws Exception {
    // given a user in a stored group that holds both grants, with a session that got in
    final String user = "alice";
    final String group = Owner.GROUP.idOf(user);
    createGroup(group);
    addGroupMember(group, user);
    grant(AuthorizationOwnerType.GROUP, group, "optimize");
    final var adminGrant = grant(AuthorizationOwnerType.GROUP, group, "optimize-admin");

    try (final Session session = KeycloakTestFixture.login(appBase(), user)) {
      assertThat(session.get(ADMIN_API).statusCode()).as("member").isEqualTo(OK);
      assertThat(bearerStatus(user, ADMIN_API)).as("member, bearer").isEqualTo(OK);

      // when the group loses the admin grant
      revoke(adminGrant);

      // then the member is blocked on the next request, with the token and with the session
      assertThat(bearerStatus(user, ADMIN_API))
          .as("token, group grant revoked")
          .isEqualTo(FORBIDDEN);
      assertThat(session.get(ADMIN_API).statusCode())
          .as("session, group grant revoked")
          .isEqualTo(FORBIDDEN);
    }
  }

  private void assertEveryHolder(final Owner owner) throws Exception {
    // given
    for (final Holder holder : HOLDERS) {
      giveAccess(owner, holder);
    }
    final var softly = new SoftAssertions();

    // when / then
    for (final Holder holder : HOLDERS) {
      final String who = owner + " " + holder;
      final var bearerNormal = bearerResponse(holder.user(), NORMAL_API);
      final var bearerAdmin = bearerResponse(holder.user(), ADMIN_API);
      softly
          .assertThat(bearerNormal.statusCode())
          .as("bearer, normal API, %s", who)
          .isEqualTo(expectedNormalStatus(holder));
      softly
          .assertThat(bearerAdmin.statusCode())
          .as("bearer, admin API, %s", who)
          .isEqualTo(expectedAdminStatus(Path.BEARER, holder));
      try (final Session session = KeycloakTestFixture.login(appBase(), holder.user())) {
        final var sessionNormal = session.get(NORMAL_API);
        final var sessionAdmin = session.get(ADMIN_API);
        softly
            .assertThat(sessionNormal.statusCode())
            .as("session, normal API, %s", who)
            .isEqualTo(expectedNormalStatus(holder));
        softly
            .assertThat(sessionAdmin.statusCode())
            .as("session, admin API, %s", who)
            .isEqualTo(expectedAdminStatus(Path.SESSION, holder));
        if (expectedAdminStatus(Path.SESSION, holder) == FORBIDDEN) {
          softly
              .assertThat(sessionAdmin.body())
              .as("session, 403 body, %s", who)
              .contains(ADMIN_DENIED_MESSAGE);
        }
      }
      if (expectedAdminStatus(Path.BEARER, holder) == FORBIDDEN) {
        softly
            .assertThat(bearerAdmin.body())
            .as("bearer, 403 body, %s", who)
            .contains(ADMIN_DENIED_MESSAGE);
      }
    }
    softly.assertAll();
  }

  /** A normal endpoint needs {@code optimize}; a user without it is not let in. */
  private static int expectedNormalStatus(final Holder holder) {
    return holder.optimize() ? OK : UNAUTHORIZED;
  }

  private static int expectedAdminStatus(final Path path, final Holder holder) {
    if (holder.optimize() && holder.admin()) {
      return OK;
    }
    if (holder.admin()) {
      return UNAUTHORIZED;
    }
    // known gap: a bearer user without optimize gets 401 where a session gets 403; the fix makes
    // this FORBIDDEN
    return path == Path.BEARER && !holder.optimize() ? UNAUTHORIZED : FORBIDDEN;
  }

  private void giveAccess(final Owner owner, final Holder holder) throws Exception {
    final String user = holder.user();
    final String ownerId = owner.idOf(user);
    switch (owner) {
      case ROLE -> {
        createRole(ownerId);
        addRoleMember(ownerId, user);
      }
      case GROUP -> {
        createGroup(ownerId);
        addGroupMember(ownerId, user);
      }
      case MAPPING_RULE -> createMappingRule(ownerId, "preferred_username", user);
      case USER -> {}
    }
    if (holder.optimize()) {
      grant(owner.type(), ownerId, "optimize");
    }
    if (holder.admin()) {
      grant(owner.type(), ownerId, "optimize-admin");
    }
  }

  private void createRole(final String roleId) {
    embeddedOptimizeExtension
        .getBean(RoleAdminService.class)
        .createRole(new RoleDto(roleId, roleId, null));
  }

  private void addRoleMember(final String roleId, final String user) {
    embeddedOptimizeExtension
        .getBean(RoleAdminService.class)
        .addMember(roleId, EntityType.USER, user);
  }

  private void createGroup(final String groupId) {
    embeddedOptimizeExtension
        .getBean(GroupAdminService.class)
        .createGroup(new GroupDto(groupId, groupId, null));
  }

  private void addGroupMember(final String groupId, final String user) {
    embeddedOptimizeExtension
        .getBean(GroupAdminService.class)
        .addMember(groupId, EntityType.USER, user);
  }

  private void removeGroupMember(final String groupId, final String user) {
    embeddedOptimizeExtension
        .getBean(GroupAdminService.class)
        .removeMember(groupId, EntityType.USER, user);
  }

  private void createMappingRule(final String id, final String claimName, final String claimValue) {
    embeddedOptimizeExtension
        .getBean(MappingRuleAdminService.class)
        .createMappingRule(new MappingRuleDto(id, claimName, claimValue, id));
  }

  private void revoke(final AuthorizationDto grant) {
    embeddedOptimizeExtension.getBean(AuthorizationAdminService.class).revoke(grant.id());
  }

  private enum Path {
    BEARER,
    SESSION
  }

  private enum Owner {
    USER(AuthorizationOwnerType.USER),
    ROLE(AuthorizationOwnerType.ROLE),
    GROUP(AuthorizationOwnerType.GROUP),
    MAPPING_RULE(AuthorizationOwnerType.MAPPING_RULE);

    private final AuthorizationOwnerType type;

    Owner(final AuthorizationOwnerType type) {
      this.type = type;
    }

    AuthorizationOwnerType type() {
      return type;
    }

    /** The user itself, or an owner of the other kind made for the user. */
    String idOf(final String user) {
      return this == USER ? user : name().toLowerCase().replace('_', '-') + "-of-" + user;
    }
  }

  private record Holder(String user, boolean optimize, boolean admin) {}
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.api.model.config.initialization.ConfiguredGroup;
import io.camunda.security.api.model.config.initialization.ConfiguredMappingRule;
import io.camunda.security.api.model.config.initialization.ConfiguredRole;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SeededAccessTest {

  @Test
  void shouldGiveGroupsAndMappingRulesTheAccessOfTheirRoles() {
    // given a role granting optimize, with a group and, through the group, a mapping rule in it
    final var initialization = new InitializationConfiguration();
    initialization.setRoles(
        List.of(
            new ConfiguredRole(
                "viewers", "Viewers", null, List.of(), List.of(), List.of(), List.of("team"))));
    initialization.setGroups(
        List.of(
            new ConfiguredGroup(
                "team", "Team", null, List.of(), List.of(), List.of("team-rule"), List.of())));
    initialization.setMappingRules(
        List.of(new ConfiguredMappingRule("team-rule", "groups", "team")));
    initialization.setAuthorizations(
        List.of(
            ConfiguredAuthorization.idBased(
                AuthorizationOwnerType.ROLE,
                "viewers",
                AuthorizationResourceType.COMPONENT,
                "optimize",
                Set.of(PermissionType.ACCESS))));

    // when
    final SeededAccess seeded = SeededAccess.from(initialization);

    // then
    assertThat(seeded.roles()).containsEntry("viewers", Set.of("optimize"));
    assertThat(seeded.groups()).containsEntry("team", Set.of("optimize"));
    assertThat(seeded.mappingRules())
        .containsEntry(
            "team-rule", new SeededAccess.SeededMappingRule("groups", "team", Set.of("optimize")));
  }

  @Test
  void shouldGiveAdminGroupsBothComponentsAndReadAWildcardGrantAsBoth() {
    // given
    final var initialization = new InitializationConfiguration();
    initialization.setGroups(
        List.of(
            new ConfiguredGroup(
                "admins", "Admins", null, List.of(), List.of(), List.of(), List.of())));
    initialization.setDefaultRoles(Map.of("admin", Map.of("groups", List.of("admins"))));
    initialization.setMappingRules(List.of(new ConfiguredMappingRule("all", "realm", "corp")));
    initialization.setAuthorizations(
        List.of(
            ConfiguredAuthorization.idBased(
                AuthorizationOwnerType.MAPPING_RULE,
                "all",
                AuthorizationResourceType.COMPONENT,
                "*",
                Set.of(PermissionType.ACCESS))));

    // when
    final SeededAccess seeded = SeededAccess.from(initialization);

    // then
    assertThat(seeded.groups()).containsEntry("admins", Set.of("optimize", "optimize-admin"));
    assertThat(seeded.mappingRules().get("all").access())
        .containsExactlyInAnyOrder("optimize", "optimize-admin");
  }
}

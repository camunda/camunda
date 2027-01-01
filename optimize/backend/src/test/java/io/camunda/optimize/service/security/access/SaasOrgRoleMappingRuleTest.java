/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.security.core.auth.MappingRuleMatcher;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SaasOrgRoleMappingRuleTest {

  // shaped like a SaaS token: one entry per organization the user belongs to, each with its own
  // roles
  private static final Map<String, Object> CLAIMS =
      Map.of(
          "https://camunda.com/orgs",
          List.of(
              Map.of("id", "org-admin", "roles", List.of("admin")),
              Map.of("id", "org-owner", "roles", List.of("owner")),
              Map.of("id", "org-analyst", "roles", List.of("developer", "analyst")),
              Map.of("id", "org-developer", "roles", List.of("developer"))));

  @ParameterizedTest
  @CsvSource({
    "org-admin, admin-role-mapping-rule",
    "org-owner, owner-role-mapping-rule",
    "org-analyst, analyst-role-mapping-rule",
    "org-developer, ''",
  })
  void shouldMatchOnlyTheRolesOfTheConfiguredOrganization(
      final String organizationId, final String expectedRuleId) {
    // given
    final var claimName =
        "$['https://camunda.com/orgs'][?(@.id == '%s')]['roles'][*]".formatted(organizationId);
    final var rules =
        Stream.of(
            new MappingRuleDto("owner-role-mapping-rule", claimName, "owner", "owner"),
            new MappingRuleDto("admin-role-mapping-rule", claimName, "admin", "admin"),
            new MappingRuleDto("analyst-role-mapping-rule", claimName, "analyst", "analyst"),
            new MappingRuleDto(
                "support-agent-role-mapping-rule", claimName, "supportagent", "supportagent"));

    // when
    final var matched =
        MappingRuleMatcher.matchingRules(rules, CLAIMS).map(MappingRuleDto::mappingRuleId).toList();

    // then
    assertThat(matched)
        .containsExactlyElementsOf(expectedRuleId.isEmpty() ? List.of() : List.of(expectedRuleId));
  }
}

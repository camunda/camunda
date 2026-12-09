/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.group;

import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import io.camunda.security.configuration.ProvidersConfiguration;
import io.camunda.security.entity.AuthenticationMethod;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

/**
 * With one OIDC provider that has a groups claim and one that does not, a group ID can be assigned
 * to a role or tenant without a Camunda group, because the groups of the claim come from the token.
 * Creating a group with that ID keeps the assignments, as the engine can't tell them from leftovers
 * of a deleted group.
 */
public class GroupCreateInMixedGroupsModeTest {

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withSecurityConfig(
              cfg -> {
                final var authentication = cfg.getAuthentication();
                authentication.setMethod(AuthenticationMethod.OIDC);
                final var providers = new ProvidersConfiguration();
                providers.setOidc(
                    Map.of("keycloak", provider("groups"), "partner", provider(null)));
                authentication.setProviders(providers);
              });

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldKeepTheRoleAssignmentOfAClaimedGroupWhenTheGroupIsCreated() {
    // given a role assigned to a group from the token, which has no Camunda group
    final var groupId = Strings.newRandomValidIdentityId();
    final var roleId = Strings.newRandomValidIdentityId();
    engine.role().newRole(roleId).create();
    engine.role().addEntity(roleId).withEntityId(groupId).withEntityType(EntityType.GROUP).add();

    // when
    engine.group().newGroup(groupId).withName("group").create();

    // then the assignment is kept, so assigning it again is rejected
    final var rejection =
        engine
            .role()
            .addEntity(roleId)
            .withEntityId(groupId)
            .withEntityType(EntityType.GROUP)
            .expectRejection()
            .add();
    Assertions.assertThat(rejection).hasRejectionType(RejectionType.ALREADY_EXISTS);
  }

  @Test
  public void shouldKeepTheTenantAssignmentOfAClaimedGroupWhenTheGroupIsCreated() {
    // given a tenant assigned to a group from the token, which has no Camunda group
    final var groupId = Strings.newRandomValidIdentityId();
    final var tenantId = Strings.newRandomValidIdentityId();
    engine.tenant().newTenant().withTenantId(tenantId).withName("tenant").create();
    engine
        .tenant()
        .addEntity(tenantId)
        .withEntityId(groupId)
        .withEntityType(EntityType.GROUP)
        .add();

    // when
    engine.group().newGroup(groupId).withName("group").create();

    // then the assignment is kept, so assigning it again is rejected
    final var rejection =
        engine
            .tenant()
            .addEntity(tenantId)
            .withEntityId(groupId)
            .withEntityType(EntityType.GROUP)
            .expectRejection()
            .add();
    Assertions.assertThat(rejection).hasRejectionType(RejectionType.ALREADY_EXISTS);
  }

  private static OidcAuthenticationConfiguration provider(final String groupsClaim) {
    final var provider = new OidcAuthenticationConfiguration();
    provider.setClientId("client");
    provider.setIssuerUri("https://" + UUID.randomUUID() + ".example.com");
    if (groupsClaim != null) {
      provider.setGroupsClaim(groupsClaim);
    }
    return provider;
  }
}

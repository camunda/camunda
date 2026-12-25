/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.group;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.api.model.config.oidc.OidcConfiguration;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

/**
 * With one OIDC provider that has a groups claim and one that does not, creating a group keeps the
 * assignments of a group with the same ID on every partition, not only on the one that received the
 * command.
 */
public class GroupCreateInMixedGroupsModeMultiPartitionTest {

  private static final int PARTITION_COUNT = 2;

  @Rule
  public final EngineRule engine =
      EngineRule.multiplePartition(PARTITION_COUNT)
          .withSecurityConfig(
              cfg -> {
                final var authentication = cfg.getAuthentication();
                authentication.setMethod(AuthenticationMethod.OIDC);
                authentication.getProviders().getOidc().put("keycloak", provider("groups"));
                authentication.getProviders().getOidc().put("partner", provider(null));
              });

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldKeepTheAssignmentsOfAClaimedGroupOnEveryPartitionWhenTheGroupIsCreated() {
    // given a role and a tenant assigned to a group from the token, which has no Camunda group
    final var groupId = Strings.newRandomValidIdentityId();
    final var roleId = Strings.newRandomValidIdentityId();
    final var tenantId = Strings.newRandomValidIdentityId();
    engine.role().newRole(roleId).create();
    engine.role().addEntity(roleId).withEntityId(groupId).withEntityType(EntityType.GROUP).add();
    engine.tenant().newTenant().withTenantId(tenantId).withName("tenant").create();
    engine
        .tenant()
        .addEntity(tenantId)
        .withEntityId(groupId)
        .withEntityType(EntityType.GROUP)
        .add();

    // when
    engine.group().newGroup(groupId).withName("group").create();

    // then the group is created on every partition, and no partition removed an assignment
    assertThat(
            RecordingExporter.records()
                .limit(
                    record ->
                        record.getPartitionId() == PARTITION_COUNT
                            && record.getIntent() == GroupIntent.CREATED)
                .filter(
                    record ->
                        record.getIntent() == RoleIntent.ENTITY_REMOVED
                            || record.getIntent() == TenantIntent.ENTITY_REMOVED))
        .isEmpty();
  }

  private static OidcConfiguration provider(final String groupsClaim) {
    final var provider = new OidcConfiguration();
    provider.setClientId("client");
    provider.setIssuerUri("https://" + UUID.randomUUID() + ".example.com");
    if (groupsClaim != null) {
      provider.setGroupsClaim(groupsClaim);
    }
    return provider;
  }
}

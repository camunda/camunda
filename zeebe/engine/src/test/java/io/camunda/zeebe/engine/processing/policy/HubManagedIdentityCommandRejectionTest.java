/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterTestWatcherMode;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.IdentitySetupRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.MappingRuleRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.group.GroupRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.impl.record.value.user.UserRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.IdentitySetupIntent;
import io.camunda.zeebe.protocol.record.intent.MappingRuleIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

/**
 * Every identity command that is not part of a policy update is rejected on a hub-managed physical
 * tenant, before it changes anything.
 */
@RunWith(Parameterized.class)
public final class HubManagedIdentityCommandRejectionTest {

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withEngineConfig(config -> config.setHubManaged(true).setHubTarget("hub-target"))
          .withResetRecordingExporterTestWatcherMode(
              ResetRecordingExporterTestWatcherMode.ONLY_BEFORE_AND_AFTER_ALL_TESTS);

  private static final String NOT_FROM_HUB =
      "Expected command %s.%s to be part of a policy update from Hub, as Hub manages the identity"
          + " data of this physical tenant, but it is not";
  private static final String USER_FROM_IDENTITY_PROVIDER =
      "Expected to process command %s.%s, but the users of a hub-managed physical tenant come from"
          + " its identity provider";

  @Parameter(0)
  public String name;

  @Parameter(1)
  public Supplier<RecordToWrite> command;

  @Parameter(2)
  public String expectedReason;

  @Parameters(name = "{0}")
  public static List<Object[]> commands() {
    return List.of(
        hub(TenantIntent.CREATE, () -> command().tenant(TenantIntent.CREATE, tenant())),
        hub(TenantIntent.UPDATE, () -> command().tenant(TenantIntent.UPDATE, tenant())),
        hub(TenantIntent.DELETE, () -> command().tenant(TenantIntent.DELETE, tenant())),
        hub(TenantIntent.ADD_ENTITY, () -> command().tenant(TenantIntent.ADD_ENTITY, tenant())),
        hub(
            TenantIntent.REMOVE_ENTITY,
            () -> command().tenant(TenantIntent.REMOVE_ENTITY, tenant())),
        hub(RoleIntent.CREATE, () -> command().role(RoleIntent.CREATE, role())),
        hub(RoleIntent.UPDATE, () -> command().role(RoleIntent.UPDATE, role())),
        hub(RoleIntent.DELETE, () -> command().role(RoleIntent.DELETE, role())),
        hub(RoleIntent.ADD_ENTITY, () -> command().role(RoleIntent.ADD_ENTITY, role())),
        hub(RoleIntent.REMOVE_ENTITY, () -> command().role(RoleIntent.REMOVE_ENTITY, role())),
        hub(GroupIntent.CREATE, () -> command().group(GroupIntent.CREATE, group())),
        hub(GroupIntent.UPDATE, () -> command().group(GroupIntent.UPDATE, group())),
        hub(GroupIntent.DELETE, () -> command().group(GroupIntent.DELETE, group())),
        hub(GroupIntent.ADD_ENTITY, () -> command().group(GroupIntent.ADD_ENTITY, group())),
        hub(GroupIntent.REMOVE_ENTITY, () -> command().group(GroupIntent.REMOVE_ENTITY, group())),
        hub(
            MappingRuleIntent.CREATE,
            () -> command().mappingRule(MappingRuleIntent.CREATE, mappingRule())),
        hub(
            MappingRuleIntent.UPDATE,
            () -> command().mappingRule(MappingRuleIntent.UPDATE, mappingRule())),
        hub(
            MappingRuleIntent.DELETE,
            () -> command().mappingRule(MappingRuleIntent.DELETE, mappingRule())),
        hub(
            AuthorizationIntent.CREATE,
            () -> command().authorization(AuthorizationIntent.CREATE, authorization())),
        hub(
            AuthorizationIntent.UPDATE,
            () -> command().authorization(AuthorizationIntent.UPDATE, authorization())),
        hub(
            AuthorizationIntent.DELETE,
            () -> command().authorization(AuthorizationIntent.DELETE, authorization())),
        hub(
            IdentitySetupIntent.INITIALIZE,
            () ->
                command()
                    .identitySetup(
                        IdentitySetupIntent.INITIALIZE,
                        new IdentitySetupRecord().setDefaultTenant(tenant()))),
        user(UserIntent.CREATE, () -> command().user(UserIntent.CREATE, user())),
        user(UserIntent.UPDATE, () -> command().user(UserIntent.UPDATE, user())),
        user(UserIntent.DELETE, () -> command().user(UserIntent.DELETE, user())),
        user(
            UserIntent.CREATE_INITIAL_ADMIN,
            () -> command().user(UserIntent.CREATE_INITIAL_ADMIN, user())));
  }

  @Test
  public void shouldRejectAnIdentityCommandThatIsNotPartOfAPolicyUpdate() {
    // when
    final long commandPosition = ENGINE.writeRecords(command.get());

    // then
    final Record<?> rejection =
        RecordingExporter.records()
            .onlyCommandRejections()
            .withSourceRecordPosition(commandPosition)
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.FORBIDDEN);
    assertThat(rejection.getRejectionReason())
        .isEqualTo(expectedReason.formatted(rejection.getValueType(), rejection.getIntent()));
    // the partition processes commands in order, so every record of the rejected command comes
    // before the rejection of a command written after it
    final long markerPosition = ENGINE.writeRecords(command().role(RoleIntent.CREATE, role()));
    assertThat(
            RecordingExporter.records()
                .limit(
                    record ->
                        record.getRecordType() == RecordType.COMMAND_REJECTION
                            && record.getSourceRecordPosition() == markerPosition)
                .filter(record -> record.getRecordType() == RecordType.EVENT)
                .filter(record -> record.getSourceRecordPosition() == commandPosition))
        .describedAs("events written for the rejected command")
        .isEmpty();
  }

  private static Object[] hub(final Enum<?> intent, final Supplier<RecordToWrite> commandSupplier) {
    return new Object[] {name(intent), commandSupplier, NOT_FROM_HUB};
  }

  private static Object[] user(
      final Enum<?> intent, final Supplier<RecordToWrite> commandSupplier) {
    return new Object[] {name(intent), commandSupplier, USER_FROM_IDENTITY_PROVIDER};
  }

  private static String name(final Enum<?> intent) {
    return intent.getDeclaringClass().getSimpleName() + "." + intent.name();
  }

  /** A command that no client request and no policy update wrote, on its own partition. */
  private static RecordToWrite command() {
    return RecordToWrite.command().key(-1);
  }

  private static TenantRecord tenant() {
    return new TenantRecord().setTenantId(uid("tenant")).setName("tenant");
  }

  private static RoleRecord role() {
    return new RoleRecord().setRoleId(uid("role")).setName("role");
  }

  private static GroupRecord group() {
    return new GroupRecord().setGroupId(uid("group")).setName("group");
  }

  private static MappingRuleRecord mappingRule() {
    return new MappingRuleRecord()
        .setMappingRuleId(uid("mapping-rule"))
        .setName("mapping rule")
        .setClaimName("claim")
        .setClaimValue("value");
  }

  private static AuthorizationRecord authorization() {
    return new AuthorizationRecord()
        .setOwnerType(AuthorizationOwnerType.ROLE)
        .setOwnerId(uid("role"))
        .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
        .setResourceMatcher(AuthorizationResourceMatcher.ID)
        .setResourceId(uid("process"))
        .setPermissionTypes(Set.of(PermissionType.READ_PROCESS_DEFINITION));
  }

  private static UserRecord user() {
    return new UserRecord()
        .setUsername(uid("user"))
        .setName("user")
        .setEmail("user@example.com")
        .setPassword("password");
  }

  private static String uid(final String prefix) {
    return prefix + "-" + Strings.newRandomValidIdentityId();
  }
}

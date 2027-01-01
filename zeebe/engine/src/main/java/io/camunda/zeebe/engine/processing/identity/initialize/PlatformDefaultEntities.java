/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.identity.initialize;

import static io.camunda.zeebe.engine.processing.identity.authorization.property.UserTaskAuthorizationProperties.PROP_ASSIGNEE;
import static io.camunda.zeebe.engine.processing.identity.authorization.property.UserTaskAuthorizationProperties.PROP_CANDIDATE_GROUPS;
import static io.camunda.zeebe.engine.processing.identity.authorization.property.UserTaskAuthorizationProperties.PROP_CANDIDATE_USERS;
import static io.camunda.zeebe.protocol.record.value.AuthorizationScope.WILDCARD;

import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.IdentitySetupRecord;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.tenant.TenantRecord;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.DefaultRole;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class PlatformDefaultEntities {

  public static final String DEFAULT_TENANT_ID = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
  public static final String DEFAULT_TENANT_NAME = "Default";

  static void setupDefaultTenant(final IdentitySetupRecord setupRecord) {
    setupRecord.setDefaultTenant(
        new TenantRecord().setTenantId(DEFAULT_TENANT_ID).setName(DEFAULT_TENANT_NAME));
  }

  public static void setupDefaultRoles(final IdentitySetupRecord setupRecord) {
    setupReadOnlyAdminRole(setupRecord);
    setupAdminRole(setupRecord);
    setupRpaRole(setupRecord);
    setupConnectorsRole(setupRecord);
    setupAppIntegrationsRole(setupRecord);
    setupTaskWorkerRole(setupRecord);
  }

  static List<RoleRecord> setupRoleMemberships(
      final Map<String, Map<String, Collection<String>>> defaultRoles) {

    final List<RoleRecord> roleRecords = new ArrayList<>();
    // this is not using an immutable stream/map/toList approach by trail and choice,
    // as iterating maps through streams required using EntrySets and is much less readable.
    defaultRoles.forEach(
        (defaultRole, groupedMembers) ->
            groupedMembers.forEach(
                (memberType, members) ->
                    members.stream()
                        .map(
                            entityId ->
                                new RoleRecord()
                                    .setRoleId(defaultRole)
                                    .setEntityType(getEntityType(memberType))
                                    .setEntityId(entityId))
                        .forEach(roleRecords::add)));

    return roleRecords;
  }

  private static void setupReadOnlyAdminRole(final IdentitySetupRecord setupRecord) {
    final var readOnlyAdminRoleId = "readonly-admin";
    setupRecord.addRole(new RoleRecord().setRoleId(readOnlyAdminRoleId).setName("Readonly Admin"));

    for (final var resourceType : AuthorizationResourceType.values()) {
      if (resourceType == AuthorizationResourceType.UNSPECIFIED) {
        // We shouldn't add empty permissions for an unspecified resource type
        continue;
      }

      final var readBasedPermissions =
          resourceType.getSupportedPermissionTypes().stream()
              .filter(PermissionType::isReadPermission)
              .collect(Collectors.toSet());
      if (!readBasedPermissions.isEmpty()) {
        setupRecord.addAuthorization(
            new AuthorizationRecord()
                .setOwnerType(AuthorizationOwnerType.ROLE)
                .setOwnerId(readOnlyAdminRoleId)
                .setResourceType(resourceType)
                .setResourceMatcher(WILDCARD.getMatcher())
                .setResourceId(WILDCARD.getResourceId())
                .setPermissionTypes(readBasedPermissions));
      }
    }
  }

  private static void setupAdminRole(final IdentitySetupRecord setupRecord) {
    final var adminRoleId = DefaultRole.ADMIN.getId();
    setupRecord.addRole(new RoleRecord().setRoleId(adminRoleId).setName("Admin"));
    for (final var resourceType : AuthorizationResourceType.values()) {
      if (resourceType == AuthorizationResourceType.UNSPECIFIED) {
        // We shouldn't add empty permissions for an unspecified resource type
        continue;
      }

      setupRecord.addAuthorization(
          new AuthorizationRecord()
              .setOwnerType(AuthorizationOwnerType.ROLE)
              .setOwnerId(adminRoleId)
              .setResourceType(resourceType)
              .setResourceMatcher(WILDCARD.getMatcher())
              .setResourceId(WILDCARD.getResourceId())
              .setPermissionTypes(adminPermissionTypes(resourceType)));
    }
    setupRecord.addTenantMember(
        new TenantRecord()
            .setTenantId(DEFAULT_TENANT_ID)
            .setEntityType(EntityType.ROLE)
            .setEntityId(adminRoleId));
  }

  /**
   * CALL_PROCESSES is granted to a calling process definition, never to a role. Keeping it off the
   * admin role also keeps it out of exported authorizations, which the security library cannot map
   * yet (POC #74577).
   */
  private static Set<PermissionType> adminPermissionTypes(
      final AuthorizationResourceType resourceType) {
    final var permissionTypes = EnumSet.noneOf(PermissionType.class);
    permissionTypes.addAll(resourceType.getSupportedPermissionTypes());
    permissionTypes.remove(PermissionType.CALL_PROCESSES);
    return permissionTypes;
  }

  private static void setupConnectorsRole(final IdentitySetupRecord setupRecord) {
    final var connectorsRoleId = DefaultRole.CONNECTORS.getId();
    setupRecord.addRole(new RoleRecord().setRoleId(connectorsRoleId).setName("Connectors"));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(
                Set.of(
                    PermissionType.READ_PROCESS_INSTANCE,
                    PermissionType.READ_PROCESS_DEFINITION,
                    PermissionType.CREATE_PROCESS_INSTANCE,
                    PermissionType.UPDATE_PROCESS_INSTANCE)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.MESSAGE)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.CREATE)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.DOCUMENT)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(
                Set.of(PermissionType.CREATE, PermissionType.READ, PermissionType.DELETE)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.CLUSTER_VARIABLE)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.READ)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.EXPRESSION)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.EVALUATE)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.SECRET)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.REVEAL)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.PROBE)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.ANSWER)));
    // The managed-script connector reads the script linked to its task through the resource API.
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(connectorsRoleId)
            .setResourceType(AuthorizationResourceType.RESOURCE)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.READ)));
    setupRecord.addTenantMember(
        new TenantRecord()
            .setTenantId(DEFAULT_TENANT_ID)
            .setEntityType(EntityType.ROLE)
            .setEntityId(connectorsRoleId));
  }

  private static void setupAppIntegrationsRole(final IdentitySetupRecord setupRecord) {
    final var appIntegrationsRoleId = DefaultRole.APP_INTEGRATIONS.getId();
    setupRecord.addRole(
        new RoleRecord().setRoleId(appIntegrationsRoleId).setName("App Integrations"));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(appIntegrationsRoleId)
            .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(
                Set.of(
                    PermissionType.READ_PROCESS_DEFINITION,
                    PermissionType.CREATE_PROCESS_INSTANCE,
                    PermissionType.READ_PROCESS_INSTANCE,
                    PermissionType.UPDATE_PROCESS_INSTANCE,
                    PermissionType.READ_USER_TASK,
                    PermissionType.UPDATE_USER_TASK)));
    setupRecord.addAuthorization(
        new AuthorizationRecord()
            .setOwnerType(AuthorizationOwnerType.ROLE)
            .setOwnerId(appIntegrationsRoleId)
            .setResourceType(AuthorizationResourceType.DOCUMENT)
            .setResourceMatcher(WILDCARD.getMatcher())
            .setResourceId(WILDCARD.getResourceId())
            .setPermissionTypes(Set.of(PermissionType.CREATE)));
    setupRecord.addTenantMember(
        new TenantRecord()
            .setTenantId(DEFAULT_TENANT_ID)
            .setEntityType(EntityType.ROLE)
            .setEntityId(appIntegrationsRoleId));
  }

  private static void setupRpaRole(final IdentitySetupRecord setupRecord) {
    final var rpaRoleId = DefaultRole.RPA.getId();
    setupRecord
        .addRole(new RoleRecord().setRoleId(rpaRoleId).setName("RPA"))
        .addAuthorization(
            new AuthorizationRecord()
                .setOwnerId(rpaRoleId)
                .setOwnerType(AuthorizationOwnerType.ROLE)
                .setResourceType(AuthorizationResourceType.RESOURCE)
                .setResourceMatcher(WILDCARD.getMatcher())
                .setResourceId(WILDCARD.getResourceId())
                .setPermissionTypes(Set.of(PermissionType.READ)))
        .addAuthorization(
            new AuthorizationRecord()
                .setOwnerId(rpaRoleId)
                .setOwnerType(AuthorizationOwnerType.ROLE)
                .setResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
                .setResourceMatcher(WILDCARD.getMatcher())
                .setResourceId(WILDCARD.getResourceId())
                .setPermissionTypes(Set.of(PermissionType.UPDATE_PROCESS_INSTANCE)))
        .addTenantMember(
            new TenantRecord()
                .setTenantId(DEFAULT_TENANT_ID)
                .setEntityType(EntityType.ROLE)
                .setEntityId(rpaRoleId));
  }

  private static void setupTaskWorkerRole(final IdentitySetupRecord setupRecord) {
    final var taskWorkerRoleId = DefaultRole.TASK_WORKER.getId();
    setupRecord.addRole(new RoleRecord().setRoleId(taskWorkerRoleId).setName("Task Worker"));
    Stream.of(PROP_ASSIGNEE, PROP_CANDIDATE_USERS, PROP_CANDIDATE_GROUPS)
        .forEach(
            propertyName ->
                setupRecord.addAuthorization(
                    new AuthorizationRecord()
                        .setOwnerId(taskWorkerRoleId)
                        .setOwnerType(AuthorizationOwnerType.ROLE)
                        .setResourceType(AuthorizationResourceType.USER_TASK)
                        .setResourceMatcher(AuthorizationResourceMatcher.PROPERTY)
                        .setResourcePropertyName(propertyName)
                        .setPermissionTypes(
                            Set.of(
                                PermissionType.READ,
                                PermissionType.CLAIM,
                                PermissionType.COMPLETE))));
    setupRecord.addTenantMember(
        new TenantRecord()
            .setTenantId(DEFAULT_TENANT_ID)
            .setEntityType(EntityType.ROLE)
            .setEntityId(taskWorkerRoleId));
  }

  private static EntityType getEntityType(final String key) {
    return switch (key.toLowerCase()) {
      case "users" -> EntityType.USER;
      case "clients" -> EntityType.CLIENT;
      // when using config via env variables,
      // spring will convert MAPPING_RULES to mapping.rules
      case "mappingrules", "mapping-rules", "mapping.rules" -> EntityType.MAPPING_RULE;
      case "groups" -> EntityType.GROUP;
      case "roles" -> EntityType.ROLE;
      default ->
          throw new IllegalStateException(
              "Unexpected entity type for role membership: %s".formatted(key));
    };
  }
}

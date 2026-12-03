/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.api.model.config.initialization.ConfiguredGroup;
import io.camunda.security.api.model.config.initialization.ConfiguredRole;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.validation.AuthorizationValidator;
import io.camunda.security.validation.GroupValidator;
import io.camunda.security.validation.IdentifierValidator;
import io.camunda.security.validation.RoleValidator;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Initializes the access store from {@code camunda.security.initialization.*} and refuses to start
 * without an optimize-admin holder, so a fresh install always has someone who can grant access.
 *
 * <p>Initialization is insert-if-missing on every start, like the Orchestration Cluster: a role,
 * mapping rule or authorization that exists is left as an admin changed it, but a configured member
 * or grant that was removed comes back until it is removed from the configuration.
 *
 * <p>Runs once all singletons exist, which is after the schema is created and before the web server
 * accepts requests.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class CslAccessStoreInitializer implements SmartInitializingSingleton {

  static final String OPTIMIZE_COMPONENT = "optimize";
  static final String OPTIMIZE_ADMIN_COMPONENT = "optimize-admin";
  static final String ADMIN_ROLE_ID = "admin";

  private static final Logger LOG = LoggerFactory.getLogger(CslAccessStoreInitializer.class);
  private static final String WILDCARD = "*";

  private final CamundaSecurityLibraryProperties securityProperties;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final MappingRuleRepository mappingRuleRepository;
  private final AuthorizationRepository authorizationRepository;
  private final RoleValidator roleValidator;
  private final GroupValidator groupValidator;
  private final AuthorizationValidator authorizationValidator;

  public CslAccessStoreInitializer(
      final CamundaSecurityLibraryProperties securityProperties,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final MappingRuleRepository mappingRuleRepository,
      final AuthorizationRepository authorizationRepository) {
    this.securityProperties = securityProperties;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    this.authorizationRepository = authorizationRepository;
    final IdentifierValidator identifierValidator =
        new IdentifierValidator(
            securityProperties.getCompiledIdValidationPattern(),
            securityProperties.getCompiledGroupIdValidationPattern());
    roleValidator = new RoleValidator(identifierValidator);
    groupValidator = new GroupValidator(identifierValidator);
    authorizationValidator = new AuthorizationValidator(identifierValidator);
  }

  @Override
  public void afterSingletonsInstantiated() {
    validate(securityProperties.getInitialization());
    applyInitializationConfig(securityProperties.getInitialization());
    verifyAdminExists();
  }

  /**
   * Applies the Orchestration Cluster's checks to what Optimize stores, before anything is written,
   * so a configuration the Orchestration Cluster rejects is not partly seeded here.
   */
  private void validate(final InitializationConfiguration initialization) {
    final List<String> violations = new ArrayList<>();
    for (final ConfiguredRole role : initialization.getRoles()) {
      violations.addAll(roleValidator.validate(role.roleId(), role.name()));
      violations.addAll(validateMembers(role.users(), EntityType.USER));
      violations.addAll(validateMembers(role.clients(), EntityType.CLIENT));
      violations.addAll(validateMembers(role.groups(), EntityType.GROUP));
      violations.addAll(validateMembers(role.mappingRules(), EntityType.MAPPING_RULE));
    }
    for (final ConfiguredGroup group : initialization.getGroups()) {
      violations.addAll(groupValidator.validate(group.groupId(), group.name()));
      violations.addAll(validateMembers(group.users(), EntityType.USER));
      violations.addAll(validateMembers(group.clients(), EntityType.CLIENT));
      violations.addAll(validateMembers(group.mappingRules(), EntityType.MAPPING_RULE));
      violations.addAll(validateMembers(group.roles(), EntityType.ROLE));
    }
    // only the member kinds: like the Orchestration Cluster, default role member ids stay unchecked
    initialization
        .getDefaultRoles()
        .getOrDefault(ADMIN_ROLE_ID, Map.of())
        .keySet()
        .forEach(CslAccessStoreInitializer::adminMemberType);
    initialization.getAuthorizations().stream()
        .filter(
            authorization -> authorization.resourceType() == AuthorizationResourceType.COMPONENT)
        .forEach(
            authorization -> {
              // Optimize's message first: CSL's suggests a property, which components lack
              requireComponentResourceId(authorization);
              violations.addAll(
                  authorizationValidator.validate(
                      authorization.ownerId(),
                      authorization.ownerType(),
                      authorization.resourceType(),
                      authorization.resourceId(),
                      authorization.resourcePropertyName(),
                      authorization.permissions()));
            });
    if (!violations.isEmpty()) {
      throw new OptimizeConfigurationException(
          "Invalid camunda.security.initialization configuration: "
              + String.join("; ", violations));
    }
  }

  private List<String> validateMembers(
      final Collection<String> memberIds, final EntityType memberType) {
    return memberIds == null
        ? List.of()
        : roleValidator.validateMembers(List.copyOf(memberIds), memberType);
  }

  private void applyInitializationConfig(final InitializationConfiguration initialization) {
    initialization
        .getMappingRules()
        .forEach(
            rule ->
                mappingRuleRepository.insertIfAbsent(
                    new MappingRuleDto(
                        rule.mappingRuleId(),
                        rule.claimName(),
                        rule.claimValue(),
                        rule.mappingRuleId())));

    initialization.getRoles().forEach(this::initializeRole);
    initialization
        .getDefaultRoles()
        .forEach(
            (roleId, membersByKind) -> {
              if (!ADMIN_ROLE_ID.equals(roleId)) {
                LOG.debug("Ignoring default role [{}], which grants nothing in Optimize.", roleId);
                return;
              }
              initializeAdminRole(membersByKind);
            });
    // after the roles, so a group can join the configured roles it lists
    initialization.getGroups().forEach(this::initializeGroup);

    initialization.getAuthorizations().stream()
        // Optimize decides only component access; other grants belong to other apps
        .filter(
            authorization -> authorization.resourceType() == AuthorizationResourceType.COMPONENT)
        .map(CslAccessStoreInitializer::toAuthorization)
        .forEach(authorizationRepository::insertIfAbsent);
  }

  private void initializeRole(final ConfiguredRole role) {
    insertRoleIfMissing(new RoleDto(role.roleId(), role.name(), role.description()));
    addMembers(role.roleId(), EntityType.USER, role.users());
    addMembers(role.roleId(), EntityType.CLIENT, role.clients());
    addMembers(role.roleId(), EntityType.GROUP, role.groups());
    addMembers(role.roleId(), EntityType.MAPPING_RULE, role.mappingRules());
  }

  private void initializeAdminRole(final Map<String, Collection<String>> membersByKind) {
    insertRoleIfMissing(new RoleDto(ADMIN_ROLE_ID, "Admin", null));
    membersByKind.forEach(
        (kind, memberIds) -> addMembers(ADMIN_ROLE_ID, adminMemberType(kind), memberIds));
    for (final String component : List.of(OPTIMIZE_COMPONENT, OPTIMIZE_ADMIN_COMPONENT)) {
      authorizationRepository.insertIfAbsent(
          initializedAuthorization(
              AuthorizationOwnerType.ROLE,
              ADMIN_ROLE_ID,
              AuthorizationResourceType.COMPONENT,
              component,
              Set.of(PermissionType.ACCESS)));
    }
  }

  /**
   * Stays check-then-write, unlike mapping rules and grants: creating a role first clears members
   * left behind under its id, which must not run against a role another instance just created.
   */
  private void insertRoleIfMissing(final RoleDto role) {
    if (roleRepository.get(role.roleId()).isEmpty()) {
      roleRepository.upsert(role);
    }
  }

  private void addMembers(
      final String roleId, final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds == null) {
      return;
    }
    final List<RoleMemberDto> existing = roleRepository.getMembers(roleId);
    memberIds.stream()
        .map(memberId -> new RoleMemberDto(memberType, memberId))
        .filter(member -> !existing.contains(member))
        .forEach(member -> roleRepository.addMember(roleId, member));
  }

  /**
   * Seeds the group and its members. Its {@code roles} make the group a member of those roles, as
   * in the Orchestration Cluster, where that relation is only kept on the role side.
   */
  private void initializeGroup(final ConfiguredGroup group) {
    if (groupRepository.get(group.groupId()).isEmpty()) {
      // check-then-write like roles: creating a group first clears members left under its id
      groupRepository.upsert(new GroupDto(group.groupId(), group.name(), group.description()));
    }
    addGroupMembers(group.groupId(), EntityType.USER, group.users());
    addGroupMembers(group.groupId(), EntityType.CLIENT, group.clients());
    addGroupMembers(group.groupId(), EntityType.MAPPING_RULE, group.mappingRules());
    if (group.roles() != null) {
      for (final String roleId : group.roles()) {
        if (roleRepository.get(roleId).isEmpty()) {
          throw new OptimizeConfigurationException(
              String.format(
                  "Group [%s] in camunda.security.initialization.groups lists role [%s], which"
                      + " does not exist.",
                  group.groupId(), roleId));
        }
        addMembers(roleId, EntityType.GROUP, List.of(group.groupId()));
      }
    }
  }

  private void addGroupMembers(
      final String groupId, final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds == null) {
      return;
    }
    final List<GroupMemberDto> existing = groupRepository.getMembers(groupId);
    memberIds.stream()
        .map(memberId -> new GroupMemberDto(memberType, memberId))
        .filter(member -> !existing.contains(member))
        .forEach(member -> groupRepository.addMember(groupId, member));
  }

  private void verifyAdminExists() {
    final boolean adminExists =
        authorizationRepository.getAll().stream()
            .filter(CslAccessStoreInitializer::grantsOptimizeAdmin)
            .anyMatch(this::hasHolder);
    if (!adminExists) {
      throw new OptimizeConfigurationException(
          "Nobody holds optimize-admin in Optimize's access store, so nobody could grant access."
              + " Configure an admin, for example with"
              + " camunda.security.initialization.defaultRoles.admin.users, or keep Management"
              + " Identity with "
              + CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED
              + "=true.");
    }
    LOG.info("Optimize's access store has an optimize-admin holder.");
  }

  private static boolean grantsOptimizeAdmin(final AuthorizationDto authorization) {
    return authorization.resourceType() == AuthorizationResourceType.COMPONENT
        && authorization.permissionTypes().contains(PermissionType.ACCESS)
        && (WILDCARD.equals(authorization.resourceId())
            || OPTIMIZE_ADMIN_COMPONENT.equals(authorization.resourceId()));
  }

  /**
   * Whether the grant's owner reaches a principal that access resolution can find: users and
   * clients always, a mapping rule if it exists, and a role or stored group if it exists and one of
   * its members reaches someone. Members can outlive a deleted role, group or mapping rule, and
   * resolution only finds existing ones.
   */
  private boolean hasHolder(final AuthorizationDto authorization) {
    return reachesSomeone(
        StoreAuthorizationScopeAdapter.entityType(authorization.ownerType()),
        authorization.ownerId());
  }

  private boolean reachesSomeone(final EntityType type, final String id) {
    return switch (type) {
      case USER, CLIENT -> true;
      case MAPPING_RULE -> mappingRuleRepository.get(id).isPresent();
      // with a groups claim, group members live in the identity provider and cannot be checked
      case GROUP ->
          securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured()
              || (groupRepository.get(id).isPresent()
                  && groupRepository.getMembers(id).stream()
                      .anyMatch(member -> reachesSomeone(member.memberType(), member.memberId())));
      case ROLE ->
          roleRepository.get(id).isPresent()
              && roleRepository.getMembers(id).stream()
                  .anyMatch(member -> reachesSomeone(member.memberType(), member.memberId()));
      default -> false;
    };
  }

  /**
   * Accepts the same keys as the Orchestration Cluster, including the {@code mapping.rules} form
   * that Spring binds from a {@code MAPPING_RULES} environment variable.
   */
  private static EntityType adminMemberType(final String kind) {
    return switch (kind.toLowerCase(Locale.ROOT)) {
      case "users" -> EntityType.USER;
      case "clients" -> EntityType.CLIENT;
      case "groups" -> EntityType.GROUP;
      case "mappingrules", "mapping-rules", "mapping.rules" -> EntityType.MAPPING_RULE;
      default ->
          throw new OptimizeConfigurationException(
              String.format(
                  "Unknown member kind [%s] in camunda.security.initialization.defaultRoles.%s,"
                      + " expected one of [users, clients, groups, mappingRules].",
                  kind, ADMIN_ROLE_ID));
    };
  }

  private static AuthorizationDto toAuthorization(final ConfiguredAuthorization configured) {
    requireComponentResourceId(configured);
    return initializedAuthorization(
        configured.ownerType(),
        configured.ownerId(),
        configured.resourceType(),
        configured.resourceId(),
        Set.copyOf(configured.permissions()));
  }

  private static void requireComponentResourceId(final ConfiguredAuthorization configured) {
    if (configured.hasResourcePropertyName()) {
      throw new OptimizeConfigurationException(
          String.format(
              "Property-based grant on [%s] for %s [%s] in camunda.security.initialization"
                  + ".authorizations: a COMPONENT has no properties, grant it by resource id or *.",
              configured.resourcePropertyName(), configured.ownerType(), configured.ownerId()));
    }
    // a missing id is a misconfiguration, not a wildcard: it would also grant optimize-admin
    if (!configured.hasResourceId()) {
      throw new OptimizeConfigurationException(
          String.format(
              "Grant without a resource id for %s [%s] in camunda.security.initialization"
                  + ".authorizations: set resourceId to a component, or to * for every component.",
              configured.ownerType(), configured.ownerId()));
    }
  }

  /**
   * Gives an initialized authorization an id derived from its owner and resource, so instances
   * starting at the same time on an empty store write the same document instead of one each, which
   * a later revoke would only partly remove.
   */
  static AuthorizationDto initializedAuthorization(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final AuthorizationResourceType resourceType,
      final String resourceId,
      final Set<PermissionType> permissionTypes) {
    return new AuthorizationDto(
        String.join(":", ownerType.name(), ownerId, resourceType.name(), resourceId),
        ownerType,
        ownerId,
        resourceType,
        resourceId,
        permissionTypes);
  }
}

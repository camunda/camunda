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
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.OptimizeProfile;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.api.model.config.initialization.ConfiguredGroup;
import io.camunda.security.api.model.config.initialization.ConfiguredRole;
import io.camunda.security.api.model.config.initialization.ConfiguredTenant;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Initializes the access store from {@code camunda.security.initialization.*}. In Self-Managed it
 * refuses to start without an optimize-admin holder, so a fresh install always has someone who can
 * grant access. In SaaS it does not: the organization role mapping rules and their grants come from
 * the same configuration, set by the operator.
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

  public static final String OPTIMIZE_COMPONENT = "optimize";
  public static final String OPTIMIZE_ADMIN_COMPONENT = "optimize-admin";
  static final String ADMIN_ROLE_ID = "admin";

  private static final Logger LOG = LoggerFactory.getLogger(CslAccessStoreInitializer.class);

  private final CamundaSecurityLibraryProperties securityProperties;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final TenantRepository tenantRepository;
  private final MappingRuleRepository mappingRuleRepository;
  private final AuthorizationRepository authorizationRepository;
  private final AccessStoreValidation validation;
  private final boolean saas;

  public CslAccessStoreInitializer(
      final CamundaSecurityLibraryProperties securityProperties,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final TenantRepository tenantRepository,
      final MappingRuleRepository mappingRuleRepository,
      final AuthorizationRepository authorizationRepository,
      final AccessStoreValidation validation,
      final Environment environment) {
    this.securityProperties = securityProperties;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.tenantRepository = tenantRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    this.authorizationRepository = authorizationRepository;
    this.validation = validation;
    saas = ConfigurationService.getOptimizeProfile(environment) == OptimizeProfile.CLOUD;
  }

  @Override
  public void afterSingletonsInstantiated() {
    validate(securityProperties.getInitialization());
    applyInitializationConfig(securityProperties.getInitialization());
    if (!saas) {
      verifyAdminExists();
    }
  }

  /**
   * Applies the Orchestration Cluster's checks to what Optimize stores, before anything is written,
   * so a configuration the Orchestration Cluster rejects is not partly seeded here.
   */
  private void validate(final InitializationConfiguration initialization) {
    final List<String> violations = new ArrayList<>();
    for (final ConfiguredRole role : initialization.getRoles()) {
      violations.addAll(validation.validateRole(role.roleId(), role.name()));
      violations.addAll(validation.validateMembers(role.users(), EntityType.USER));
      violations.addAll(validation.validateMembers(role.clients(), EntityType.CLIENT));
      violations.addAll(validation.validateMembers(role.groups(), EntityType.GROUP));
      violations.addAll(validation.validateMembers(role.mappingRules(), EntityType.MAPPING_RULE));
    }
    for (final ConfiguredGroup group : initialization.getGroups()) {
      violations.addAll(validation.validateGroup(group.groupId(), group.name()));
      violations.addAll(validation.validateMembers(group.users(), EntityType.USER));
      violations.addAll(validation.validateMembers(group.clients(), EntityType.CLIENT));
      violations.addAll(validation.validateMembers(group.mappingRules(), EntityType.MAPPING_RULE));
      violations.addAll(validation.validateMembers(group.roles(), EntityType.ROLE));
    }
    for (final ConfiguredTenant tenant : initialization.getTenants()) {
      violations.addAll(validation.validateTenant(tenant.tenantId(), tenant.name()));
      violations.addAll(validation.validateMembers(tenant.users(), EntityType.USER));
      violations.addAll(validation.validateMembers(tenant.clients(), EntityType.CLIENT));
      violations.addAll(validation.validateMembers(tenant.groups(), EntityType.GROUP));
      violations.addAll(validation.validateMembers(tenant.roles(), EntityType.ROLE));
      violations.addAll(validation.validateMembers(tenant.mappingRules(), EntityType.MAPPING_RULE));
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
                  validation.validateAuthorization(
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
    initialization.getTenants().forEach(this::initializeTenant);

    initialization.getAuthorizations().stream()
        // Optimize decides only component access; other grants belong to other apps
        .filter(
            authorization -> authorization.resourceType() == AuthorizationResourceType.COMPONENT)
        .map(CslAccessStoreInitializer::toAuthorization)
        .forEach(authorizationRepository::insertIfAbsent);
  }

  private void initializeRole(final ConfiguredRole role) {
    roleRepository.insertIfAbsent(new RoleDto(role.roleId(), role.name(), role.description()));
    addMembers(role.roleId(), EntityType.USER, role.users());
    addMembers(role.roleId(), EntityType.CLIENT, role.clients());
    addMembers(role.roleId(), EntityType.GROUP, role.groups());
    addMembers(role.roleId(), EntityType.MAPPING_RULE, role.mappingRules());
  }

  private void initializeAdminRole(final Map<String, Collection<String>> membersByKind) {
    roleRepository.insertIfAbsent(new RoleDto(ADMIN_ROLE_ID, "Admin", null));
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
    groupRepository.insertIfAbsent(
        new GroupDto(group.groupId(), group.name(), group.description()));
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

  private void initializeTenant(final ConfiguredTenant tenant) {
    tenantRepository.insertIfAbsent(
        new TenantDto(tenant.tenantId(), tenant.name(), tenant.description()));
    addTenantMembers(tenant.tenantId(), EntityType.USER, tenant.users());
    addTenantMembers(tenant.tenantId(), EntityType.CLIENT, tenant.clients());
    addTenantMembers(tenant.tenantId(), EntityType.GROUP, tenant.groups());
    addTenantMembers(tenant.tenantId(), EntityType.ROLE, tenant.roles());
    addTenantMembers(tenant.tenantId(), EntityType.MAPPING_RULE, tenant.mappingRules());
  }

  private void addTenantMembers(
      final String tenantId, final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds == null) {
      return;
    }
    final List<TenantMemberDto> existing = tenantRepository.getMembers(tenantId);
    memberIds.stream()
        .map(memberId -> new TenantMemberDto(memberType, memberId))
        .filter(member -> !existing.contains(member))
        .forEach(member -> tenantRepository.addMember(tenantId, member));
  }

  private void verifyAdminExists() {
    final var holders =
        new OptimizeAdminHolders(
            authorizationRepository,
            roleRepository,
            groupRepository,
            mappingRuleRepository,
            securityProperties);
    if (!holders.existAtLeastOneAdmin()) {
      throw new OptimizeConfigurationException(
          "Nobody holds both optimize and optimize-admin in Optimize's access store, so nobody could"
              + " grant access."
              + " Configure an admin, for example with"
              + " camunda.security.initialization.defaultRoles.admin.users, or keep Management"
              + " Identity with "
              + CslAccessStoreCondition.MANAGEMENT_IDENTITY_ENABLED
              + "=true.");
    }
    LOG.info("Optimize's access store has an optimize-admin holder.");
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
   * a later revoke would only partly remove. The id is a UUID, so it is safe in a path whatever
   * characters the owner id has, as the id of a group from a groups claim can.
   */
  static AuthorizationDto initializedAuthorization(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final AuthorizationResourceType resourceType,
      final String resourceId,
      final Set<PermissionType> permissionTypes) {
    return new AuthorizationDto(
        UUID.nameUUIDFromBytes(
                String.join(":", ownerType.name(), ownerId, resourceType.name(), resourceId)
                    .getBytes(StandardCharsets.UTF_8))
            .toString(),
        ownerType,
        ownerId,
        resourceType,
        resourceId,
        permissionTypes);
  }
}

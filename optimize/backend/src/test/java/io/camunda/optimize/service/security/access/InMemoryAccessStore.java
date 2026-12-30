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
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** In-memory access store repositories, for testing the code that reads and writes the store. */
public final class InMemoryAccessStore {

  private InMemoryAccessStore() {}

  public static final class InMemoryRoles implements RoleRepository {

    private final Map<String, RoleDto> roles = new HashMap<>();
    private final Map<String, List<RoleMemberDto>> members = new HashMap<>();

    @Override
    public Optional<RoleDto> get(final String roleId) {
      return Optional.ofNullable(roles.get(roleId));
    }

    @Override
    public List<RoleDto> getAll() {
      return List.copyOf(roles.values());
    }

    @Override
    public SearchQueryResult<RoleDto> search(final SearchQueryPage page) {
      return search(page, roles.keySet());
    }

    @Override
    public SearchQueryResult<RoleDto> search(
        final SearchQueryPage page, final Collection<String> ids) {
      final List<RoleDto> sorted =
          roles.values().stream()
              .filter(entity -> ids.contains(entity.roleId()))
              .sorted(Comparator.comparing(RoleDto::roleId))
              .toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public void upsert(final RoleDto role) {
      roles.put(role.roleId(), role);
    }

    @Override
    public boolean update(final RoleDto role) {
      return roles.replace(role.roleId(), role) != null;
    }

    @Override
    public boolean insertIfAbsent(final RoleDto role) {
      if (roles.containsKey(role.roleId())) {
        return false;
      }
      members.remove(role.roleId());
      roles.put(role.roleId(), role);
      return true;
    }

    @Override
    public boolean createIfAbsent(final RoleDto role) {
      return roles.putIfAbsent(role.roleId(), role) == null;
    }

    @Override
    public void delete(final String roleId) {
      roles.remove(roleId);
      members.remove(roleId);
    }

    @Override
    public List<RoleMemberDto> getMembers(final String roleId) {
      return List.copyOf(members.getOrDefault(roleId, List.of()));
    }

    @Override
    public List<String> getMemberIds(final String roleId, final EntityType memberType) {
      return getMembers(roleId).stream()
          .filter(member -> member.memberType() == memberType)
          .map(RoleMemberDto::memberId)
          .toList();
    }

    @Override
    public SearchQueryResult<RoleMemberDto> searchMembers(
        final String roleId, final EntityType memberType, final SearchQueryPage page) {
      final List<RoleMemberDto> sorted =
          getMembers(roleId).stream()
              .filter(member -> member.memberType() == memberType)
              .sorted(Comparator.comparing(RoleMemberDto::memberId))
              .toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public List<RoleMemberDto> getMembersIfExists(final String roleId) {
      return roles.containsKey(roleId) ? getMembers(roleId) : List.of();
    }

    @Override
    public boolean addMember(final String roleId, final RoleMemberDto member) {
      final List<RoleMemberDto> roleMembers =
          members.computeIfAbsent(roleId, ignored -> new ArrayList<>());
      return !roleMembers.contains(member) && roleMembers.add(member);
    }

    @Override
    public boolean removeMember(final String roleId, final RoleMemberDto member) {
      return members.getOrDefault(roleId, new ArrayList<>()).remove(member);
    }

    @Override
    public void removeMemberFromAllRoles(final EntityType memberType, final String memberId) {
      members
          .values()
          .forEach(
              roleMembers ->
                  roleMembers.removeIf(
                      member ->
                          member.memberType() == memberType && member.memberId().equals(memberId)));
    }

    @Override
    public Set<String> getRoleIdsOfMembers(
        final EntityType memberType, final Collection<String> memberIds) {
      return members.entrySet().stream()
          .filter(
              entry ->
                  entry.getValue().stream()
                      .anyMatch(
                          member ->
                              member.memberType() == memberType
                                  && memberIds.contains(member.memberId())))
          .map(Map.Entry::getKey)
          .collect(Collectors.toSet());
    }
  }

  public static final class InMemoryGroups implements GroupRepository {

    private final Map<String, GroupDto> groups = new HashMap<>();
    private final Map<String, List<GroupMemberDto>> members = new HashMap<>();

    @Override
    public Optional<GroupDto> get(final String groupId) {
      return Optional.ofNullable(groups.get(groupId));
    }

    @Override
    public List<GroupDto> getAll() {
      return List.copyOf(groups.values());
    }

    @Override
    public SearchQueryResult<GroupDto> search(final SearchQueryPage page) {
      final List<GroupDto> sorted =
          groups.values().stream().sorted(Comparator.comparing(GroupDto::groupId)).toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public void upsert(final GroupDto group) {
      groups.put(group.groupId(), group);
    }

    @Override
    public boolean update(final GroupDto group) {
      return groups.replace(group.groupId(), group) != null;
    }

    @Override
    public boolean insertIfAbsent(final GroupDto group) {
      if (groups.containsKey(group.groupId())) {
        return false;
      }
      members.remove(group.groupId());
      groups.put(group.groupId(), group);
      return true;
    }

    @Override
    public boolean createIfAbsent(final GroupDto group) {
      return groups.putIfAbsent(group.groupId(), group) == null;
    }

    @Override
    public void delete(final String groupId) {
      groups.remove(groupId);
      members.remove(groupId);
    }

    @Override
    public List<GroupMemberDto> getMembers(final String groupId) {
      return List.copyOf(members.getOrDefault(groupId, List.of()));
    }

    @Override
    public List<String> getMemberIds(final String groupId, final EntityType memberType) {
      return getMembers(groupId).stream()
          .filter(member -> member.memberType() == memberType)
          .map(GroupMemberDto::memberId)
          .toList();
    }

    @Override
    public SearchQueryResult<GroupMemberDto> searchMembers(
        final String groupId, final EntityType memberType, final SearchQueryPage page) {
      final List<GroupMemberDto> sorted =
          getMembers(groupId).stream()
              .filter(member -> member.memberType() == memberType)
              .sorted(Comparator.comparing(GroupMemberDto::memberId))
              .toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public List<GroupMemberDto> getMembersIfExists(final String groupId) {
      return groups.containsKey(groupId) ? getMembers(groupId) : List.of();
    }

    @Override
    public boolean addMember(final String groupId, final GroupMemberDto member) {
      final List<GroupMemberDto> groupMembers =
          members.computeIfAbsent(groupId, ignored -> new ArrayList<>());
      return !groupMembers.contains(member) && groupMembers.add(member);
    }

    @Override
    public boolean removeMember(final String groupId, final GroupMemberDto member) {
      return members.getOrDefault(groupId, new ArrayList<>()).remove(member);
    }

    @Override
    public void removeMemberFromAllGroups(final EntityType memberType, final String memberId) {
      members
          .values()
          .forEach(
              list ->
                  list.removeIf(
                      member ->
                          member.memberType() == memberType && member.memberId().equals(memberId)));
    }

    @Override
    public Set<String> getGroupIdsOfMembers(
        final EntityType memberType, final Collection<String> memberIds) {
      return members.entrySet().stream()
          .filter(
              entry ->
                  entry.getValue().stream()
                      .anyMatch(
                          member ->
                              member.memberType() == memberType
                                  && memberIds.contains(member.memberId())))
          .map(Map.Entry::getKey)
          .collect(Collectors.toSet());
    }
  }

  public static final class InMemoryTenants implements TenantRepository {

    private final Map<String, TenantDto> tenants = new HashMap<>();
    private final Map<String, List<TenantMemberDto>> members = new HashMap<>();

    @Override
    public Optional<TenantDto> get(final String tenantId) {
      return Optional.ofNullable(tenants.get(tenantId));
    }

    @Override
    public List<TenantDto> getAll() {
      return List.copyOf(tenants.values());
    }

    @Override
    public List<TenantDto> getByIds(final Collection<String> tenantIds) {
      return tenantIds.stream().map(tenants::get).filter(Objects::nonNull).toList();
    }

    @Override
    public SearchQueryResult<TenantDto> search(final SearchQueryPage page) {
      final List<TenantDto> sorted =
          tenants.values().stream().sorted(Comparator.comparing(TenantDto::tenantId)).toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public void upsert(final TenantDto tenant) {
      tenants.put(tenant.tenantId(), tenant);
    }

    @Override
    public boolean update(final TenantDto tenant) {
      return tenants.replace(tenant.tenantId(), tenant) != null;
    }

    @Override
    public boolean insertIfAbsent(final TenantDto tenant) {
      if (tenants.containsKey(tenant.tenantId())) {
        return false;
      }
      members.remove(tenant.tenantId());
      tenants.put(tenant.tenantId(), tenant);
      return true;
    }

    @Override
    public boolean createIfAbsent(final TenantDto tenant) {
      return tenants.putIfAbsent(tenant.tenantId(), tenant) == null;
    }

    @Override
    public void delete(final String tenantId) {
      tenants.remove(tenantId);
      members.remove(tenantId);
    }

    @Override
    public List<TenantMemberDto> getMembers(final String tenantId) {
      return List.copyOf(members.getOrDefault(tenantId, List.of()));
    }

    @Override
    public List<String> getMemberIds(final String tenantId, final EntityType memberType) {
      return getMembers(tenantId).stream()
          .filter(member -> member.memberType() == memberType)
          .map(TenantMemberDto::memberId)
          .toList();
    }

    @Override
    public SearchQueryResult<TenantMemberDto> searchMembers(
        final String tenantId, final EntityType memberType, final SearchQueryPage page) {
      final List<TenantMemberDto> sorted =
          getMembers(tenantId).stream()
              .filter(member -> member.memberType() == memberType)
              .sorted(Comparator.comparing(TenantMemberDto::memberId))
              .toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public List<TenantMemberDto> getMembersIfExists(final String tenantId) {
      return tenants.containsKey(tenantId) ? getMembers(tenantId) : List.of();
    }

    @Override
    public boolean addMember(final String tenantId, final TenantMemberDto member) {
      final List<TenantMemberDto> tenantMembers =
          members.computeIfAbsent(tenantId, ignored -> new ArrayList<>());
      return !tenantMembers.contains(member) && tenantMembers.add(member);
    }

    @Override
    public boolean removeMember(final String tenantId, final TenantMemberDto member) {
      return members.getOrDefault(tenantId, new ArrayList<>()).remove(member);
    }

    @Override
    public Set<String> getTenantIdsOfMembers(
        final EntityType memberType, final Collection<String> memberIds) {
      return members.entrySet().stream()
          .filter(
              entry ->
                  entry.getValue().stream()
                      .anyMatch(
                          member ->
                              member.memberType() == memberType
                                  && memberIds.contains(member.memberId())))
          .map(Map.Entry::getKey)
          .collect(Collectors.toSet());
    }

    @Override
    public void removeMemberFromAllTenants(final EntityType memberType, final String memberId) {
      members
          .values()
          .forEach(
              tenantMembers ->
                  tenantMembers.removeIf(
                      member ->
                          member.memberType() == memberType && member.memberId().equals(memberId)));
    }
  }

  public static final class InMemoryMappingRules implements MappingRuleRepository {

    private final Map<String, MappingRuleDto> mappingRules = new HashMap<>();

    @Override
    public Optional<MappingRuleDto> get(final String mappingRuleId) {
      return Optional.ofNullable(mappingRules.get(mappingRuleId));
    }

    @Override
    public Optional<MappingRuleDto> getByClaim(final String claimName, final String claimValue) {
      return mappingRules.values().stream()
          .filter(r -> r.claimName().equals(claimName) && r.claimValue().equals(claimValue))
          .findFirst();
    }

    @Override
    public List<MappingRuleDto> getAll() {
      return List.copyOf(mappingRules.values());
    }

    @Override
    public SearchQueryResult<MappingRuleDto> search(final SearchQueryPage page) {
      return search(page, mappingRules.keySet());
    }

    @Override
    public SearchQueryResult<MappingRuleDto> search(
        final SearchQueryPage page, final Collection<String> ids) {
      final List<MappingRuleDto> sorted =
          mappingRules.values().stream()
              .filter(entity -> ids.contains(entity.mappingRuleId()))
              .sorted(Comparator.comparing(MappingRuleDto::mappingRuleId))
              .toList();
      return new SearchQueryResult<>(
          sorted.stream().skip(page.from()).limit(page.limit()).toList(), (long) sorted.size());
    }

    @Override
    public void upsert(final MappingRuleDto mappingRule) {
      mappingRules.put(mappingRule.mappingRuleId(), mappingRule);
    }

    @Override
    public boolean update(final MappingRuleDto mappingRule) {
      return mappingRules.replace(mappingRule.mappingRuleId(), mappingRule) != null;
    }

    @Override
    public boolean insertIfAbsent(final MappingRuleDto mappingRule) {
      return mappingRules.putIfAbsent(mappingRule.mappingRuleId(), mappingRule) == null;
    }

    @Override
    public void delete(final String mappingRuleId) {
      mappingRules.remove(mappingRuleId);
    }
  }

  public static final class InMemoryAuthorizations implements AuthorizationRepository {

    private final Map<String, AuthorizationDto> authorizations = new HashMap<>();

    @Override
    public Optional<AuthorizationDto> get(final String id) {
      return Optional.ofNullable(authorizations.get(id));
    }

    public List<AuthorizationDto> getAll() {
      return List.copyOf(authorizations.values());
    }

    @Override
    public SearchQueryResult<AuthorizationDto> search(
        final AuthorizationOwnerType ownerType,
        final String ownerId,
        final Collection<String> resourceIds,
        final SearchQueryPage page) {
      final List<AuthorizationDto> matches =
          authorizations.values().stream()
              .filter(a -> ownerType == null || a.ownerType() == ownerType)
              .filter(a -> ownerId == null || ownerId.equals(a.ownerId()))
              .filter(a -> resourceIds.isEmpty() || resourceIds.contains(a.resourceId()))
              .sorted(Comparator.comparing(AuthorizationDto::id))
              .toList();
      return new SearchQueryResult<>(
          matches.stream().skip(page.from()).limit(page.limit()).toList(), (long) matches.size());
    }

    @Override
    public List<AuthorizationDto> getByOwners(
        final AuthorizationResourceType resourceType,
        final Map<AuthorizationOwnerType, Set<String>> owners) {
      return authorizations.values().stream()
          .filter(grant -> grant.resourceType() == resourceType)
          .filter(
              grant -> owners.getOrDefault(grant.ownerType(), Set.of()).contains(grant.ownerId()))
          .toList();
    }

    @Override
    public List<AuthorizationDto> getByOwnersAndResourceIds(
        final AuthorizationResourceType resourceType,
        final Map<AuthorizationOwnerType, Set<String>> owners,
        final Collection<String> resourceIds,
        final PermissionType permissionType) {
      return getByOwners(resourceType, owners).stream()
          .filter(grant -> resourceIds.contains(grant.resourceId()))
          .filter(grant -> grant.permissionTypes().contains(permissionType))
          .toList();
    }

    @Override
    public List<AuthorizationDto> getByResourceIds(
        final AuthorizationResourceType resourceType,
        final Collection<String> resourceIds,
        final PermissionType permissionType) {
      return authorizations.values().stream()
          .filter(grant -> grant.resourceType() == resourceType)
          .filter(grant -> resourceIds.contains(grant.resourceId()))
          .filter(grant -> grant.permissionTypes().contains(permissionType))
          .toList();
    }

    @Override
    public void upsert(final AuthorizationDto authorization) {
      authorizations.put(authorization.id(), authorization);
    }

    @Override
    public boolean insertIfAbsent(final AuthorizationDto authorization) {
      return authorizations.putIfAbsent(authorization.id(), authorization) == null;
    }

    @Override
    public void delete(final String id) {
      authorizations.remove(id);
    }

    @Override
    public void deleteByOwner(final AuthorizationOwnerType ownerType, final String ownerId) {
      authorizations
          .values()
          .removeIf(a -> a.ownerType() == ownerType && ownerId.equals(a.ownerId()));
    }
  }
}

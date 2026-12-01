/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.AuthorizationScope;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.port.out.AuthorizationScopeRepositoryPort;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Looks up the grants of a principal's owners (itself, its groups, roles and mapping rules) in
 * Optimize's access store, for CSL's authorization checks.
 *
 * <p>A grant on {@code *} covers every resource of its type. Only the owners' grants are read, as
 * this runs on every request of the web app.
 */
public final class StoreAuthorizationScopeAdapter implements AuthorizationScopeRepositoryPort {

  private final AuthorizationRepository authorizationRepository;

  public StoreAuthorizationScopeAdapter(final AuthorizationRepository authorizationRepository) {
    this.authorizationRepository = authorizationRepository;
  }

  @Override
  public List<AuthorizationScope> findAuthorizedScopes(
      final Map<EntityType, Set<String>> owners,
      final AuthorizationResourceType resourceType,
      final PermissionType permissionType) {
    return grants(owners, resourceType)
        .filter(grant -> grant.permissionTypes().contains(permissionType))
        .map(grant -> AuthorizationScope.of(grant.resourceId()))
        .distinct()
        .toList();
  }

  @Override
  public boolean hasAuthorizedScope(
      final Map<EntityType, Set<String>> owners,
      final AuthorizationResourceType resourceType,
      final PermissionType permissionType,
      final List<String> resourceIds) {
    return grants(owners, resourceType)
        .anyMatch(
            grant ->
                grant.permissionTypes().contains(permissionType) && covers(grant, resourceIds));
  }

  @Override
  public Set<PermissionType> findPermissionTypes(
      final Map<EntityType, Set<String>> owners,
      final AuthorizationResourceType resourceType,
      final List<String> resourceIds) {
    return grants(owners, resourceType)
        .filter(grant -> covers(grant, resourceIds))
        .flatMap(grant -> grant.permissionTypes().stream())
        .collect(Collectors.toUnmodifiableSet());
  }

  private Stream<AuthorizationDto> grants(
      final Map<EntityType, Set<String>> owners, final AuthorizationResourceType resourceType) {
    final Map<AuthorizationOwnerType, Set<String>> ownerIds =
        owners.entrySet().stream()
            .collect(Collectors.toMap(owner -> ownerType(owner.getKey()), Map.Entry::getValue));
    return authorizationRepository.getByOwners(resourceType, ownerIds).stream();
  }

  private static AuthorizationOwnerType ownerType(final EntityType entityType) {
    return switch (entityType) {
      case USER -> AuthorizationOwnerType.USER;
      case CLIENT -> AuthorizationOwnerType.CLIENT;
      case GROUP -> AuthorizationOwnerType.GROUP;
      case ROLE -> AuthorizationOwnerType.ROLE;
      case MAPPING_RULE -> AuthorizationOwnerType.MAPPING_RULE;
      case UNSPECIFIED -> AuthorizationOwnerType.UNSPECIFIED;
    };
  }

  private static boolean covers(final AuthorizationDto grant, final List<String> resourceIds) {
    return AuthorizationScope.WILDCARD_CHAR.equals(grant.resourceId())
        || resourceIds.contains(grant.resourceId());
  }

  static EntityType entityType(final AuthorizationOwnerType ownerType) {
    return switch (ownerType) {
      case USER -> EntityType.USER;
      case CLIENT -> EntityType.CLIENT;
      case GROUP -> EntityType.GROUP;
      case ROLE -> EntityType.ROLE;
      case MAPPING_RULE -> EntityType.MAPPING_RULE;
      default -> EntityType.UNSPECIFIED;
    };
  }
}

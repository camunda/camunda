/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.dto.optimize.ReportConstants.PAGINATION_DEFAULT_LIMIT;
import static io.camunda.optimize.dto.optimize.ReportConstants.PAGINATION_DEFAULT_OFFSET;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.AuthorizationSearchRequest;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Grants and revokes ACCESS on the {@code optimize} and {@code optimize-admin} components. Only
 * exists while the store decides access. Who may call it is decided by the caller.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AuthorizationAdminService {

  /** {@code *} is every component, which the initialization config can grant. */
  private static final Set<String> COMPONENTS =
      Set.of(OPTIMIZE_COMPONENT, OPTIMIZE_ADMIN_COMPONENT, "*");

  private static final Set<AuthorizationOwnerType> OWNER_TYPES =
      Set.of(
          AuthorizationOwnerType.USER,
          AuthorizationOwnerType.CLIENT,
          AuthorizationOwnerType.GROUP,
          AuthorizationOwnerType.ROLE,
          AuthorizationOwnerType.MAPPING_RULE);

  private final AuthorizationRepository authorizationRepository;
  private final OptimizeAdminHolders adminHolders;
  private final AccessStoreValidation validation;

  public AuthorizationAdminService(
      final AuthorizationRepository authorizationRepository,
      final OptimizeAdminHolders adminHolders,
      final AccessStoreValidation validation) {
    this.authorizationRepository = authorizationRepository;
    this.adminHolders = adminHolders;
    this.validation = validation;
  }

  /**
   * One page of the authorizations matching every filter of the request, which may be null for no
   * filter; see {@link AuthorizationRepository#search}. The page defaults to the first entries, as
   * for the reports.
   */
  public Page<AuthorizationDto> search(
      final AuthorizationSearchRequest request, final PaginationRequestDto pagination) {
    final AuthorizationSearchRequest filters =
        Optional.ofNullable(request).orElse(new AuthorizationSearchRequest(null, null, null));
    return authorizationRepository.search(
        filters.ownerType(),
        filters.ownerId(),
        filters.resourceIds(),
        Optional.ofNullable(pagination.getOffset()).orElse(PAGINATION_DEFAULT_OFFSET),
        Optional.ofNullable(pagination.getLimit()).orElse(PAGINATION_DEFAULT_LIMIT));
  }

  /**
   * Grants ACCESS on the component to the owner; granting twice is a no-op. Returns the grant,
   * whose id is what {@link #revoke(String)} takes.
   */
  public AuthorizationDto grant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    validate(ownerType, ownerId, component);
    validation.requireOwnerExists(ownerType, ownerId);
    final AuthorizationDto grant =
        CslAccessStoreInitializer.initializedAuthorization(
            ownerType,
            ownerId,
            AuthorizationResourceType.COMPONENT,
            component,
            Set.of(PermissionType.ACCESS));
    authorizationRepository.upsert(grant);
    return grant;
  }

  /**
   * Revokes the grant with this id. Not found when there is none, and rejected when it belongs to
   * the {@code admin} role.
   */
  public void revoke(final String authorizationId) {
    final AuthorizationDto grant =
        authorizationRepository
            .get(authorizationId)
            .orElseThrow(
                () ->
                    new NotFoundException(
                        "Authorization '" + authorizationId + "' does not exist"));
    adminHolders.requireNotGrantOfAdminRole(grant);
    authorizationRepository.delete(grant.id());
  }

  /** Deletes every authorization the owner holds, for when the owner itself is deleted. */
  public void deleteAllOf(final AuthorizationOwnerType ownerType, final String ownerId) {
    authorizationRepository.deleteByOwner(ownerType, ownerId);
  }

  private void validate(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    if (ownerType == null || !OWNER_TYPES.contains(ownerType)) {
      throw new BadRequestException("Owner type must be one of " + OWNER_TYPES);
    }
    if (component == null || !COMPONENTS.contains(component)) {
      throw new BadRequestException("Component must be one of " + COMPONENTS);
    }
    AccessStoreValidation.requireNoViolations(
        validation.validateAuthorization(
            ownerId,
            ownerType,
            AuthorizationResourceType.COMPONENT,
            component,
            null,
            Set.of(PermissionType.ACCESS)));
  }
}

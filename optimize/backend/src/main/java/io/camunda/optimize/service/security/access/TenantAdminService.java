/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the tenants of Optimize's access store and their members. Deleting a tenant also deletes
 * its members, so a tenant recreated with the same id does not inherit them.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class TenantAdminService {

  private static final Set<EntityType> MEMBER_TYPES =
      Set.of(
          EntityType.USER,
          EntityType.CLIENT,
          EntityType.GROUP,
          EntityType.ROLE,
          EntityType.MAPPING_RULE);

  private final TenantRepository tenantRepository;
  private final AccessStoreValidation validation;

  public TenantAdminService(
      final TenantRepository tenantRepository, final AccessStoreValidation validation) {
    this.tenantRepository = tenantRepository;
    this.validation = validation;
  }

  public SearchQueryResult<TenantDto> getTenants(final SearchQueryRequest query) {
    return tenantRepository.search(SearchQueryRequest.pageOf(query));
  }

  public TenantDto getTenant(final String tenantId) {
    return tenantRepository.get(tenantId).orElseThrow(() -> notFound(tenantId));
  }

  public TenantDto createTenant(final TenantDto tenant) {
    AccessStoreValidation.requireNoViolations(
        validation.validateTenant(tenant.tenantId(), tenant.name()));
    if (tenantRepository.get(tenant.tenantId()).isPresent()
        || !tenantRepository.insertIfAbsent(tenant)) {
      throw new OptimizeConflictException("Tenant '" + tenant.tenantId() + "' already exists");
    }
    return tenant;
  }

  /** Replaces the name and description of the tenant; its members are kept. */
  public TenantDto updateTenant(final TenantDto tenant) {
    AccessStoreValidation.requireNoViolations(validation.validateTenantUpdate(tenant.name()));
    if (!tenantRepository.update(tenant)) {
      throw notFound(tenant.tenantId());
    }
    return tenant;
  }

  /** Deletes the tenant and its members. */
  public void deleteTenant(final String tenantId) {
    getTenant(tenantId);
    tenantRepository.delete(tenantId);
  }

  public SearchQueryResult<TenantMemberDto> getMembers(
      final String tenantId, final EntityType memberType, final SearchQueryRequest query) {
    getTenant(tenantId);
    return tenantRepository.searchMembers(tenantId, memberType, SearchQueryRequest.pageOf(query));
  }

  /** The ids of all the tenant's members of the type, to read them in full from their own index. */
  public List<String> getMemberIds(final String tenantId, final EntityType memberType) {
    getTenant(tenantId);
    return tenantRepository.getMembers(tenantId).stream()
        .filter(member -> member.memberType() == memberType)
        .map(TenantMemberDto::memberId)
        .toList();
  }

  public void addMember(final String tenantId, final EntityType memberType, final String memberId) {
    getTenant(tenantId);
    requireValidMember(memberType, memberId);
    validation.requireMemberExists(memberType, memberId);
    if (!tenantRepository.addMember(tenantId, new TenantMemberDto(memberType, memberId))) {
      throw new OptimizeConflictException(
          "'" + memberId + "' is already a member of tenant '" + tenantId + "'");
    }
  }

  public void removeMember(
      final String tenantId, final EntityType memberType, final String memberId) {
    getTenant(tenantId);
    requireMemberType(memberType);
    if (!tenantRepository.removeMember(tenantId, new TenantMemberDto(memberType, memberId))) {
      throw new NotFoundException(
          "'" + memberId + "' is not a member of tenant '" + tenantId + "'");
    }
  }

  private void requireValidMember(final EntityType memberType, final String memberId) {
    requireMemberType(memberType);
    AccessStoreValidation.requireNoViolations(
        validation.validateMembers(List.of(memberId), memberType));
  }

  private static void requireMemberType(final EntityType memberType) {
    if (memberType == null || !MEMBER_TYPES.contains(memberType)) {
      throw new BadRequestException("Member type must be one of " + MEMBER_TYPES);
    }
  }

  private static NotFoundException notFound(final String tenantId) {
    return new NotFoundException("Tenant '" + tenantId + "' does not exist");
  }
}

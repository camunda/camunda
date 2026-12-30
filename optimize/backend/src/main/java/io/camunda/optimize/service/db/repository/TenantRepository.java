/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface TenantRepository {

  Optional<TenantDto> get(String tenantId);

  List<TenantDto> getAll();

  /** Returns the tenants with the given ids, in one request; an id with no tenant is skipped. */
  List<TenantDto> getByIds(Collection<String> tenantIds);

  /** One page of the tenants, ordered by tenant id. */
  SearchQueryResult<TenantDto> search(SearchQueryPage page);

  /**
   * Inserts the tenant, or replaces it when one with the same id exists; members are kept. A new
   * tenant starts without members, even if a deleted tenant with the same id left some behind.
   */
  void upsert(TenantDto tenant);

  /**
   * Inserts the tenant only if none with the same id exists, atomically, so of two concurrent
   * callers exactly one succeeds.
   *
   * @return whether the tenant was inserted
   */
  boolean insertIfAbsent(TenantDto tenant);

  /**
   * Creates the tenant only if none with the same id exists, atomically. Unlike {@link
   * #insertIfAbsent}, members already stored under this id are kept, so writers that each create
   * the tenant and then add its members never delete each other's members.
   *
   * @return whether the tenant was created
   */
  boolean createIfAbsent(TenantDto tenant);

  /**
   * Replaces the fields of an existing tenant; its members are kept.
   *
   * @return false when the tenant does not exist, in which case nothing is written
   */
  boolean update(TenantDto tenant);

  /** Deletes the tenant and all its members; a no-op when the tenant does not exist. */
  void delete(String tenantId);

  List<TenantMemberDto> getMembers(String tenantId);

  /** The ids of all the tenant's members of the type. */
  List<String> getMemberIds(String tenantId, EntityType memberType);

  /** One page of the members of the tenant with this type, ordered by member id. */
  SearchQueryResult<TenantMemberDto> searchMembers(
      String tenantId, EntityType memberType, SearchQueryPage page);

  /**
   * The members of the tenant, or none when the tenant does not exist, so members left without
   * their tenant are not returned. One search, where {@link #get} and {@link #getMembers} are two.
   */
  List<TenantMemberDto> getMembersIfExists(String tenantId);

  /**
   * Adds the member to the tenant.
   *
   * @return whether the member was added, false when it already was a member
   */
  boolean addMember(String tenantId, TenantMemberDto member);

  /**
   * Removes the member from the tenant.
   *
   * @return whether the member was removed, false when it was not a member
   */
  boolean removeMember(String tenantId, TenantMemberDto member);

  /** Returns the ids of the tenants that any of the given members belongs to. */
  Set<String> getTenantIdsOfMembers(EntityType memberType, Collection<String> memberIds);

  /** Removes the member from every tenant it belongs to, in one request. */
  void removeMemberFromAllTenants(EntityType memberType, String memberId);
}

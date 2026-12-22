/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Authorizations in the {@code authorization} index. Writes refresh the index, so a change is
 * visible to the next access check.
 */
public interface AuthorizationRepository {

  Optional<AuthorizationDto> get(String id);

  /**
   * The authorizations matching every given filter, as the Orchestration Cluster's authorization
   * search does: a null owner type or owner id and empty resource ids do not filter, so no filter
   * at all matches every authorization. The result is one page, ordered by id, of authorizations as
   * the given page asks for, with the number of matches in total.
   */
  SearchQueryResult<AuthorizationDto> search(
      AuthorizationOwnerType ownerType,
      String ownerId,
      Collection<String> resourceIds,
      SearchQueryPage page);

  /**
   * The authorizations on {@code resourceType} held by any of the given owners, so an access check
   * reads only the grants of the principal it decides for. Empty when no owner is given.
   */
  List<AuthorizationDto> getByOwners(
      AuthorizationResourceType resourceType, Map<AuthorizationOwnerType, Set<String>> owners);

  /**
   * Like {@link #getByOwners}, restricted to the given resource ids and to grants of {@code
   * permissionType}, so a check for one component does not read the owners' other grants. Empty
   * when no owner or no id is given.
   */
  List<AuthorizationDto> getByOwnersAndResourceIds(
      AuthorizationResourceType resourceType,
      Map<AuthorizationOwnerType, Set<String>> owners,
      Collection<String> resourceIds,
      PermissionType permissionType);

  /**
   * The authorizations on {@code resourceType} for any of the given resource ids that grant {@code
   * permissionType}, such as the grants of one component. Empty when no id is given.
   */
  List<AuthorizationDto> getByResourceIds(
      AuthorizationResourceType resourceType,
      Collection<String> resourceIds,
      PermissionType permissionType);

  /** Inserts the authorization, or replaces it when one with the same id exists. */
  void upsert(AuthorizationDto authorization);

  /**
   * Inserts the authorization unless one with the same id exists, atomically in the database, so
   * concurrent callers never overwrite each other. Returns whether it was inserted.
   */
  boolean insertIfAbsent(AuthorizationDto authorization);

  /** Deletes the authorization; a no-op when it does not exist. */
  void delete(String id);

  /** Deletes every authorization held by the owner. */
  void deleteByOwner(AuthorizationOwnerType ownerType, String ownerId);
}

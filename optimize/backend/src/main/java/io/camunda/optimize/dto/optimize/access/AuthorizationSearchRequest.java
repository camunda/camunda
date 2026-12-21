/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.util.List;
import java.util.Objects;

/**
 * The filters and the page of an authorization search; a null filter, or no resource id, does not
 * filter.
 */
public class AuthorizationSearchRequest extends PaginationRequestDto {

  private AuthorizationOwnerType ownerType;
  private String ownerId;
  private List<String> resourceIds = List.of();

  public AuthorizationSearchRequest() {}

  public AuthorizationSearchRequest(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final List<String> resourceIds,
      final Integer limit,
      final Integer offset) {
    super(limit, offset);
    this.ownerType = ownerType;
    this.ownerId = ownerId;
    setResourceIds(resourceIds);
  }

  public AuthorizationOwnerType getOwnerType() {
    return ownerType;
  }

  public void setOwnerType(final AuthorizationOwnerType ownerType) {
    this.ownerType = ownerType;
  }

  public String getOwnerId() {
    return ownerId;
  }

  public void setOwnerId(final String ownerId) {
    this.ownerId = ownerId;
  }

  public List<String> getResourceIds() {
    return resourceIds;
  }

  public void setResourceIds(final List<String> resourceIds) {
    this.resourceIds = resourceIds == null ? List.of() : resourceIds;
  }

  @Override
  public boolean equals(final Object o) {
    if (!super.equals(o)) {
      return false;
    }
    final AuthorizationSearchRequest that = (AuthorizationSearchRequest) o;
    return ownerType == that.ownerType
        && Objects.equals(ownerId, that.ownerId)
        && Objects.equals(resourceIds, that.resourceIds);
  }

  @Override
  public int hashCode() {
    return Objects.hash(super.hashCode(), ownerType, ownerId, resourceIds);
  }

  @Override
  public String toString() {
    return "AuthorizationSearchRequest(ownerType="
        + ownerType
        + ", ownerId="
        + ownerId
        + ", resourceIds="
        + resourceIds
        + ", limit="
        + getLimit()
        + ", offset="
        + getOffset()
        + ")";
  }
}

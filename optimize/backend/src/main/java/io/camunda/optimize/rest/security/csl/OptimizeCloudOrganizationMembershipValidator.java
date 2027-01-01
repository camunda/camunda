/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static io.camunda.optimize.rest.security.csl.OptimizeCloudOrganizationValidator.ORGANIZATIONS_CLAIM;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Accepts a token only if its organizations claim contains Optimize's organization, whatever the
 * roles. Used when the access store decides access: the organization roles are matched there by
 * mapping rules, so admins cannot grant Optimize to someone outside the organization. Mirrors the
 * Orchestration Cluster's {@code OrganizationValidator}.
 *
 * <p>A token without the claim passes, as machine-to-machine tokens never carry it.
 */
public final class OptimizeCloudOrganizationMembershipValidator
    implements OAuth2TokenValidator<Jwt> {

  private static final Logger LOG =
      LoggerFactory.getLogger(OptimizeCloudOrganizationMembershipValidator.class);

  private final String organizationId;

  public OptimizeCloudOrganizationMembershipValidator(final String organizationId) {
    this.organizationId = Objects.requireNonNull(organizationId, "organizationId must not be null");
  }

  @Override
  public OAuth2TokenValidatorResult validate(final Jwt token) {
    final var claim = token.getClaims().get(ORGANIZATIONS_CLAIM);
    if (claim == null) {
      return OAuth2TokenValidatorResult.success();
    }
    if (claim instanceof final Collection<?> organizations
        && organizations.stream()
            .anyMatch(
                org ->
                    org instanceof final Map<?, ?> details
                        && organizationId.equals(details.get("id")))) {
      return OAuth2TokenValidatorResult.success();
    }
    LOG.debug("Rejected token: organizations claim does not contain [{}]", organizationId);
    return OAuth2TokenValidatorResult.failure(
        new OAuth2Error(
            OAuth2ErrorCodes.INVALID_TOKEN,
            "Token does not belong to organization %s".formatted(organizationId),
            null));
  }
}

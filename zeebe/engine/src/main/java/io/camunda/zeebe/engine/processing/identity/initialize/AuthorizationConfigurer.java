/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.identity.initialize;

import io.camunda.security.api.model.authz.AuthorizationResourceMatcher;
import io.camunda.security.api.model.authz.AuthorizationScope;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.validation.AuthorizationValidator;
import io.camunda.zeebe.protocol.impl.record.value.authorization.AuthorizationRecord;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.util.Either;
import java.util.ArrayList;
import java.util.List;

public class AuthorizationConfigurer
    implements EntityInitializationConfigurer<ConfiguredAuthorization, AuthorizationRecord> {

  private final AuthorizationValidator validator;

  public AuthorizationConfigurer(final AuthorizationValidator validator) {
    this.validator = validator;
  }

  @Override
  public Either<List<String>, AuthorizationRecord> configure(final ConfiguredAuthorization auth) {
    final var violations =
        validator.validate(
            auth.ownerId(),
            auth.ownerType(),
            auth.resourceType(),
            auth.resourceId(),
            auth.resourcePropertyName(),
            auth.permissions());

    if (!violations.isEmpty()) {
      return Either.left(violations);
    }

    final var unknown = unknownTypeViolations(auth);
    if (!unknown.isEmpty()) {
      return Either.left(unknown);
    }

    return Either.right(mapToRecord(auth));
  }

  /**
   * The configuration binds the shared catalogue's types, which include types of other products
   * that the Orchestration Cluster does not know and so cannot store.
   */
  private static List<String> unknownTypeViolations(final ConfiguredAuthorization auth) {
    final var violations = new ArrayList<String>();
    if (AuthzModelMapper.toProtocolIfKnown(auth.resourceType()).isEmpty()) {
      violations.add(
          "resourceType '%s' is not supported by the Orchestration Cluster"
              .formatted(auth.resourceType()));
    }
    for (final var permission : auth.permissions()) {
      if (AuthzModelMapper.toProtocolIfKnown(permission).isEmpty()) {
        violations.add(
            "permissionType '%s' is not supported by the Orchestration Cluster"
                .formatted(permission));
      }
    }
    return violations;
  }

  private AuthorizationRecord mapToRecord(final ConfiguredAuthorization auth) {
    final AuthorizationRecord record =
        new AuthorizationRecord()
            .setOwnerType(AuthzModelMapper.toProtocol(auth.ownerType()))
            .setOwnerId(auth.ownerId())
            .setResourceType(AuthzModelMapper.toProtocol(auth.resourceType()))
            .setPermissionTypes(AuthzModelMapper.toProtocolPermissionTypes(auth.permissions()));

    if (auth.hasResourceId()) {
      record
          .setResourceMatcher(
              AuthzModelMapper.toProtocol(AuthorizationScope.of(auth.resourceId()).getMatcher()))
          .setResourceId(auth.resourceId());
    } else {
      record
          .setResourceMatcher(AuthzModelMapper.toProtocol(AuthorizationResourceMatcher.PROPERTY))
          .setResourcePropertyName(auth.resourcePropertyName());
    }

    return record;
  }
}

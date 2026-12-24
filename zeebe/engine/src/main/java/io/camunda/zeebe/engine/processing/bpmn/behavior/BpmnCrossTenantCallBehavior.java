/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.state.immutable.AuthorizationState;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.AuthorizationScope;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Optional;

/**
 * Decides whether a call activity may start a process in a tenant other than its own. Calls within
 * the caller's tenant never reach this check.
 *
 * <p>The calling process definition is the principal: the call is allowed only if an authorization
 * owned by {@code <callerTenant>/<callerProcessId>} grants {@link PermissionType#CALL_PROCESSES} on
 * {@code <targetTenant>/<targetProcessId>} or {@code <targetTenant>/*}. The user who started the
 * root instance plays no part.
 */
public final class BpmnCrossTenantCallBehavior {

  static final String NOT_ENABLED_MESSAGE = "Cross-tenant call activities are not enabled";
  static final String MULTI_TENANCY_DISABLED_MESSAGE =
      "Cross-tenant call activities require multi-tenancy to be enabled";
  static final String AUTHORIZATIONS_DISABLED_MESSAGE =
      "Cross-tenant call activities require authorizations to be enabled";
  static final String NOT_CALLABLE_MESSAGE =
      "Process `%s` in tenant `%s` is not callable from `%s/%s`";

  private final boolean enabled;
  private final boolean multiTenancyEnabled;
  private final boolean authorizationsEnabled;
  private final AuthorizationState authorizationState;

  public BpmnCrossTenantCallBehavior(
      final boolean enabled,
      final boolean multiTenancyEnabled,
      final boolean authorizationsEnabled,
      final AuthorizationState authorizationState) {
    this.enabled = enabled;
    this.multiTenancyEnabled = multiTenancyEnabled;
    this.authorizationsEnabled = authorizationsEnabled;
    this.authorizationState = authorizationState;
  }

  public Either<Failure, Void> checkCall(
      final BpmnElementContext caller, final String targetTenantId, final String targetProcessId) {
    if (!enabled) {
      return refuse(NOT_ENABLED_MESSAGE);
    }
    if (!multiTenancyEnabled) {
      return refuse(MULTI_TENANCY_DISABLED_MESSAGE);
    }
    if (!authorizationsEnabled) {
      return refuse(AUTHORIZATIONS_DISABLED_MESSAGE);
    }

    final var callerTenantId = caller.getTenantId();
    final var callerProcessId = BufferUtil.bufferAsString(caller.getBpmnProcessId());
    final var owner = new TenantQualifiedId(callerTenantId, callerProcessId).format();
    final boolean granted =
        authorizationState
            .getAuthorizationScopes(
                AuthorizationOwnerType.PROCESS_DEFINITION,
                owner,
                AuthorizationResourceType.PROCESS_DEFINITION,
                PermissionType.CALL_PROCESSES)
            .stream()
            .map(AuthorizationScope::getResourceId)
            .map(TenantQualifiedId::parse)
            .flatMap(Optional::stream)
            .anyMatch(callee -> callee.matches(targetTenantId, targetProcessId));

    if (!granted) {
      return refuse(
          NOT_CALLABLE_MESSAGE.formatted(
              targetProcessId, targetTenantId, callerTenantId, callerProcessId));
    }
    return Either.right(null);
  }

  private static Either<Failure, Void> refuse(final String message) {
    return Either.left(new Failure(message, ErrorType.CALLED_ELEMENT_ERROR));
  }
}

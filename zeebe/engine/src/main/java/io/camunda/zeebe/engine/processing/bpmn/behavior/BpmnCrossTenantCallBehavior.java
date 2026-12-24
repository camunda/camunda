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
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.Either;

/**
 * Decides whether a call activity may start a process in a tenant other than its own. Calls within
 * the caller's tenant never reach this check.
 */
public final class BpmnCrossTenantCallBehavior {

  static final String NOT_ENABLED_MESSAGE = "Cross-tenant call activities are not enabled";
  static final String MULTI_TENANCY_DISABLED_MESSAGE =
      "Cross-tenant call activities require multi-tenancy to be enabled";

  private final boolean enabled;
  private final boolean multiTenancyEnabled;

  public BpmnCrossTenantCallBehavior(final boolean enabled, final boolean multiTenancyEnabled) {
    this.enabled = enabled;
    this.multiTenancyEnabled = multiTenancyEnabled;
  }

  public Either<Failure, Void> checkCall(
      final BpmnElementContext caller, final String targetTenantId, final String targetProcessId) {
    if (!enabled) {
      return refuse(NOT_ENABLED_MESSAGE);
    }
    if (!multiTenancyEnabled) {
      return refuse(MULTI_TENANCY_DISABLED_MESSAGE);
    }
    return Either.right(null);
  }

  private static Either<Failure, Void> refuse(final String message) {
    return Either.left(new Failure(message, ErrorType.CALLED_ELEMENT_ERROR));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import java.util.Optional;

/**
 * A process identified by its tenant, written {@code <tenantId>/<processId>}. Used as owner and
 * resource id of {@code CALL_PROCESSES} grants. The process id may be {@code *} for every process
 * of the tenant; the tenant is always named.
 */
public record TenantQualifiedId(String tenantId, String processId) {

  public static final String SEPARATOR = "/";
  public static final String WILDCARD = "*";

  public static Optional<TenantQualifiedId> parse(final String value) {
    final int separator = value.indexOf(SEPARATOR);
    if (separator <= 0 || separator == value.length() - 1) {
      return Optional.empty();
    }
    final var tenantId = value.substring(0, separator);
    if (WILDCARD.equals(tenantId)) {
      return Optional.empty();
    }
    return Optional.of(new TenantQualifiedId(tenantId, value.substring(separator + 1)));
  }

  public String format() {
    return tenantId + SEPARATOR + processId;
  }

  public boolean matches(final String tenantId, final String processId) {
    return this.tenantId.equals(tenantId)
        && (WILDCARD.equals(this.processId) || this.processId.equals(processId));
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.record.value;

public enum AuthorizationOwnerType {
  USER,
  CLIENT,
  ROLE,
  GROUP,
  MAPPING_RULE,
  TENANT,
  /** A process definition, identified as {@code <tenantId>/<processId>}. */
  PROCESS_DEFINITION,
  UNSPECIFIED
}

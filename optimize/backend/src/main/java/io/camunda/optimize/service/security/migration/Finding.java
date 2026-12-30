/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

/** Something the migration wants the operator to know. A BLOCKER stops the migration. */
public record Finding(Severity severity, String message) {

  public enum Severity {
    INFO,
    WARN,
    BLOCKER
  }

  public static Finding info(final String message) {
    return new Finding(Severity.INFO, message);
  }

  public static Finding warn(final String message) {
    return new Finding(Severity.WARN, message);
  }

  public static Finding blocker(final String message) {
    return new Finding(Severity.BLOCKER, message);
  }
}

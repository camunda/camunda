/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration.mi;

/** Management Identity could not be read: unreachable, refused the token, or answered an error. */
public class MiUnavailableException extends Exception {

  public MiUnavailableException(final String message) {
    super(message);
  }

  public MiUnavailableException(final String message, final Throwable cause) {
    super(message, cause);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package org.slf4j;

/** J2CL spike shim, see {@link Logger}. */
public final class LoggerFactory {
  private LoggerFactory() {}

  public static Logger getLogger(final Class<?> clazz) {
    return (format, arg) -> {};
  }
}

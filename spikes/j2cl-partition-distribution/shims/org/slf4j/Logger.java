/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package org.slf4j;

/** J2CL spike shim: the slf4j-api Logger is not transpilable (reflection/ServiceLoader); logging is a no-op. */
public interface Logger {
  void warn(String format, Object arg);
}

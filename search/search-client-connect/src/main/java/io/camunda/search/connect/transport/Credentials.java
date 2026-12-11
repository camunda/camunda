/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

import org.jspecify.annotations.Nullable;

/** The username and password a transport authenticates with. */
public record Credentials(@Nullable String username, @Nullable String password) {

  @Override
  public String toString() {
    return "Credentials[username=%s]".formatted(username);
  }
}

/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.time.Instant;
import java.util.Objects;

/** Metadata for one object stored in an {@link ObjectStore}. */
public record StoredObject(String key, long size, Instant lastModified) {

  public StoredObject {
    ObjectStore.validateKey(key);
    if (size < 0) {
      throw new IllegalArgumentException("Expected size >= 0, got " + size);
    }
    Objects.requireNonNull(lastModified, "lastModified");
  }
}

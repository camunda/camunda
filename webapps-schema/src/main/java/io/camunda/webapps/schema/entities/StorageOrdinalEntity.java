/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.entities;

import java.time.OffsetDateTime;
import java.util.Objects;

/** The lifecycle state of one storage ordinal. */
public class StorageOrdinalEntity implements ExporterEntity<StorageOrdinalEntity> {

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String id;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private int storageOrdinal;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private StorageOrdinalState state;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private OffsetDateTime createdAt;

  @Override
  public String getId() {
    return id;
  }

  @Override
  public StorageOrdinalEntity setId(final String id) {
    this.id = id;
    return this;
  }

  public int getStorageOrdinal() {
    return storageOrdinal;
  }

  public StorageOrdinalEntity setStorageOrdinal(final int storageOrdinal) {
    this.storageOrdinal = storageOrdinal;
    return this;
  }

  public StorageOrdinalState getState() {
    return state;
  }

  public StorageOrdinalEntity setState(final StorageOrdinalState state) {
    this.state = state;
    return this;
  }

  public OffsetDateTime getCreatedAt() {
    return createdAt;
  }

  public StorageOrdinalEntity setCreatedAt(final OffsetDateTime createdAt) {
    this.createdAt = createdAt;
    return this;
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, storageOrdinal, state, createdAt);
  }

  @Override
  public boolean equals(final Object o) {
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final StorageOrdinalEntity that = (StorageOrdinalEntity) o;
    return storageOrdinal == that.storageOrdinal
        && Objects.equals(id, that.id)
        && state == that.state
        && Objects.equals(createdAt, that.createdAt);
  }

  @Override
  public String toString() {
    return "StorageOrdinalEntity{"
        + "id='"
        + id
        + '\''
        + ", storageOrdinal="
        + storageOrdinal
        + ", state="
        + state
        + ", createdAt="
        + createdAt
        + '}';
  }
}

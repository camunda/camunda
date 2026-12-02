/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.entities.cases;

import io.camunda.webapps.schema.entities.SinceVersion;
import java.util.Objects;

/**
 * The {@code join} field of the case index: a case document is the parent, its stage documents are
 * the children and carry the case key as parent.
 */
public class CaseJoinRelation {

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String name;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long parent;

  public CaseJoinRelation() {}

  public CaseJoinRelation(final String name) {
    this.name = name;
  }

  public CaseJoinRelation(final String name, final Long parent) {
    this.name = name;
    this.parent = parent;
  }

  public String getName() {
    return name;
  }

  public CaseJoinRelation setName(final String name) {
    this.name = name;
    return this;
  }

  public Long getParent() {
    return parent;
  }

  public CaseJoinRelation setParent(final Long parent) {
    this.parent = parent;
    return this;
  }

  @Override
  public int hashCode() {
    return Objects.hash(name, parent);
  }

  @Override
  public boolean equals(final Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final CaseJoinRelation that = (CaseJoinRelation) o;
    return Objects.equals(name, that.name) && Objects.equals(parent, that.parent);
  }
}

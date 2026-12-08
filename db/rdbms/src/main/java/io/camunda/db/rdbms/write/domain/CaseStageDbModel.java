/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.domain;

import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.util.ObjectBuilder;
import java.util.ArrayList;
import java.util.List;

public record CaseStageDbModel(
    Long caseKey,
    String elementId,
    String name,
    boolean start,
    boolean alternative,
    CaseStageState state,
    List<String> nextStageIds) {

  public CaseStageDbModel {
    // Mutable list required: MyBatis hydrates the collection by calling .add()
    nextStageIds = nextStageIds != null ? new ArrayList<>(nextStageIds) : new ArrayList<>();
  }

  /** Used by MyBatis: nextStageIds is filled afterwards through the result map collection. */
  public CaseStageDbModel(
      final Long caseKey,
      final String elementId,
      final String name,
      final boolean start,
      final boolean alternative,
      final CaseStageState state) {
    this(caseKey, elementId, name, start, alternative, state, null);
  }

  public static class CaseStageDbModelBuilder implements ObjectBuilder<CaseStageDbModel> {

    private Long caseKey;
    private String elementId;
    private String name;
    private boolean start;
    private boolean alternative;
    private CaseStageState state;
    private List<String> nextStageIds;

    public CaseStageDbModelBuilder() {}

    public CaseStageDbModelBuilder caseKey(final Long caseKey) {
      this.caseKey = caseKey;
      return this;
    }

    public CaseStageDbModelBuilder elementId(final String elementId) {
      this.elementId = elementId;
      return this;
    }

    public CaseStageDbModelBuilder name(final String name) {
      this.name = name;
      return this;
    }

    public CaseStageDbModelBuilder start(final boolean start) {
      this.start = start;
      return this;
    }

    public CaseStageDbModelBuilder alternative(final boolean alternative) {
      this.alternative = alternative;
      return this;
    }

    public CaseStageDbModelBuilder state(final CaseStageState state) {
      this.state = state;
      return this;
    }

    public CaseStageDbModelBuilder nextStageIds(final List<String> nextStageIds) {
      this.nextStageIds = nextStageIds;
      return this;
    }

    @Override
    public CaseStageDbModel build() {
      return new CaseStageDbModel(
          caseKey, elementId, name, start, alternative, state, nextStageIds);
    }
  }
}

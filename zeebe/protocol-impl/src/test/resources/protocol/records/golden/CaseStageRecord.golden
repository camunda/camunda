/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue.CaseStageValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.List;
import org.jspecify.annotations.NullMarked;

@NullMarked
@JsonIgnoreProperties(ignoreUnknown = true)
public record CaseStageRecord(
    String name,
    CaseStageState state,
    boolean start,
    boolean alternative,
    List<String> nextStageIds)
    implements CaseStageValue {

  public CaseStageRecord {
    if (name == null) {
      name = "";
    }
    if (state == null) {
      state = CaseStageState.NOT_STARTED;
    }
    if (nextStageIds == null) {
      nextStageIds = List.of();
    } else {
      nextStageIds = List.copyOf(nextStageIds);
    }
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public CaseStageState getState() {
    return state;
  }

  @Override
  public boolean isStart() {
    return start;
  }

  @Override
  public boolean isAlternative() {
    return alternative;
  }

  @Override
  public List<String> getNextStageIds() {
    return nextStageIds;
  }
}

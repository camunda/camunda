/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.immutable.CaseState;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import org.jspecify.annotations.NullMarked;

@NullMarked
public interface MutableCaseState extends CaseState {

  /** Stores a new case and makes it findable by its root process instance. */
  void createCase(CaseRecord caseRecord);

  /** Replaces the stored case with the same case key. */
  void updateCase(CaseRecord caseRecord);

  /** Stores a new stage of a case, under the case key and element id of the stage. */
  void createStage(CaseStageRecord caseStageRecord);

  /** Changes the state of a stored stage. Does nothing if the stage does not exist. */
  void updateStageState(long caseKey, String elementId, CaseStageState state);

  /** Replaces the stored stage with the same case key and element id. The stage must exist. */
  void updateStage(CaseStageRecord caseStageRecord);

  /** Removes one stage of a case. The stage must exist. */
  void deleteStage(long caseKey, String elementId);

  /**
   * Removes the case, its entry by root process instance and all of its stages. The case must
   * exist.
   */
  void deleteCase(long caseKey);
}

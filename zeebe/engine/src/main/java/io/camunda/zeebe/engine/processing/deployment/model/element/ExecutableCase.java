/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.element;

import io.camunda.zeebe.el.Expression;
import java.util.List;
import org.jspecify.annotations.NullMarked;

/**
 * The case definition of a process marked with {@code zeebe:case}, read at deploy time.
 *
 * @param title the case title: static text, or a FEEL expression evaluated when the case is created
 * @param stages the top-level stages of the process in document order
 */
@NullMarked
public record ExecutableCase(Expression title, List<ExecutableStage> stages) {

  /**
   * A top-level stage of a case.
   *
   * @param elementId the id of the sub-process element that models the stage
   * @param name the name of the stage, empty if it has none
   * @param alternative whether the stage is marked as an alternative
   * @param start whether the walk from the top-level start events reaches the stage first
   * @param nextStageIds the stages the case can enter directly after this one, in walk order
   */
  public record ExecutableStage(
      String elementId,
      String name,
      boolean alternative,
      boolean start,
      List<String> nextStageIds) {}
}

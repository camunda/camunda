/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

/**
 * An actor that opts out of {@link CpuBudgetGate}'s pausing and keeps running while the budget is
 * exhausted. The shared fixture for control actors in the CPU budget tests; extend it to add
 * behavior.
 */
class NonPausingActor extends Actor {

  NonPausingActor(final String name) {
    super(name);
  }

  @Override
  protected boolean pausesWhenCpuBudgetExhausted() {
    return false;
  }
}

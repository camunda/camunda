/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

final class ProcessInstanceMigrationCaseBehaviorTest {

  private static final String STAGE_ID = "stage";

  @ParameterizedTest
  @CsvSource(
      textBlock =
          """
          COMPLETED,  COMPLETED
          TERMINATED, COMPLETED
          COMPLETED,  TERMINATED
          TERMINATED, TERMINATED
          """)
  void shouldPreferActiveOverCarriedAndStoredState(
      final CaseStageState carried, final CaseStageState stored) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, stored, Set.of(STAGE_ID), carried);

    // then
    assertThat(state).isEqualTo(CaseStageState.ACTIVE);
  }

  @ParameterizedTest
  @EnumSource(CaseStageState.class)
  void shouldPreferActiveOverStoredState(final CaseStageState stored) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, stored, Set.of(STAGE_ID), null);

    // then
    assertThat(state).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  void shouldBeActiveWhenNotStoredAndActive() {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, null, Set.of(STAGE_ID), null);

    // then
    assertThat(state).isEqualTo(CaseStageState.ACTIVE);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageState.class,
      names = {"COMPLETED", "TERMINATED"})
  void shouldKeepStoredCompletedStateOverCarriedState(final CaseStageState carried) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, CaseStageState.COMPLETED, Set.of(), carried);

    // then
    assertThat(state).isEqualTo(CaseStageState.COMPLETED);
  }

  @ParameterizedTest
  @CsvSource(
      textBlock =
          """
          COMPLETED,  TERMINATED
          COMPLETED,  ACTIVE
          COMPLETED,  NOT_STARTED
          TERMINATED, TERMINATED
          TERMINATED, ACTIVE
          TERMINATED, NOT_STARTED
          """)
  void shouldUseCarriedStateWhenStoredStateIsNotCompleted(
      final CaseStageState carried, final CaseStageState stored) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, stored, Set.of(), carried);

    // then
    assertThat(state).isEqualTo(carried);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageState.class,
      names = {"COMPLETED", "TERMINATED"})
  void shouldUseCarriedStateWhenStageIsNotStored(final CaseStageState carried) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(STAGE_ID, null, Set.of(), carried);

    // then
    assertThat(state).isEqualTo(carried);
  }

  @Test
  void shouldTerminateStoredActiveStage() {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(
            STAGE_ID, CaseStageState.ACTIVE, Set.of(), null);

    // then
    assertThat(state).isEqualTo(CaseStageState.TERMINATED);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageState.class,
      names = {"COMPLETED", "TERMINATED", "NOT_STARTED"})
  void shouldKeepStoredStateOfInactiveStage(final CaseStageState stored) {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(STAGE_ID, stored, Set.of(), null);

    // then
    assertThat(state).isEqualTo(stored);
  }

  @Test
  void shouldNotStartStageWithoutAnyState() {
    // when
    final var state =
        ProcessInstanceMigrationCaseBehavior.stateAfterMigration(STAGE_ID, null, Set.of(), null);

    // then
    assertThat(state).isEqualTo(CaseStageState.NOT_STARTED);
  }

  @ParameterizedTest
  @CsvSource(
      textBlock =
          """
          COMPLETED,  TERMINATED, COMPLETED
          TERMINATED, COMPLETED,  COMPLETED
          COMPLETED,  COMPLETED,  COMPLETED
          TERMINATED, TERMINATED, TERMINATED
          """)
  void shouldMergeFinishedStates(
      final CaseStageState a, final CaseStageState b, final CaseStageState expected) {
    // when
    final var merged = ProcessInstanceMigrationCaseBehavior.mergeFinishedStates(a, b);

    // then
    assertThat(merged).isEqualTo(expected);
  }
}
